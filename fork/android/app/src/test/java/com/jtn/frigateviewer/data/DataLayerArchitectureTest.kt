package com.jtn.frigateviewer.data

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Keeps Jetpack Compose out of the data layer. */
class DataLayerArchitectureTest {
    @Test
    fun dataPackageDoesNotImportCompose() {
        val dir = File("src/main/java/com/jtn/frigateviewer/data")
        assertTrue("Expected data source directory at ${dir.absolutePath}", dir.isDirectory)
        val files = dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.toList()
        assertTrue("Expected Kotlin sources in ${dir.absolutePath}", files.isNotEmpty())

        val violations = mutableListOf<String>()
        for (file in files) {
            file.readLines().forEachIndexed { index, raw ->
                val line = raw.trim()
                val isComment = line.startsWith("//") || line.startsWith("/*") || line.startsWith("*")
                if (!isComment && ("androidx.compose." in line || line.startsWith("import androidx.compose"))) {
                    violations += "${file.relativeTo(dir)}:${index + 1}: $line"
                }
            }
        }
        assertTrue("Data layer must not depend on Compose:\n${violations.joinToString("\n")}", violations.isEmpty())
    }
}
