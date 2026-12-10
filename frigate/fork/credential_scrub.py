"""Log-only helpers for keeping camera credentials out of server logs (E56).

Keep clean_camera_user_pass untouched for API responses and masked-credential
save round-trips; call scrub_log_text at log sites where percent-encoded URLs
or path/dotted credential forms can appear.
"""

import re
from collections.abc import Callable
from typing import Any

# No overlapping "[a-z_]*_" prefix: "_" is already a delimiter, so every
# expression stays strictly linear in input length.
_LOG_CREDENTIAL_KEYS = (
    r"(?:user(?:name)?|usr|login|pass(?:word|wd)?|pwd"
    r"|token|secret|client_private|(?:x-)?api[_-]?key)"
)
_LOG_CREDENTIAL_FIELDS = (
    r"(?:pass(?:word|wd)?|pwd|token|secret|client_private|(?:x-)?api[_-]?key)"
)

# Scheme separator with at least one percent-encoded character (literal "://"
# is handled by clean_camera_user_pass).
_ENCODED_SCHEME_SEP = re.compile(
    r"(?i)(?:%3A(?:/|%2F)(?:/|%2F)|:(?:/%2F|%2F(?:/|%2F)))"
)
# Scan URL userinfo spans without stopping at quotes or brackets, so a
# quote/bracket inside a password cannot leak its tail (S2/R2):
# - _ENCODED_URL_END stops at whitespace, '&', or the next scheme separator.
# - _RAW_URL_END stops at whitespace or '://' (not '&', matching upstream).
# When a credential key appears before '@' or '%40', the whole-URL mask extends
# past scheme separators (to whitespace or '&' for encoded URLs, whitespace for
# raw URLs) so a scheme separator after '@' or '%40' cannot leak the tail (R1).
# Key=value parameter masks scan only to whitespace or '&' (_PARAM_VALUE_END),
# matching upstream REGEX_CREDENTIAL_QUERY_PARAM so a '://' or '%3A%2F%2F'
# inside a password stays masked (B1). Trailing wrapper and punctuation
# characters are restored only at whitespace or end-of-line boundaries (R3).
_ENCODED_URL_END = re.compile(r"(?i)[\s&]|(?::|%3A)(?:/|%2F)(?:/|%2F)")
_ENC_USERINFO_DELIM = re.compile(r"(?i)[\s/?#:\[\]&]|%2F|%3F|%23|%3A|%5B|%5D")
_ENC_AUTHORITY_END = re.compile(r"(?i)[\s/?#&]|%2F|%3F|%23")
_RAW_URL_END = re.compile(r"\s|://")
_WHITESPACE = re.compile(r"\s")
_PARAM_VALUE_END = re.compile(r"[\s&]")
# Trailing wrapper and sentence/list punctuation preserved when a masked URL or
# credential ends at whitespace or end-of-line (R3).
# Trade-offs (preferring over-masking over leaking) and known limits:
# 1. In whitespace-free compact JSON such as {"url":"rtsp://...","k":"v"},
#    fields after the URL before the next whitespace are swallowed because an
#    unescaped quote inside a password cannot be safely distinguished from a
#    closing JSON quote. This also applies to credential-free encoded URLs
#    followed by '@' in a later JSON field (matching raw URLs upstream).
# 2. If a bare secret ends with characters from this set (for example
#    "hunter2." or ")))"), those exact trailing characters remain visible (and
#    a value made solely of characters in this set is shown in full); no other
#    secret body characters are exposed.
# 3. Unchanged limits matching upstream clean_camera_user_pass: '&' and
#    whitespace inside a credential value still end the mask (since '&' cannot
#    be distinguished from a query-parameter separator and whitespace ends the
#    log token), and '://' (or an encoded scheme separator) ends URL-level
#    userinfo scans.
_TRAILING_DELIMS = frozenset("\"'<>)]},;:.")
_RAW_USERINFO_DELIM = re.compile(r"[\s/?#:\[\]]")
_RAW_AUTHORITY_END = re.compile(r"[\s/?#]")
_ANY_CREDENTIAL_KEY = re.compile(
    rf"(?i)(?:(?:[?&_/]|%3F|%26|%2F|%5F)|(?:[?&]|%3F|%26)(?:[a-z0-9_.-]|%2E)*(?:\.|%2E))"
    rf"{_LOG_CREDENTIAL_KEYS}(?:=|%3D)"
)
_ENCODED_CREDENTIAL_QUERY_KEY = re.compile(
    rf"(?i)(?:(?:[?&_/]|%3F|%26|%2F|%5F)|(?:[?&]|%3F|%26)(?:[a-z0-9_.-]|%2E)*(?:\.|%2E))"
    rf"{_LOG_CREDENTIAL_KEYS}%3D"
)
_PATH_OR_DOTTED_CREDENTIAL_KEY = re.compile(
    rf"(?i)(?:[_/]|(?:^|[\s?&])[a-z0-9_.-]*\.){_LOG_CREDENTIAL_FIELDS}="
)
_HYPHEN_API_KEY = re.compile(r"(?i)[?&](?:x-)?api-key=")


