"""Lint production lanlink sources against name resolution APIs."""

from pathlib import PurePosixPath
import re



POLICY_CODE = "P_DNS"
CODE_SUFFIXES = frozenset({".java", ".kt"})

_INET_ADDRESS_NAME = re.compile(r"\bInetAddress\b")
_WILDCARD_NET_IMPORT = re.compile(r"(?m)^\s*import\s+java\.net\.\*\s*$")
_INET_ADDRESS_IMPORT = re.compile(
    r"(?m)^\s*import\s+java\.net\.InetAddress\b(?:\s+as\s+(`[^`\n]+`|[A-Za-z_][A-Za-z0-9_]*))?"
)


def is_production_lanlink_source(path):
    """Return whether path is a production Kotlin/JVM source in :lanlink."""
    normalized = str(path).replace("\\", "/")
    while normalized.startswith("./"):
        normalized = normalized[2:]
    candidate = PurePosixPath(normalized)
    if candidate.suffix.casefold() not in CODE_SUFFIXES:
        return False
    parts = candidate.parts
    return len(parts) >= 4 and parts[0] == "lanlink" and parts[1] == "src" and parts[2] == "main"


def _strip_kotlin_comments_and_literals(source):
    """Keep executable Kotlin while removing comments and literal string text."""
    out = []
    length = len(source)

    def scan_code(index, stop_at_brace):
        brace_depth = 0
        while index < length:
            current = source[index]
            following = source[index + 1] if index + 1 < length else ""
            if current == "/" and following == "/":
                end = source.find("\n", index + 2)
                if end < 0:
                    return length
                out.append("\n")
                index = end + 1
                continue
            if current == "/" and following == "*":
                comment_depth = 1
                index += 2
                while index < length and comment_depth:
                    if source.startswith("/*", index):
                        comment_depth += 1
                        index += 2
                    elif source.startswith("*/", index):
                        comment_depth -= 1
                        index += 2
                    else:
                        if source[index] == "\n":
                            out.append("\n")
                        index += 1
                out.append(" ")
                continue
            if source.startswith('"""', index):
                index = scan_raw_string(index + 3)
                continue
            if current == '"':
                index = scan_normal_string(index + 1)
                continue
            if current == "'":
                index = scan_char_literal(index + 1)
                continue
            if stop_at_brace:
                if current == "{":
                    brace_depth += 1
                elif current == "}":
                    if brace_depth == 0:
                        out.append(" ")
                        return index + 1
                    brace_depth -= 1
            out.append(current)
            index += 1
        return index

    def scan_interpolation(index):
        out.append(" ")
        index = scan_code(index, True)
        out.append(" ")
        return index

    def emit_simple_template(index):
        end = index + 1
        while end < length and (source[end].isalnum() or source[end] == "_"):
            end += 1
        out.append(" ")
        out.append(source[index + 1:end])
        out.append(" ")
        return end

    def scan_normal_string(index):
        while index < length:
            current = source[index]
            if current == "\\" and index + 1 < length:
                index += 2
                continue
            if current == '"':
                out.append(" ")
                return index + 1
            if current == "$":
                following = source[index + 1] if index + 1 < length else ""
                if following == "{":
                    index = scan_interpolation(index + 2)
                    continue
                if following and (following.isalpha() or following == "_"):
                    index = emit_simple_template(index)
                    continue
            if current == "\n":
                out.append("\n")
                return index + 1
            index += 1
        out.append(" ")
        return index

    def scan_raw_string(index):
        while index < length:
            if source.startswith('"""', index):
                out.append(" ")
                return index + 3
            current = source[index]
            if current == "$":
                following = source[index + 1] if index + 1 < length else ""
                if following == "{":
                    index = scan_interpolation(index + 2)
                    continue
                if following and (following.isalpha() or following == "_"):
                    index = emit_simple_template(index)
                    continue
            if current == "\n":
                out.append("\n")
            index += 1
        out.append(" ")
        return index

    def scan_char_literal(index):
        while index < length:
            current = source[index]
            if current == "\\" and index + 1 < length:
                index += 2
                continue
            if current == "'":
                out.append(" ")
                return index + 1
            if current == "\n":
                out.append("\n")
                return index + 1
            index += 1
        out.append(" ")
        return index

    scan_code(0, False)
    return "".join(out)


def _has_resolver_access(source):
    code = _strip_kotlin_comments_and_literals(source)
    if _INET_ADDRESS_NAME.search(code) or _WILDCARD_NET_IMPORT.search(code):
        return True
    for match in _INET_ADDRESS_IMPORT.finditer(code):
        alias = match.group(1)
        if alias:
            alias = alias.strip("`")
            if re.search(r"(?<![A-Za-z0-9_])" + re.escape(alias) + r"(?![A-Za-z0-9_])", code):
                return True
    return False


def check_pairing_dns(sources):
    """Return findings for resolver references in production lanlink sources."""
    for path, source in sources.items():
        if not is_production_lanlink_source(path):
            continue
        text = source.decode("utf-8", "replace") if isinstance(source, bytes) else str(source)
        if _has_resolver_access(text):
            return (POLICY_CODE,)
    return ()
