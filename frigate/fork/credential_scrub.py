"""Helpers for keeping camera credentials out of server logs (E56)."""

import re
from collections.abc import Callable
from typing import Any

from frigate.const import _CREDENTIAL_QUERY_KEYS

# Scheme separator with at least one percent-encoded character (literal "://"
# is already handled by _mask_url_userinfo in frigate.util.builtin).
_ENCODED_SCHEME_SEP = re.compile(
    r"(?i)(?:%3A(?:/|%2F)(?:/|%2F)|:(?:/%2F|%2F(?:/|%2F)))"
)
_ENCODED_URL_END = re.compile(r"""(?i)[\s&"'<>)\]}]|(?::|%3A)(?:/|%2F)(?:/|%2F)""")
_ENC_USERINFO_DELIM = re.compile(r"(?i)[\s/?#:\[\]&]|%2F|%3F|%23|%3A|%5B|%5D")
_ENC_AUTHORITY_END = re.compile(r"(?i)[\s/?#&]|%2F|%3F|%23")
_ANY_CREDENTIAL_KEY = re.compile(
    rf"(?i)(?:[?&_/.]|%3F|%26|%2F|%2E|%5F){_CREDENTIAL_QUERY_KEYS}(?:=|%3D)"
)
_ENCODED_CREDENTIAL_QUERY_PARAM = re.compile(
    rf"""(?i)((?:[?&_/.]|%3F|%26|%2F|%2E|%5F){_CREDENTIAL_QUERY_KEYS}%3D)[^&\s"'<>)\]]*"""
)
_PATH_OR_DOTTED_CREDENTIAL_PARAM = re.compile(
    r"""(?i)([_/.](?:pass(?:word|wd)?|pwd|(?:[a-z_]*_)?token|(?:[a-z_]*_)?secret|client_private|api_?key)=)[^&\s"'<>)\]]*"""
)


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
            parts.append(f"{scheme}*:*@")
        else:
            parts.append(f"{scheme}*:*")
            parts.append(line[at_start:url_end])
        copied = url_end
        pos = url_end

    parts.append(line[copied:])
    return "".join(parts)


def scrub_encoded_credentials(line: str) -> str:
    """Mask percent-encoded URL credentials and path/dotted secret parameters."""
    if "%" in line:
        line = _mask_encoded_url_userinfo(line)
        line = _ENCODED_CREDENTIAL_QUERY_PARAM.sub(r"\1*", line)
    if "=" in line:
        line = _PATH_OR_DOTTED_CREDENTIAL_PARAM.sub(r"\1*", line)
    return line


def scrub_onvif_probe_result(
    result: dict[str, Any], scrub: Callable[[str], str]
) -> dict[str, Any]:
    """Return a shallow copy of an ONVIF probe result with candidate URIs masked."""
    sanitized = dict(result)
    for key in ("rtsp_candidates", "rtsp_tested"):
        entries = sanitized.get(key)
        if isinstance(entries, list):
            sanitized[key] = [
                {
                    **entry,
                    "uri": scrub(entry["uri"])
                    if isinstance(entry.get("uri"), str)
                    else entry.get("uri"),
                }
                if isinstance(entry, dict) and "uri" in entry
                else entry
                for entry in entries
            ]
    return sanitized
