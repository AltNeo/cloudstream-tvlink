"""Portable, redacted text checks used by staged and history policies."""

from dataclasses import dataclass
import ipaddress
from pathlib import PurePosixPath
import re


IPV4_CANDIDATE = re.compile(
    r"(?<![0-9A-Za-z.])\d{1,4}(?:\s{0,3}\.\s{0,3}\d{1,4}){3}(?![0-9A-Za-z])"
)
IPV6_CANDIDATE = re.compile(
    r"(?<![A-Za-z0-9_:])(?:[0-9A-Fa-f]{0,4}:){2,7}"
    r"(?:[0-9A-Fa-f]{0,4}|(?:\d{1,3}\.){3}\d{1,3})?"
    r"(?:%[A-Za-z0-9_.-]+)?(?:/\d{1,3})?(?![A-Za-z0-9_])"
)
EMAIL_CANDIDATE = re.compile(
    r"(?<![A-Za-z0-9._%+-])[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@"
    r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
    r"(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+(?![A-Za-z0-9.-])"
)
PRAGMA_CANDIDATE = re.compile(
    r"(?://|#|/\*|<!--)\s*tvlink-privacy-allow:\s*P_IP\s+([^\r\n]*?)(?:\*/|-->)?\s*$"
)
HOME_SEGMENT = "ho" + "me"
HOME_CANDIDATE = re.compile(
    rf"(?<![A-Za-z0-9_.-])(?:file://)?/(?:{HOME_SEGMENT}|Users|mnt/[A-Za-z]/Users)/[^/\\\s?#]+",
    re.IGNORECASE,
)
WINDOWS_HOME_CANDIDATE = re.compile(
    r"(?<![A-Za-z0-9_.-])(?:file://)?/?[A-Za-z]:[\\/]{1,2}(?:Users|Documents and Settings)[\\/]{1,2}[^\\/\s?#]+",
    re.IGNORECASE,
)
FORBIDDEN_FILES = {
    "local.properties", "gradle.properties", "google-services.json", "known_hosts",
}
FORBIDDEN_DIRS = {
    ".claude", ".android", ".ssh", "shared_prefs", "databases", "no_backup",
    "backup", "backups", "logs", "screenshots", "captures", "archives",
    "device-dumps", "device_dumps", "pairing_exports", "lint-baselines", "lint_baselines",
}
FORBIDDEN_SUFFIXES = {
    ".ab", ".db", ".sqlite", ".sqlite3", ".hprof", ".apk", ".aab",
    ".jks", ".keystore", ".p12", ".pfx", ".zip", ".tar", ".tgz",
    ".gz", ".7z", ".rar", ".pcap", ".pcapng", ".bak", ".backup", ".old",
}

def _ipv4_network(octets, prefix):
    address = int.from_bytes(bytes(octets), "big")
    return ipaddress.IPv4Network((address, prefix))


ALLOWED_IPV4 = tuple(_ipv4_network(octets, 24) for octets in (
    (192, 0, 2, 0), (198, 51, 100, 0), (203, 0, 113, 0),
))
ALLOWED_IPV6 = ipaddress.IPv6Network((int.from_bytes(bytes.fromhex("20010db8" + "00" * 12), "big"), 32))
ZERO_IPV4 = ipaddress.IPv4Address(bytes((0, 0, 0, 0)))
LOOPBACK_IPV4 = ipaddress.IPv4Address(bytes((127, 0, 0, 1)))


@dataclass(frozen=True)
class ScanResult:
    findings: tuple
    waiver_count: int


def scan_path(path, is_new=False):
    """Return redacted path-policy findings for one staged path."""
    normalized = path.replace("\\", "/")
    parts = tuple(part.casefold() for part in PurePosixPath(normalized).parts)
    name = parts[-1] if parts else ""
    if (
        (is_new and name == ".gitattributes")
        or name in FORBIDDEN_FILES
        or name.startswith(".env")
        or name.startswith("adbkey")
        or name.startswith("id_")
        or any(part in FORBIDDEN_DIRS for part in parts)
        or name.endswith(tuple(FORBIDDEN_SUFFIXES))
        or name.startswith("lint-baseline")
        or "screenshot" in name
        or any("pairing" in part and "export" in part for part in parts)
    ):
        return ("P_PATH",)
    return ()


