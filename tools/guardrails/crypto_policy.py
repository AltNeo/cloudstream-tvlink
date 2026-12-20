"""Pattern checks for product-owned cryptographic implementations.

This guard detects common declarations and idioms for handwritten crypto. It is
a review aid, not a proof that no unqualified implementation exists.
"""

from pathlib import PurePosixPath
import re


QUALIFIED_SOURCES = frozenset({
    "lanlink/src/main/kotlin/com/lagradost/cloudstream3/lanlink/noise/NoiseHandshake.kt",
    "lanlink/src/main/kotlin/com/lagradost/cloudstream3/lanlink/noise/NoiseEngineFactory.kt",
    "lanlink/src/main/kotlin/com/lagradost/cloudstream3/lanlink/noise/QualifiedIdentityPublicKey.kt",
})
CODE_SUFFIXES = frozenset({
    ".c", ".cc", ".cpp", ".groovy", ".h", ".hpp", ".java", ".kt", ".kts", ".scala",
})
TEST_SOURCE_SETS = frozenset({
    "androidtest", "commontest", "jmtest", "jvmtest", "test", "tests",
    "testfixtures", "unittest", "unittests",
})

TYPE_DECLARATION = re.compile(r"\b(?:class|object|interface|typealias)\s+([A-Za-z_][A-Za-z0-9_]*)")
FUNCTION_DECLARATION = re.compile(
    r"\bfun\s+(?:<[^>\n]+>\s*)?(?:[A-Za-z_][A-Za-z0-9_.<>?, ]*\.\s*)?([A-Za-z_][A-Za-z0-9_]*)\s*\("
)
PRIMITIVE_NAME = re.compile(r"(?i)(?:hkdf|hmac|chacha(?:20|poly1305)?|poly1305|aes)")

CURVE_IDENTIFIER = re.compile(
    r"(?i)\b(?:curve(?:25519|448|math|point)|x25519|x448|ed25519|ed448|edwards\w*|"
    r"montgomery\w*|field_?(?:element|prime|add\w*|sub\w*|mul\w*|sq\w*|inv\w*|pow\w*|reduce\w*|mod\w*)|"
    r"scalarmult\w*|scalar_multiply|pointadd\w*|pointdouble\w*|ladderstep\w*|inv25519|"
    r"fe(?:add|sub|mul|sq|inv|pow)\w*|ge(?:add|double|scalarmult)\w*)\b"
)
CURVE_FIELD_MATH = re.compile(
    r"(?i)(?:\bBigInteger\s*\.\s*(?:ONE|valueOf\s*\(\s*1\s*\))\s*\.\s*shiftLeft\s*\(\s*(?:255|448)\b|"
    r"\bshiftLeft\s*\(\s*(?:255|448)\s*\)|"
    r"\bshl\s*\(\s*(?:255|448)\s*\)|"
    r"\b1L?\s*<<\s*(?:255|448)\b|"
    r"\b(?:255|448)\s*-\s*19\b|"
    r"\bmodInverse\s*\(|\bmodPow\s*\(|"
    r"7f{20,}d\b)"
)
CLAMP_MASK = re.compile(
    r"(?i)(?:\band\b|&|\bor\b|\|)\s*(?:0x[fF]8|0x7[fF]|0x40|0x0*f8|248|127|64)\b"
)
SCALAR_CONTEXT = re.compile(
    r"(?i)\b(?:scalar|clamp\w*|priv\w*|secret\w*|key|seed)\b|\[\s*(?:0|31)\s*\]"
)


def _normalized_path(path):
    normalized = str(path).replace("\\", "/")
    while normalized.startswith("./"):
        normalized = normalized[2:]
    return normalized


def _is_test_source_set(segment):
    if segment.casefold() in TEST_SOURCE_SETS:
        return True
    return re.fullmatch(r"(?:[A-Za-z0-9]*Test[A-Za-z0-9]*|test[A-Z][A-Za-z0-9]*)", segment) is not None


def _is_production_source(path):
    normalized = _normalized_path(path)
    if normalized in QUALIFIED_SOURCES:
        return False
    parts = PurePosixPath(normalized).parts
    if PurePosixPath(normalized).suffix.casefold() not in CODE_SUFFIXES:
        return False
    source_sets = [parts[index + 1] for index, part in enumerate(parts[:-1]) if part.casefold() == "src"]
    if not source_sets or any(_is_test_source_set(source_set) for source_set in source_sets):
        return False
    return True


def _strip_comments_and_strings(source):
    output = []
    index = 0
    length = len(source)
    while index < length:
        current = source[index]
        following = source[index + 1] if index + 1 < length else ""
        if current == "/" and following == "/":
            end = source.find("\n", index + 2)
            if end < 0:
                break
            output.append("\n")
            index = end + 1
        elif current == "/" and following == "*":
            depth = 1
            index += 2
            while index < length and depth:
                if source.startswith("/*", index):
                    depth += 1
                    index += 2
                elif source.startswith("*/", index):
                    depth -= 1
                    index += 2
                else:
                    if source[index] == "\n":
                        output.append("\n")
                    index += 1
            output.append(" ")
        elif source.startswith('"""', index):
            index += 3
            while index < length and not source.startswith('"""', index):
                if source[index] == "\n":
                    output.append("\n")
                index += 1
            index = min(length, index + 3)
            output.append(" ")
        elif current in ('"', "'"):
            quote = current
            index += 1
            while index < length:
                if source[index] == "\\" and index + 1 < length:
                    index += 2
                    continue
                if source[index] == quote:
                    index += 1
                    break
                if source[index] == "\n":
                    break
                index += 1
            output.append(" ")
        else:
            output.append(current)
            index += 1
    return "".join(output)


def _without_imports(code):
    return "\n".join(
        line for line in code.splitlines()
        if not re.match(r"^\s*(?:import|package)\b", line)
    )


def scan_crypto_source(path, source):
    """Return P_CRYPTO when fork production source appears to implement crypto."""
    if not _is_production_source(path):
        return ()
    code = _without_imports(_strip_comments_and_strings(str(source)))

    for pattern in (TYPE_DECLARATION, FUNCTION_DECLARATION):
        for match in pattern.finditer(code):
            if PRIMITIVE_NAME.search(match.group(1)):
                return ("P_CRYPTO",)
    if CURVE_IDENTIFIER.search(code) or CURVE_FIELD_MATH.search(code):
        return ("P_CRYPTO",)
    for line in code.splitlines():
        if CLAMP_MASK.search(line) and SCALAR_CONTEXT.search(line):
            return ("P_CRYPTO",)
    return ()
