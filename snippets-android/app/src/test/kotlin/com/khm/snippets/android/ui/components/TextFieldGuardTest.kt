package com.khm.snippets.android.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** A text field of Compose's own can lose a letter: see [SteadyTextField]. */
class TextFieldGuardTest {
    @Test
    fun everyTextFieldIsASteadyOne() {
        val bare = Regex("""\b(BasicTextField|BasicSecureTextField|OutlinedTextField|OutlinedSecureTextField|TextField|SecureTextField)\(""")
        val sources = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.toList()
        assertEquals(true, sources.any { it.name == "SteadyTextField.kt" })
        val users = sources.filter { file -> file.readLines().any { bare.containsMatchIn(it) } }.map { it.name }
        assertEquals(listOf("SteadyTextField.kt"), users)
    }
}
