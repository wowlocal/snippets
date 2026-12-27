package com.khm.snippets.android.app

import com.khm.snippets.android.data.fake.SeedEntry
import com.khm.snippets.android.platform.AuthResult

/**
 * What a launch of a debug build asks of the app beyond the defaults (screens-system.md §8).
 *
 * @param seed Entries of an in-memory library that takes the place of the real one
 *   (`demo-seed=standard`).
 * @param reset A real library in an empty folder, one-time tips shown again, a vault key in memory
 *   and a scripted prompt (`ui-testing-reset=true`).
 * @param authAnswer What the scripted prompt answers (`ui-testing-auth=approve|cancel|fail`).
 * @param secureClipSeconds Lifetime of a copied secure body (`ui-testing-secure-clip-seconds`).
 * @param recoveryClipSeconds Lifetime of a copied recovery key or code (`ui-testing-recovery-clip-seconds`).
 */
data class LaunchOptions(
    val seed: List<SeedEntry>? = null,
    val reset: Boolean = false,
    val authAnswer: AuthResult? = null,
    val secureClipSeconds: Int? = null,
    val recoveryClipSeconds: Int? = null,
) {
    companion object {
        val Default = LaunchOptions()
    }
}