def _is_test_path(path):
    parts = PurePosixPath(path.replace("\\", "/")).parts
    return any(
        parts[index] == "src" and parts[index + 1] in ("test", "jvmTest")
        for index in range(len(parts) - 1)
    )


def _is_private_fixture_address(address):
    if isinstance(address, ipaddress.IPv4Address):
        octets = tuple(int(part) for part in str(address).split("."))
        return (
            octets[0] == 10
            or (octets[0] == 172 and 16 <= octets[1] <= 31)
            or (octets[0] == 192 and octets[1] == 168)
            or (octets[0] == 169 and octets[1] == 254)
        )
    return address.is_link_local


def _is_allowed_address(address):
    if isinstance(address, ipaddress.IPv4Address):
        return (
            any(address in network for network in ALLOWED_IPV4)
            or address == ZERO_IPV4
            or address == LOOPBACK_IPV4
        )
    return address in ALLOWED_IPV6 or address in (
        ipaddress.IPv6Address("::"), ipaddress.IPv6Address("::1")
    )


def _has_inline_pragma(text, after, line_end):
    match = PRAGMA_CANDIDATE.search(text[after:line_end])
    return bool(match and match.group(1).strip())


def _ipv4_address(raw):
    dotted = re.sub(r"\s", "", raw)
    try:
        octets = [int(part, 10) for part in dotted.split(".")]
        if len(octets) != 4 or any(part < 0 or part > 255 for part in octets):
            return None
        return ipaddress.IPv4Address(bytes(octets))
    except (ValueError, OverflowError):
        return None


def _address_decoration(text, end):
    match = re.match(r"[\t \r\n]{0,3}([:/])[\t \r\n]{0,3}\d+", text[end:])
    return match.group(1) if match else ""


def _address_is_decorated(text, end):
    return bool(_address_decoration(text, end))


def _scan_addresses(path, text):
    findings = []
    waivers = 0
    test_path = _is_test_path(path)
    for match in IPV4_CANDIDATE.finditer(text):
        address = _ipv4_address(match.group())
        if address is None:
            continue
        line_end = text.find("\n", match.end())
        if line_end < 0:
            line_end = len(text)
        decoration = _address_decoration(text, match.end())
        if _is_allowed_address(address) and decoration != "/":
            continue
        if (
            test_path
            and _is_private_fixture_address(address)
            and not _address_is_decorated(text, match.end())
            and _has_inline_pragma(text, match.end(), line_end)
        ):
            waivers += 1
            continue
        findings.append("P_IP")
    for line in text.splitlines():
        for match in IPV6_CANDIDATE.finditer(line):
            raw = match.group()
            base = re.split(r"[%/]", raw, maxsplit=1)[0]
            try:
                address = ipaddress.IPv6Address(base)
            except ipaddress.AddressValueError:
                continue
            suffix = line[match.end():]
            before = line[:match.start()]
            bracket_port = before.endswith("[") and re.match(r"\]:\d+", suffix)
            zone_or_cidr = "%" in raw or "/" in raw
            if not zone_or_cidr and _is_allowed_address(address):
                continue
            if (
                _is_test_path(path)
                and address.is_link_local
                and not zone_or_cidr
                and not bracket_port
                and _has_inline_pragma(line, match.end(), len(line))
            ):
                waivers += 1
                continue
            findings.append("P_IP")
    return findings, waivers


def _email_is_allowed(match):
    local, domain = match.group().rsplit("@", 1)
    domain = domain.lower()
    if domain.endswith(".example") or domain in {
        "example.com", "example.org", "example.net", "example.invalid", "example.test",
    }:
        return True
    if domain == "users.noreply.github.com":
        return True
    return local.lower() == "noreply" and domain in {"github.com", "anthropic.com"}


def scan_text(path, content):
    """Return redacted rule IDs and the count of audited test-fixture waivers."""
    if isinstance(content, bytes):
        text = content.decode("utf-8", "replace")
    else:
        text = str(content)
    findings, waivers = _scan_addresses(path, text)
    for line in text.splitlines():
        if HOME_CANDIDATE.search(line) or WINDOWS_HOME_CANDIDATE.search(line):
            findings.append("P_HOME")
        for match in EMAIL_CANDIDATE.finditer(line):
            if not _email_is_allowed(match):
                findings.append("P_EMAIL")
    return ScanResult(tuple(findings), waivers)