def _trim_trailing_delims(
    line: str,
    start: int,
    end: int,
    end_match: re.Match[str] | None,
) -> int:
    """Keep trailing log wrapper/punctuation only at whitespace or end-of-line.

    Never trims before '&' or a following scheme separator, where those
    characters belong to the credential value rather than log punctuation.
    """
    if end_match is not None and not end_match.group(0).isspace():
        return end
    mask_end = end
    while mask_end > start and line[mask_end - 1] in _TRAILING_DELIMS:
        mask_end -= 1
    return mask_end


def _mask_key_value_params(
    line: str,
    key_pattern: re.Pattern[str],
    value_end_pattern: re.Pattern[str],
) -> str:
    """Mask values after key_pattern up to value_end_pattern, keeping wrappers."""
    parts: list[str] = []
    copied = 0
    pos = 0
    while True:
        match = key_pattern.search(line, pos)
        if match is None:
            break
        val_start = match.end()
        end_match = value_end_pattern.search(line, val_start)
        val_end = end_match.start() if end_match is not None else len(line)
        mask_end = _trim_trailing_delims(line, val_start, val_end, end_match)
        parts.append(line[copied:val_start])
        parts.append("*")
        copied = mask_end
        pos = val_end
    if not parts:
        return line
    parts.append(line[copied:])
    return "".join(parts)


def _rfind_at(line: str, lower: str, start: int, end: int) -> tuple[int, int] | None:
    """Return the (start, end) of the last '@' or '%40' in line[start:end]."""
    raw_at = line.rfind("@", start, end)
    enc_at = lower.rfind("%40", start, end)
    if raw_at == -1 and enc_at == -1:
        return None
    if enc_at > raw_at:
        return enc_at, enc_at + 3
    return raw_at, raw_at + 1


def _encoded_userinfo_at(
    line: str, lower: str, pos: int, url_end: int
) -> tuple[int, int] | None:
    """Find the userinfo '@' or '%40' delimiter inside an encoded URL."""
    delim = _ENC_USERINFO_DELIM.search(line, pos, url_end)
    if delim is not None and delim.group(0).lower() in (":", "%3a"):
        at = _rfind_at(line, lower, delim.end(), url_end)
        if at is not None:
            return at

    auth_match = _ENC_AUTHORITY_END.search(line, pos, url_end)
    auth_end = auth_match.start() if auth_match is not None else url_end
    at = _rfind_at(line, lower, pos, auth_end)
    if at is not None and at[0] > pos:
        return at
    return None


def _mask_encoded_url_userinfo(line: str) -> str:
    """Mask userinfo in percent-encoded URLs (e.g. rtsp%3A%2F%2Fu%3Ap%40h)."""
    if "%" not in line:
        return line

    lower = line.lower()
    parts: list[str] = []
    copied = 0
    pos = 0
    while True:
        match = _ENCODED_SCHEME_SEP.search(line, pos)
        if match is None:
            break
        start = match.start()
        userinfo_start = match.end()
        end_match = _ENCODED_URL_END.search(line, userinfo_start)
        url_end = end_match.start() if end_match is not None else len(line)
        at = _encoded_userinfo_at(line, lower, userinfo_start, url_end)
        if at is None:
            pos = userinfo_start
            continue

        at_start, at_end = at
        userinfo = line[userinfo_start:at_start]
        scheme = match.group(0)
        parts.append(line[copied:start])
        if _ANY_CREDENTIAL_KEY.search(userinfo):
            # Recompute the end past any scheme separator so a password tail
            # after '@'/'%40' containing '://' or '%3A%2F%2F' cannot leak (R1).
            full_end_match = _PARAM_VALUE_END.search(line, at_end)
            full_end = (
                full_end_match.start() if full_end_match is not None else len(line)
            )
            mask_end = _trim_trailing_delims(line, at_end, full_end, full_end_match)
            parts.append(f"{scheme}*:*@")
            copied = mask_end
            pos = full_end
        else:
            parts.append(f"{scheme}*:*")
            parts.append(line[at_start:url_end])
            copied = url_end
            pos = url_end

    parts.append(line[copied:])
    return "".join(parts)


