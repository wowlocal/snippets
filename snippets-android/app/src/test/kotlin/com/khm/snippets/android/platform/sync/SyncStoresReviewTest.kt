package com.khm.snippets.android.platform.sync

import com.khm.snippets.core.git.GitRepositoryLocation
import com.khm.snippets.core.git.GitSshHostKeyStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Defects found when the files of sync were reviewed. Each case fails until its defect is fixed. */
class SyncStoresReviewTest {
    @get:Rule val folder = TemporaryFolder()

    /** Trusting nothing after damage is right. Never being able to trust anything again is not. */
    @Test
    @Ignore("Review: a damaged ssh-hosts.json refuses every SSH host for ever; not even confirming the key again helps")
    fun aHostCanBeConfirmedAgainAfterTheListWasDamaged() {
        val file = File(folder.root, "ssh-hosts.json").apply { writeText("{") }
        val hosts = GitSshHostKeyStore(FileGitTrustedKeys(file))
        val location = (GitRepositoryLocation.parse("git@git.example:me/library.git") as GitRepositoryLocation.Ssh).location
        val key = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIJ0Sb0ZrkFictionalKeyForATestOnly0000000000"
        assertEquals(GitSshHostKeyStore.Verdict.UNKNOWN, hosts.check(GitSshHostKeyStore.hostId(location), key))
        assertTrue(hosts.trustPresentedKey(location, hosts.presentedKey(location)!!.fingerprint))
        assertEquals(GitSshHostKeyStore.Verdict.TRUSTED, hosts.check(GitSshHostKeyStore.hostId(location), key))
    }
}
