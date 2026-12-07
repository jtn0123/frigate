package com.jtn.frigateviewer

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPatternTest {
    @Test
    fun productionPatternsGoThroughTheDeviceTestedRegistry() {
        val root = File("src/main")
        val registry = root.resolve("java/com/jtn/frigateviewer/AppPattern.kt")
        assertTrue(registry.isFile)
        val kotlinConstructor = Regex("""\bRegex\s*(?:\(|::|\.)|::\s*Regex\b|\btoRegex\b|\bRegex\s+as\b""")
        val javaPattern = Regex("""\b(?:Pattern|PatternKt)\s*\.|\bjava\.util\.regex\b""")
        val javaStringMethod = Regex("""\.\s*(?:matches|split|replaceAll|replaceFirst)\s*\(""")
        for (file in root.walkTopDown().filter { it.extension in setOf("kt", "java") && it != registry }) {
            val code = file.readText()
            assertFalse(file.path, kotlinConstructor.containsMatchIn(code) || javaPattern.containsMatchIn(code))
            if (file.extension == "java") assertFalse(file.path, javaStringMethod.containsMatchIn(code))
        }
    }

    @Test
    fun productionPatternsUsePortableSyntax() {
        // Normalize only the escapes, character classes, quantifiers and group forms the app uses.
        // A remaining delimiter, escape or special group needs an explicit portability review.
        val escape = Regex("""\\[pP]\{(?:L|N|Z|Cc|Cf|M|Nd|Pc|IsAlphabetic|IsWhite_Space)\}|\\u[0-9A-Fa-f]{4}|\\[^A-Za-z0-9]""")
        val characterClass = Regex("""\[[^\[\]\\]*\]""")
        val quantifier = Regex("""\{[0-9]+(?:,[0-9]*)?\}""")
        val riskySyntax = Regex("""[\\{}\[\]]|\(\?|[+*?]\+""")
        for (pattern in AppPattern.entries) {
            assertFalse(pattern.name, "&&" in pattern.source)
            val simple = pattern.source.replace(escape, "x").replace(characterClass, "x").replace(quantifier, "*")
                .replace("(?<!x)", "").replace("(?<=x)", "").replace("(?:", "(").replace("(?!", "(").replace("(?=", "(")
            assertFalse("${pattern.name}: ${pattern.source}", riskySyntax.containsMatchIn(simple))
        }
    }
}
