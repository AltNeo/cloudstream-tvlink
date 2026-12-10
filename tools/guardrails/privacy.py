"""Portable, redacted text checks used by staged and history policies."""

from dataclasses import dataclass
from difflib import SequenceMatcher
import getpass
import ipaddress
import os
from pathlib import PurePosixPath
import re
import socket
import subprocess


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
USER_PATH_SEGMENT = r"[A-Za-z0-9][A-Za-z0-9._-]*"
HOME_CANDIDATE = re.compile(
    rf"(?<![A-Za-z0-9_.-])(?:file://)?/(?:{HOME_SEGMENT}|Users|root|mnt/[A-Za-z]/Users)/(?P<user>{USER_PATH_SEGMENT})",
    re.IGNORECASE,
)
WINDOWS_HOME_CANDIDATE = re.compile(
    rf"(?<![A-Za-z0-9_.-])(?:file://)?/?[A-Za-z]:[\\/]{{1,2}}(?:Users|Documents and Settings)[\\/]{{1,2}}(?P<user>{USER_PATH_SEGMENT})",
    re.IGNORECASE,
)
FORBIDDEN_FILES = {
    "local.properties", "gradle.properties", "google-services.json", "known_hosts",
    ".netrc", ".gitmodules", "keystore.properties", "signing.properties",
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
    ".log", ".pem", ".key", ".p8", ".jar", ".aar",
}
SSH_KEY_NAME = re.compile(r"^id_(?:rsa|ed25519|ecdsa|dsa)(?:$|[._-])")
SCREENSHOT_SUFFIXES = {".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".heic"}
BINARY_SIGNATURES = (
    bytes((137, 80, 78, 71, 13, 10, 26, 10)), b"\xff\xd8\xff", b"GIF87a", b"GIF89a",
    b"%PDF-", b"PK\x03\x04", b"\x1f\x8b", b"\x7fELF", b"\xca\xfe\xba\xbe",
    b"SQLite format 3\x00", bytes((254, 237, 254, 237)),
)
SECRET_LABEL_VALUE = re.compile(
    r"(?i)(?:password|passwd|pwd|secret|token|api[_-]?key|access[_-]?token|client[_-]?secret|private[_-]?key|auth)"
    r"[\"']?\s*[:=]\s*[\"']?([A-Za-z0-9_+/=-]{20,})"
)
PAIRING_PSK_VALUE = re.compile(
    r"(?i)(?:cstvlink|tvlink|lanlink|adb)://[^\s]*?[?&;]psk=([A-Za-z0-9_+/=-]{20,})"
)
BEARER_AUTH_VALUE = re.compile(r"(?i)\bauthorization\s*:\s*bearer\s+([A-Za-z0-9_+/=-]{20,})")
DEVICE_LOG_HEADER = re.compile(r"(?im)^-{3,}\s+beginning of (?:main|system|events|crash)\s*$")
ANDROID_THREADTIME_LINE = re.compile(
    r"^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+\s+\d+\s+\d+\s+[VDIWEF](?:/|\s+)"
)
JUNIT_PROPERTY = re.compile(r"(?is)<property\b([^>]*)>")
JUNIT_SUITE = re.compile(r"(?is)<testsuite\b([^>]*)>")
XML_ATTRIBUTE = re.compile(r"(?i)\b([a-z_]+)\s*=\s*(['\"])(.*?)\2")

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
    findings = list(scan_text("path-value", normalized).findings)
    forbidden = (
        (is_new and name == ".gitattributes")
        or name in FORBIDDEN_FILES
        or name.startswith(".env")
        or name.startswith("adbkey")
        or SSH_KEY_NAME.match(name) is not None
        or any(part in FORBIDDEN_DIRS for part in parts)
        or name.endswith(tuple(FORBIDDEN_SUFFIXES))
        or name.startswith("credentials") and name.endswith(".json")
        or name.startswith("lint-baseline")
        or "screenshot" in name and PurePosixPath(name).suffix in SCREENSHOT_SUFFIXES
        or any("pairing" in part and "export" in part for part in parts)
    )
    if forbidden:
        findings.append("P_PATH")
    return tuple(findings)


def _value_is_shaped(value):
    classes = (
        any(char.islower() for char in value),
        any(char.isupper() for char in value),
        any(char.isdigit() for char in value),
        any(not char.isalnum() for char in value),
    )
    return len(value) >= 20 and (
        sum(classes) >= 3
        or len(value) >= 32 and all(char in "0123456789abcdef" for char in value.lower())
    )


def _has_bmp_header(blob):
    if not blob.startswith(b"BM") or len(blob) < 26:
        return False
    file_size = int.from_bytes(blob[2:6], "little")
    pixel_offset = int.from_bytes(blob[10:14], "little")
    dib_size = int.from_bytes(blob[14:18], "little")
    return (
        file_size == len(blob)
        and blob[6:10] == bytes(4)
        and dib_size >= 12
        and 14 + dib_size <= pixel_offset <= file_size
    )


def scan_blob_signatures(content):
    """Return redacted signature findings from one complete staged blob."""
    blob = content if isinstance(content, bytes) else str(content).encode("utf-8", "replace")
    text = blob.decode("utf-8", "replace")
    findings = []
    key_types = (
        "RSA" + " PRIVATE KEY", "EC" + " PRIVATE KEY", "DSA" + " PRIVATE KEY",
        "PRIVATE" + " KEY", "OPENSSH" + " PRIVATE KEY",
        "ENCRYPTED" + " PRIVATE KEY", "PGP" + " PRIVATE KEY BLOCK",
    )
    for key_type in key_types:
        begin = "-----BEGIN " + key_type + "-----"
        end = "-----END " + key_type + "-----"
        start = 0
        while True:
            start = text.find(begin, start)
            if start < 0:
                break
            body_start = start + len(begin)
            finish = text.find(end, body_start)
            body_end = finish if finish >= 0 else len(text)
            lines = [line.strip() for line in text[body_start:body_end].splitlines()]
            encoded = [
                line for line in lines
                if not re.match(r"(?i)^(?:proc-type|dek-info|version|comment):", line)
                and re.fullmatch(r"[A-Za-z0-9+/=]+", line)
            ]
            if sum(map(len, encoded)) >= 32:
                findings.append("P_SECRET")
                break
            start = body_start
        if findings and findings[-1] == "P_SECRET":
            break
    if bytes((254, 237, 254, 237)) == blob[:4]:
        findings.append("P_SECRET")
    if any(_value_is_shaped(match.group(1)) for match in SECRET_LABEL_VALUE.finditer(text)):
        findings.append("P_SECRET")
    if any(_value_is_shaped(match.group(1)) for match in BEARER_AUTH_VALUE.finditer(text)):
        findings.append("P_SECRET")
    if any(_value_is_shaped(match.group(1)) for match in PAIRING_PSK_VALUE.finditer(text)):
        findings.append("P_SECRET")
    if DEVICE_LOG_HEADER.search(text):
        findings.append("P_DEVICE_LOG")
    consecutive = 0
    for line in text.splitlines():
        if ANDROID_THREADTIME_LINE.match(line):
            consecutive += 1
            if consecutive >= 3:
                findings.append("P_DEVICE_LOG")
                break
        else:
            consecutive = 0
    for suite_match in JUNIT_SUITE.finditer(text):
        suite_attributes = {
            name.casefold(): value for name, _, value in XML_ATTRIBUTE.findall(suite_match.group(1))
        }
        host = suite_attributes.get("hostname", "")
        if re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{2,}", host):
            findings.append("P_DEVICE_LOG")
            break
    for property_match in JUNIT_PROPERTY.finditer(text):
        attributes = {name.casefold(): value for name, _, value in XML_ATTRIBUTE.findall(property_match.group(1))}
        host = attributes.get("value", "")
        if attributes.get("name", "").casefold() == "hostname" and re.fullmatch(
            r"[A-Za-z0-9][A-Za-z0-9._-]{2,}", host
        ):
            findings.append("P_DEVICE_LOG")
            break
    return tuple(findings)


def _raw_lf_lines(blob):
    if not blob:
        return []
    lines = blob.split(b"\n")
    if blob.endswith(b"\n"):
        lines.pop()
    return lines


def raw_line_changes(before, after):
    """Count added/deleted LF-delimited lines and return added line ranges."""
    old_lines = _raw_lf_lines(before)
    new_lines = _raw_lf_lines(after)
    added = deleted = 0
    ranges = []
    matcher = SequenceMatcher(None, old_lines, new_lines, autojunk=False)
    for tag, old_start, old_end, new_start, new_end in matcher.get_opcodes():
        if tag in ("insert", "replace"):
            added += new_end - new_start
            if new_start < new_end:
                ranges.append((new_start, new_end))
        if tag in ("delete", "replace"):
            deleted += old_end - old_start
    return added, deleted, ranges


def raw_line_delta(before, after):
    added, deleted, _ = raw_line_changes(before, after)
    return added, deleted


def is_opaque_binary(blob):
    if not blob:
        return False
    if any(blob.startswith(signature) for signature in BINARY_SIGNATURES):
        return True
    if _has_bmp_header(blob):
        return True
    try:
        blob.decode("utf-8")
    except UnicodeDecodeError:
        return True
    controls = sum(byte < 32 and byte not in (9, 10, 12, 13) or byte == 127 for byte in blob)
    return controls / len(blob) >= 0.05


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
    local, domain = match.group().strip("`").rsplit("@", 1)
    domain = domain.lower()
    if domain.endswith(".example") or domain in {
        "example.com", "example.org", "example.net", "example.invalid", "example.test",
    }:
        return True
    if domain == "users.noreply.github.com":
        return True
    return local.lower() == "noreply" and domain in {"github.com", "anthropic.com"}


def scan_text(path, content, include_signatures=True):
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
    if include_signatures:
        findings.extend(scan_blob_signatures(content))
    return ScanResult(tuple(findings), waivers)


@dataclass(frozen=True)
class LocalTermSet:
    configured: tuple
    runtime: tuple

    def __iter__(self):
        return iter((*self.configured, *self.runtime))

    def __contains__(self, value):
        folded = value.casefold()
        return any(term.casefold() == folded for term in self)


GENERIC_RUNTIME_TERMS = {"localhost", "localhost.localdomain"}


def _git_config_value(key):
    env = dict(os.environ)
    for name in list(env):
        if name in ("GIT_CONFIG_PARAMETERS", "GIT_CONFIG_COUNT") or name.startswith(("GIT_CONFIG_KEY_", "GIT_CONFIG_VALUE_")):
            env.pop(name)
    try:
        result = subprocess.run(
            ["git", "config", "--get", key], env=env, stdout=subprocess.PIPE,
            stderr=subprocess.PIPE, timeout=2,
        )
    except (OSError, subprocess.TimeoutExpired):
        return ""
    return os.fsdecode(result.stdout).strip() if result.returncode == 0 else ""


def effective_local_terms(configured, runtime=None):
    """Combine configured terms with runtime values; ADB serials come from env only, without device enumeration."""
    configured = require_local_terms(configured)
    if runtime is None:
        runtime = {}
        try:
            runtime["hostname"] = socket.gethostname()
            runtime["fqdn"] = socket.getfqdn()
        except OSError:
            pass
        try:
            runtime["login"] = getpass.getuser()
        except (OSError, KeyError):
            pass
        runtime["home"] = os.path.expanduser("~")
        runtime["git_name"] = _git_config_value("user.name")
        runtime["git_email"] = _git_config_value("user.email")
        serials = [os.environ.get(key, "") for key in ("ADB_SERIAL", "ANDROID_SERIAL")]
        runtime["adb_serials"] = [value for value in serials if value]
    runtime_values = []
    for key in ("hostname", "fqdn", "login", "home", "git_name"):
        value = runtime.get(key)
        if isinstance(value, str) and value.strip():
            runtime_values.append(value.strip())
    email = runtime.get("git_email", "")
    if isinstance(email, str) and "@" in email:
        local, domain = email.rsplit("@", 1)
        if domain.casefold() != "users.noreply.github.com" and local.casefold() != "noreply":
            runtime_values.append(local)
    serials = runtime.get("adb_serials", ())
    if isinstance(serials, str):
        serials = (serials,)
    runtime_values.extend(value.strip() for value in serials if isinstance(value, str) and value.strip())
    runtime_values = [value for value in runtime_values if value.casefold() not in GENERIC_RUNTIME_TERMS]
    return LocalTermSet(
        tuple(dict((value.casefold(), value) for value in configured).values()),
        tuple(dict((value.casefold(), value) for value in runtime_values).values()),
    )


def require_local_terms(terms):
    if isinstance(terms, str):
        terms = (terms,)
    populated = tuple(value.strip() for value in terms if isinstance(value, str) and value.strip())
    if not populated:
        raise ValueError("E_TERMS")
    return populated


def validate_git_ident(name, email, public_names=(), trusted_bot_names=(), trusted_bot_emails=()):
    findings = []
    address = email.strip().casefold()
    local, separator, domain = address.rpartition("@")
    github_noreply = (
        separator
        and domain == "users.noreply.github.com"
        and re.fullmatch(r"(?:[0-9]+\+)?[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\[bot\])?", local)
    )
    if not github_noreply and address not in {value.casefold() for value in trusted_bot_emails}:
        return ("P_IDENT",)
    allowed_names = {value.casefold() for value in (*public_names, *trusted_bot_names)}
    if allowed_names and name.strip().casefold() not in allowed_names:
        findings.append("P_IDENT_NAME")
    return tuple(findings)


def scan_local_terms(text, terms):
    value = text.decode("utf-8", "replace") if isinstance(text, bytes) else str(text)
    folded = value.casefold()
    if isinstance(terms, LocalTermSet):
        configured, runtime = terms.configured, terms.runtime
    else:
        configured, runtime = require_local_terms(terms), ()
    for term in configured:
        needle = term.casefold()
        if len(needle) >= 5:
            if needle in folded:
                return ("P_TERM",)
        elif re.search(rf"(?<![A-Za-z0-9]){re.escape(needle)}(?![A-Za-z0-9])", folded):
            return ("P_TERM",)
    for term in runtime:
        needle = term.casefold()
        if re.search(rf"(?<![A-Za-z0-9]){re.escape(needle)}(?![A-Za-z0-9])", folded):
            return ("P_TERM",)
    return ()


def scan_text_with_local_terms(path, content, terms):
    result = scan_text(path, content)
    text = content.decode("utf-8", "replace") if isinstance(content, bytes) else str(content)
    local_findings = scan_local_terms(path + "\n" + text, terms)
    return ScanResult((*result.findings, *local_findings), result.waiver_count)


def format_local_explanations(findings, tty=False):
    if not tty:
        return ""
    lines = []
    for rule, path, line, _value in findings:
        if re.fullmatch(r"[PE]_[A-Z_]+", str(rule)) and isinstance(path, str) and isinstance(line, int) and line > 0:
            lines.append(f"{rule} {path}:{line} [value masked]")
    return "\n".join(lines)