def _raw_userinfo_at(line: str, pos: int, url_end: int) -> int | None:
    """Find the userinfo '@' delimiter inside a raw '://' URL."""
    delim = _RAW_USERINFO_DELIM.search(line, pos, url_end)
    if delim is not None and delim.group(0) == ":":
        at = line.rfind("@", delim.end(), url_end)
        if at != -1:
            return at

    auth_match = _RAW_AUTHORITY_END.search(line, pos, url_end)
    auth_end = auth_match.start() if auth_match is not None else url_end
    at = line.rfind("@", pos, auth_end)
    return at if at > pos else None


def _mask_raw_credential_urls(line: str) -> str:
    """Mask whole raw URLs whose pre-'@' span carries a credential key.

    Runs before clean_camera_user_pass so a host:port URL with a path-style,
    hyphenated, or dotted credential holding '@' (such as
    rtsp://h:554/user=a_password=ab@TAIL) does not split at '@' and leak TAIL.
    """
    if "://" not in line or "@" not in line:
        return line

    parts: list[str] = []
    copied = 0
    pos = 0
    while True:
        start = line.find("://", pos)
        if start == -1:
            break
        userinfo_start = start + 3
        end_match = _RAW_URL_END.search(line, userinfo_start)
        url_end = end_match.start() if end_match is not None else len(line)
        at = _raw_userinfo_at(line, userinfo_start, url_end)
        if at is None:
            pos = userinfo_start
            continue

        userinfo = line[userinfo_start:at]
        if _ANY_CREDENTIAL_KEY.search(userinfo):
            # Recompute the end to whitespace only (not '&' or '://') so a
            # password tail after '@' holding '://' or '&' cannot leak (R1).
            full_end_match = _WHITESPACE.search(line, at + 1)
            full_end = (
                full_end_match.start() if full_end_match is not None else len(line)
            )
            mask_end = _trim_trailing_delims(line, at + 1, full_end, full_end_match)
            parts.append(line[copied:start])
            parts.append("://*:*@")
            copied = mask_end
            pos = full_end
        else:
            pos = url_end

    parts.append(line[copied:])
    return "".join(parts)


def scrub_encoded_credentials(line: str) -> str:
    """Mask percent-encoded URL credentials and log-only path/dotted secrets."""
    if "%" in line:
        line = _mask_encoded_url_userinfo(line)
        line = _mask_key_value_params(
            line, _ENCODED_CREDENTIAL_QUERY_KEY, _PARAM_VALUE_END
        )
    if "=" in line:
        line = _mask_key_value_params(line, _HYPHEN_API_KEY, _PARAM_VALUE_END)
        line = _mask_key_value_params(
            line, _PATH_OR_DOTTED_CREDENTIAL_KEY, _PARAM_VALUE_END
        )
    return line


def scrub_log_text(line: str) -> str:
    """Mask raw and percent-encoded camera credentials for server log lines."""
    from frigate.util.builtin import clean_camera_user_pass

    return scrub_encoded_credentials(
        clean_camera_user_pass(_mask_raw_credential_urls(line))
    )


def scrub_onvif_probe_result(
    result: dict[str, Any], scrub: Callable[[str], str] | None = None
) -> dict[str, Any]:
    """Return a shallow copy of an ONVIF probe result with candidate URIs masked."""
    mask = scrub or scrub_log_text
    sanitized = dict(result)
    for key in ("rtsp_candidates", "rtsp_tested"):
        entries = sanitized.get(key)
        if isinstance(entries, list):
            sanitized[key] = [
                {
                    **entry,
                    "uri": mask(entry["uri"])
                    if isinstance(entry.get("uri"), str)
                    else entry.get("uri"),
                }
                if isinstance(entry, dict) and "uri" in entry
                else entry
                for entry in entries
            ]
    return sanitized
