package com.jtn.frigateviewer

private const val SPACE = """\p{IsWhite_Space}"""
private const val OCTET = """(\p{Nd}{1,3})"""
private const val NAME_STAMP = """\p{Nd}{4}-\p{Nd}{2}-\p{Nd}{2} \p{Nd}{2}\.\p{Nd}{2}\.\p{Nd}{2}"""

// Spell out Android's Unicode word characters so redaction works the same way on the JVM.
private const val WORD_CHARS = """\p{IsAlphabetic}\p{M}\p{Nd}\p{Pc}\u200C\u200D"""

/** Patterns used by the viewer. Device tests compile each entry with Android's regex engine. */
internal enum class AppPattern(val source: String, private vararg val options: RegexOption) {
    JWT("""[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+"""),
    UNSAFE_FILENAME("""[^\p{L}\p{N} ._-]"""),
    REQUEST_PATH("""(?:^|[\p{IsWhite_Space}(="'])/\P{IsWhite_Space}"""),
    SEPARATORS("""[\p{Z}\p{Cc}\p{Cf}]+"""),
    FRIGATE_AUTH("""\{$SPACE*"(?:detail|message)"$SPACE*:$SPACE*"Authentication required"$SPACE*\}"""),
    VERSION("""\p{Nd}+\.\p{Nd}+(?:[.\-+a-zA-Z0-9_]+)?"""),
    SECTION("""\[[A-Za-z]{1,24}\]"""),
    SETTING_NAME("""[A-Za-z]{1,32}"""),
    CONF_SUFFIX("""\.conf$""", RegexOption.IGNORE_CASE),
    NATIVE_DNS("""DNS host "[^"]*"""", RegexOption.IGNORE_CASE),

    // Marks and modifiers can decorate a log separator. Never let them hide the following address.
    IPV4(
        """(?<![\p{Lu}\p{Ll}\p{Lt}\p{Lo}\p{Nl}\p{Nd}\p{Pc}])$OCTET\.$OCTET\.$OCTET\.$OCTET(?![$WORD_CHARS])""",
    ),
    IPV6("""(?<![0-9A-Za-z:.])[0-9A-Fa-f]{0,4}(?::[0-9A-Fa-f]{0,4}){2,7}(?![0-9A-Za-z:])"""),
    KEY("""(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{42}[AEIMQUYcgkosw048]=(?![A-Za-z0-9+/=])"""),
    HOSTNAME("""(?<![$WORD_CHARS.-])(?:[$WORD_CHARS-]+\.)+[a-z][$WORD_CHARS-]*(?![$WORD_CHARS.-])""", RegexOption.IGNORE_CASE),
    WORKER("""worker \p{Nd}+ - (started|stopped)"""),
    GENERATED_NAME("""(.+) $NAME_STAMP(?: - ($NAME_STAMP) (Z|[+-]\p{Nd}{4}))?"""),
    UNSAFE_CAMERA_LABEL("""[^A-Za-z0-9 _-]"""),
    WORD("""[a-z]+"""),
    CAMEL("""([a-z])([A-Z])"""),
    HEIGHT("""(?<![0-9])\p{Nd}{3,4}x(\p{Nd}{3,4})(?![0-9])|(?<![0-9])(\p{Nd}{3,4})p(?![a-z])"""),
    RELEASE("""v?(\p{Nd}{1,9})\.(\p{Nd}{1,9})\.\p{Nd}+(?:[-+][A-Za-z0-9][A-Za-z0-9.+-]*)?"""),
    SHA256_HEX("""^[0-9a-fA-F]{64}$"""),
    HTML_TAG("""<[^>]+>"""),
    MARKDOWN_LINK("""\[([^\]]+)\]\(([^)]+)\)"""),
    ;

    val regex: Regex by lazy { Regex(source, options.toSet()) }
}
