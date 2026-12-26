package com.khm.snippets.core.git

import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.git.testing.SetupDevice
import com.khm.snippets.core.git.testing.assertStrictlyValid
import com.khm.snippets.core.git.testing.datasetId
import com.khm.snippets.core.git.testing.editFile
import com.khm.snippets.core.git.testing.files
import com.khm.snippets.core.git.testing.goOfflineAtNextPush
import com.khm.snippets.core.git.testing.goOnline
import com.khm.snippets.core.git.testing.history
import com.khm.snippets.core.git.testing.loseAnswerOfNextPush
import com.khm.snippets.core.git.testing.removeFile
import com.khm.snippets.core.git.testing.show
import com.khm.snippets.core.git.testing.snippet
import com.khm.snippets.core.git.testing.withGitFixture
import com.khm.snippets.core.sync.engine.SyncHoldReason
import com.khm.snippets.core.vault.SecureSnippetStore.LibraryVaultAvailability
import com.khm.snippets.core.vault.VaultAuthenticationReason
import com.khm.snippets.core.vault.VaultAuthenticationResult
import java.io.IOException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Replacing a library's keys: the rotation half of `GitSyncSettingsMacTests.swift`. */
class GitSyncKeyRotationTest {
    private fun withDevices(body: suspend (GitFixture, (String) -> SetupDevice) -> Unit) = withGitFixture { fixture ->
        val devices = ArrayList<SetupDevice>()
        try {
            body(fixture) { name -> SetupDevice(fixture, name).also { devices.add(it) } }
        } finally {
            devices.forEach { it.close() }
        }
    }

    /** A device with a synced library that holds one ordinary and one secure snippet. */
    private suspend fun SetupDevice.start(mode: GitLibraryMode = GitLibraryMode.ENCRYPTED): Pair<String, UUID> {
        snippets = listOf(snippet())
        val code = create(mode)
        switchToGit()
        val secret = addSecure("Server Password", FIRST_SECRET)
        syncFully()
        return code to secret
    }

    private fun SetupDevice.lastReport(): Triple<GitKeyRotationReport.Outcome, GitKeyRotationReport.Reason?, Int> =
        reports.last().let { Triple(it.outcome, it.reason, it.attempts) }

    @Test fun replacingTheKeysMovesEveryDeviceToNewOnes() = keysAreReplaced(GitLibraryMode.ENCRYPTED)

    @Test fun replacingTheKeysOfAPlainTextLibrary() = keysAreReplaced(GitLibraryMode.PLAIN_TEXT)

    /**
     * One device replaces the library's keys. It keeps reading its secure snippets, the old code
     * opens nothing any more, and a device that was away reconnects with the new code: its secure
     * snippets, including one it never uploaded, are re-sealed under the library's new vault key.
     */
    private fun keysAreReplaced(mode: GitLibraryMode) = withDevices { fixture, device ->
        val first = device("first")
        val (code, shared) = first.start(mode)
        val second = device("second")
        second.join(code)
        second.switchToGit()
        val own = second.addSecure("Door Code", SECOND_SECRET)

        val oldCoordinates = first.coordinates!!
        val oldVault = first.vault.store.document!!
        val prompts = first.vaultPrompts
        val newCode = first.setup.rotateKeys().text
        assertNotEquals(code, newCode)
        assertEquals(1, first.reports.size, "one record per rotation")
        assertEquals(Triple(GitKeyRotationReport.Outcome.REPLACED, null, 1), first.lastReport())
        assertEquals(prompts + 1, first.vaultPrompts, "re-sealing the vault is the one owner check")
        assertEquals(VaultAuthenticationReason.ReplaceGitKeys, first.vault.owner.reasons.last())
        assertEquals(0, first.ownerPrompts)

        val coordinates = first.coordinates!!
        assertNotEquals(oldCoordinates.datasetId, coordinates.datasetId)
        assertEquals(mode, coordinates.mode)
        assertTrue(first.hasKey(coordinates.datasetId))
        assertFalse(first.hasKey(oldCoordinates.datasetId), "the old library key is gone")
        val newVault = first.vault.store.document!!
        assertNotEquals(oldVault.kid, newVault.kid)
        assertNotEquals(oldVault.record(shared)?.sealed, newVault.record(shared)?.sealed)
        assertNotEquals(oldVault.record(shared)?.contentHash, newVault.record(shared)?.contentHash)
        first.syncFully()
        assertEquals(FIRST_SECRET, first.secureContent(shared))
        assertEquals(listOf(snippet().content), first.snippets.map { it.content })

        // One ordinary commit replaced the library; the device then uploaded it again.
        val subjects = fixture.bareGit("log", "--format=%s", "main").split('\n')
        assertEquals(1, subjects.count { it == "Replace library keys" })
        assertEquals("Sync 2 records", subjects.first())
        assertTrue(fixture.show("snippets-sync.json").contains("\"schemaVersion\" : 2"))
        assertEquals(listOf("keys/recovery.json", "keys/vault.json"), fixture.files().filter { it.startsWith("keys/") })
        assertEquals(if (mode == GitLibraryMode.PLAIN_TEXT) 1 else 2, fixture.files().count { it.startsWith("records/") })
        fixture.assertStrictlyValid()

        // The device that was away stops, and says what to do.
        assertEquals(GitSyncRoundResult.NOT_SYNCED, second.sync.syncNow())
        assertEquals("git_library_replaced", second.sync.attentionDetail)
        assertTrue(second.status().needsReconnect)
        val found = assertIs<GitInspection.Library>(second.setup.inspect(second.form()))
        assertFalse(found.keyAvailable)
        assertTrue(second.setup.replacesActiveLibrary(second.form(), found.datasetId))
        assertTrue(mode == GitLibraryMode.ENCRYPTED || second.setup.needsPlainTextConsent(found.datasetId, mode, second.form()))
        assertFailsWith<GitSetupFailure.IncorrectRecoveryCode>("the old code does not open the new library") { second.join(code) }
        assertEquals(oldCoordinates, second.coordinates)
        val secondPrompts = second.vaultPrompts
        second.join(newCode)
        assertEquals(secondPrompts + 1, second.vaultPrompts, "moving its secure snippets asks once")
        assertEquals(VaultAuthenticationReason.FollowReplacedGitKeys, second.vault.owner.reasons.last())
        assertFalse(second.hasKey(oldCoordinates.datasetId))
        assertEquals(newVault.kid, second.vault.store.document?.kid)
        second.syncFully()
        assertEquals(listOf(FIRST_SECRET, SECOND_SECRET), listOf(second.secureContent(shared), second.secureContent(own)))
        assertEquals(1, second.snippets.size, "nothing is duplicated")

        // What that device had kept to itself reaches the others under the new keys.
        first.syncFully()
        assertEquals(SECOND_SECRET, first.secureContent(own))

        val third = device("third")
        assertFailsWith<GitSetupFailure.IncorrectRecoveryCode> { third.join(code) }
        third.join(newCode)
        third.switchToGit()
        assertEquals(listOf(FIRST_SECRET, SECOND_SECRET), listOf(third.secureContent(shared), third.secureContent(own)))
        for (hidden in listOf(FIRST_SECRET, SECOND_SECRET, "Server Password", "Door Code", code, newCode)) {
            assertFalse(fixture.history().contains(hidden))
        }
    }

    /** A device that cannot open its own secure snippets cannot move them to the new key. It is told before anything is saved. */
    @Test fun aDeviceWithoutItsVaultKeyIsToldBeforeFollowingNewKeys() = withDevices { _, device ->
        val first = device("first")
        val (code, _) = first.start()
        val second = device("second")
        second.join(code)
        second.switchToGit()
        val stranded = second.vault.store.document!!
        second.vault.keys.inner.delete(stranded.kid)
        second.vault.store.reload()
        assertEquals(LibraryVaultAvailability.KEY_MISSING, second.vault.store.libraryVaultAvailability)
        val joined = second.coordinates
        val newCode = first.setup.rotateKeys().text
        first.syncFully()
        assertEquals(1, assertFailsWith<GitSetupFailure.DifferentVault> { second.join(newCode) }.secureCount)
        assertEquals(joined, second.coordinates)
        assertEquals(stranded, second.vault.store.document)
    }

    /** The library key can be there without the vault's. Moving secure snippets still takes the latter, so the code is asked for. */
    @Test fun aLibraryKeyWithoutTheVaultKeyStillAsksForTheCode() = withDevices { _, device ->
        val first = device("first")
        val (code, shared) = first.start()
        val second = device("second")
        second.join(code)
        second.switchToGit()
        val newCode = first.setup.rotateKeys().text
        first.syncFully()
        val scope = first.coordinates!!.keyScope
        second.connection.keys.install(first.connection.keys.material(scope)!!, scope)
        assertFailsWith<GitSetupFailure.RecoveryCodeRequired> { second.join() }
        second.join(newCode)
        second.syncFully()
        assertEquals(FIRST_SECRET, second.secureContent(shared))
    }

    /** Only a device that follows its own library re-seals. Joining another library with a vault in use is refused. */
    @Test fun aVaultInUseIsNeverMovedToAnotherLibrary() = withDevices { _, device ->
        val first = device("first")
        val code = first.create()
        val second = device("second")
        second.create(form = second.form(branch = "own"))
        second.addSecure("Door Code", SECOND_SECRET)
        val vault = second.vault.store.document
        // Connected to its own branch and not syncing it: `main` is no replacement of anything.
        assertFailsWith<GitSetupFailure.DifferentVault> { second.join(code) }
        assertEquals(vault, second.vault.store.document)
    }

    @Test fun aLostAnswerWhileReplacingTheKeysStillCompletes() = withDevices { fixture, device ->
        val first = device("first")
        val (code, secret) = first.start()
        val old = first.coordinates!!
        fixture.server.loseAnswerOfNextPush()
        val newCode = first.setup.rotateKeys().text
        assertNotEquals(code, newCode)
        assertNotEquals(old.datasetId, first.coordinates!!.datasetId)
        first.syncFully()
        assertEquals(FIRST_SECRET, first.secureContent(secret))
    }

    /**
     * The replacing push lands, its answer is lost and the repository cannot be asked. The device
     * keeps the new keys and shows the code; reconnecting then needs none.
     */
    @Test fun anUnconfirmedKeyReplacementIsFinishedByReconnecting() = withDevices { fixture, device ->
        val first = device("first")
        val (_, secret) = first.start()
        val old = first.coordinates!!
        val oldVault = first.vault.store.document!!
        fixture.server.loseAnswerOfNextPush(thenOffline = true)
        val failure = assertFailsWith<GitSetupFailure.RotationUncertain> { first.setup.rotateKeys() }
        fixture.server.goOnline()
        assertEquals(Triple(GitKeyRotationReport.Outcome.UNCERTAIN, null, 1), first.lastReport())
        assertEquals(old, first.coordinates)
        assertEquals(oldVault, first.vault.store.document)
        val replacement = fixture.datasetId()
        assertNotEquals(old.datasetId, replacement)
        assertTrue(first.hasKey(replacement))

        assertEquals(GitSyncRoundResult.NOT_SYNCED, first.sync.syncNow())
        assertTrue(first.status().needsReconnect)
        assertTrue(first.join().keyAvailable)
        assertFalse(first.status().needsReconnect)
        assertFalse(first.hasKey(old.datasetId))
        first.syncFully()
        assertEquals(FIRST_SECRET, first.secureContent(secret))

        val second = device("second")
        second.join(failure.recoveryCode.text)
        second.switchToGit()
        assertEquals(FIRST_SECRET, second.secureContent(secret), "the code that was shown is the library's code")
    }

    /** The replacing push never arrives and the repository cannot be asked: the old library and its code go on working. */
    @Test fun anUnconfirmedKeyReplacementThatNeverLandedChangesNothing() = withDevices { fixture, device ->
        val first = device("first")
        val (code, secret) = first.start()
        val old = first.coordinates!!
        val before = fixture.head()
        fixture.server.goOfflineAtNextPush()
        val unused = assertFailsWith<GitSetupFailure.RotationUncertain> { first.setup.rotateKeys() }.recoveryCode.text
        fixture.server.goOnline()
        assertEquals(before, fixture.head())
        assertEquals(old, first.coordinates)
        first.syncFully()
        val final = first.setup.rotateKeys().text
        first.syncFully()
        assertEquals(FIRST_SECRET, first.secureContent(secret))
        val second = device("second")
        for (dead in listOf(code, unused)) assertFailsWith<GitSetupFailure.IncorrectRecoveryCode> { second.join(dead) }
        second.join(final)
    }

    /** The repository takes the new library but the device cannot save its own move. The code is shown, and reconnecting finishes it. */
    @Test fun aKeyReplacementTheDeviceCouldNotSaveIsFinishedByReconnecting() {
        for (broken in listOf("vault", "settings", "token")) withDevices { fixture, device ->
            val first = device("first-$broken")
            val (_, secret) = first.start()
            val old = first.coordinates!!
            when (broken) {
                "vault" -> first.vault.io.beforeWrite = { file, _ -> if (file.name == "vault.json") throw IOException("full") }
                "settings" -> first.settings.failSaving = true
                else -> first.secrets.before = { if (it == "store:git-access-token-v1") throw IOException("full") }
            }
            val failure = assertFailsWith<GitSetupFailure.RotatedButNotSaved>(broken) { first.setup.rotateKeys() }
            first.vault.io.beforeWrite = { _, _ -> }
            first.settings.failSaving = false
            first.secrets.before = {}
            assertEquals(Triple(GitKeyRotationReport.Outcome.REPLACED_NOT_SAVED, null, 1), first.lastReport())
            assertEquals(old, first.coordinates)
            assertNotEquals(old.datasetId, fixture.datasetId())
            assertEquals(FIRST_SECRET, first.secureContent(secret), "the device still reads what it has")
            // The old connection still has its token, so nothing has to be typed.
            assertTrue(first.join(form = first.form(token = "")).keyAvailable)
            first.syncFully()
            assertEquals(FIRST_SECRET, first.secureContent(secret))
            val second = device("second-$broken")
            second.join(failure.recoveryCode.text)
            second.switchToGit()
            assertEquals(FIRST_SECRET, second.secureContent(secret))
        }
    }

    /** With nothing to re-seal nothing unlocks a vault, so the owner is asked directly. Declining leaves everything as it was. */
    @Test fun replacingTheKeysWithNothingToResealStillAsksTheOwner() = withDevices { fixture, device ->
        val first = device("first")
        first.snippets = listOf(snippet())
        val code = first.create()
        fixture.removeFile("keys/vault.json")
        val second = device("second")
        second.join(code)
        second.switchToGit()
        assertNull(second.vault.store.document)
        val old = second.coordinates!!
        second.setup.replaceRecoveryCode()
        assertEquals(1, second.ownerPrompts, "a new code without a vault to unlock asks the owner")

        val head = fixture.head()
        val keys = second.storedKeys()
        for (refusal in listOf(VaultAuthenticationResult.CANCELLED, VaultAuthenticationResult.LOCKOUT)) {
            second.owner.result = refusal
            assertEquals(refusal, assertFailsWith<GitSetupFailure.VaultAuthentication> { second.setup.rotateKeys() }.result)
            assertFailsWith<GitSetupFailure.VaultAuthentication> { second.setup.replaceRecoveryCode() }
        }
        second.owner.throwing = IllegalStateException("no activity")
        assertFailsWith<GitSetupFailure.VaultAuthentication> { second.setup.rotateKeys() }
        second.owner.throwing = null
        assertEquals(head, fixture.head())
        assertEquals(old, second.coordinates)
        assertEquals(keys, second.storedKeys(), "the prepared vault key is gone")
        assertEquals(Triple(GitKeyRotationReport.Outcome.NOT_REPLACED, GitKeyRotationReport.Reason.AUTHENTICATION, 0), second.lastReport())

        second.owner.result = VaultAuthenticationResult.SUCCESS
        second.setup.rotateKeys()
        assertEquals(0, second.vaultPrompts, "no vault was unlocked")
        assertNotEquals(old.datasetId, second.coordinates!!.datasetId)
        assertTrue("keys/vault.json" in fixture.files(), "the new library has a vault of its own")
        assertEquals(GitSecureSnippetsStatus.READY, second.status().secureSnippets)
        second.syncFully()
    }

    /** A store that shares its entries with other devices would delete the key there too, before they reconnected. */
    @Test fun aLibraryKeySharedBetweenDevicesIsKeptWhenTheKeysAreReplaced() = withGitFixture { fixture ->
        SetupDevice(fixture, "shared", sharedKeys = true).use { first ->
            first.create()
            first.switchToGit()
            val old = first.coordinates!!
            first.setup.rotateKeys()
            assertTrue(first.hasKey(first.coordinates!!.datasetId))
            assertTrue(first.hasKey(old.datasetId), "other devices still need it")
        }
    }

    /** Rounds run between the vault check and the replacing push. What they bring is checked before the old library is dropped. */
    @Test fun theVaultIsCheckedAgainRightBeforeTheKeysAreReplaced() = withDevices { fixture, device ->
        val first = device("first")
        first.start()
        val head = fixture.head()
        val keys = first.storedKeys()
        val vault = first.vault.store.document
        first.sync.afterRound = { first.vault.sync.pendingConflicts = true }
        assertFailsWith<GitSetupFailure.PendingSecureConflicts> { first.setup.rotateKeys() }
        assertEquals(Triple(GitKeyRotationReport.Outcome.NOT_REPLACED, GitKeyRotationReport.Reason.PENDING_SECURE_CONFLICTS, 1), first.lastReport())
        assertEquals(head, fixture.head())
        assertEquals(vault, first.vault.store.document)
        assertEquals(keys, first.storedKeys(), "the prepared keys are gone")
    }

    /** The new library would lack it, and with the old one its last version that could be sent is gone. */
    @Test fun aRecordThatCannotBeSyncedKeepsTheKeys() = withDevices { fixture, device ->
        val first = device("first")
        first.start()
        val head = fixture.head()
        val keys = first.storedKeys()
        val held = mapOf(UUID.randomUUID() to SyncHoldReason.RECORD_TOO_LARGE)
        first.sync.heldRecords = held
        assertEquals(held, assertFailsWith<GitSetupFailure.HeldRecords> { first.setup.rotateKeys() }.records)
        assertEquals(Triple(GitKeyRotationReport.Outcome.NOT_REPLACED, GitKeyRotationReport.Reason.NOT_SYNCING, 0), first.lastReport())
        assertEquals(head, fixture.head())
        assertEquals(keys, first.storedKeys(), "the prepared keys are gone")
        first.sync.heldRecords = emptyMap()
        first.setup.rotateKeys()
    }

    @Test fun replacingTheKeysNeedsActiveSyncAndTheOwner() = withDevices { fixture, device ->
        val first = device("first")
        first.create()
        assertFailsWith<GitSetupFailure.SyncBeforeRotation> { first.setup.rotateKeys() }
        assertEquals(Triple(GitKeyRotationReport.Outcome.NOT_REPLACED, GitKeyRotationReport.Reason.NOT_SYNCING, 0), first.lastReport())
        first.switchToGit()
        first.addSecure("Server Password", FIRST_SECRET)
        first.syncFully()
        val before = Triple(fixture.head(), first.coordinates, first.vault.store.document)
        val keys = first.storedKeys()
        fun assertUnchanged() {
            assertEquals(before, Triple(fixture.head(), first.coordinates, first.vault.store.document))
            assertEquals(keys, first.storedKeys())
        }
        first.vault.owner.result = VaultAuthenticationResult.FAILED
        assertFailsWith<GitSetupFailure.VaultAuthentication> { first.setup.rotateKeys() }
        assertUnchanged()
        first.vault.owner.result = VaultAuthenticationResult.SUCCESS

        first.sync.isBusy = true
        assertFailsWith<GitSetupFailure.Busy> { first.setup.rotateKeys() }
        assertEquals(GitKeyRotationReport.Reason.BUSY, first.reports.last().reason)
        first.sync.isBusy = false
        assertUnchanged()

        // The key store refuses the new library key: nothing is pushed on the strength of it.
        first.secrets.before = { if (it.startsWith("store:git-library")) throw IOException("locked") }
        assertFailsWith<GitSetupFailure.KeyUnavailable> { first.setup.rotateKeys() }
        assertEquals(GitKeyRotationReport.Reason.KEY_STORAGE, first.reports.last().reason)
        first.secrets.before = {}
        assertUnchanged()

        // Sync itself does not get through.
        fixture.server.intercept = { com.khm.snippets.core.git.testing.LOST_ANSWER }
        assertFailsWith<GitSetupFailure.Unreachable> { first.setup.rotateKeys() }
        fixture.server.goOnline()
        assertUnchanged()
    }

    /** Another device's commit between the round and the push is synced first; the keys are replaced on the next try. */
    @Test fun aBranchThatMovesIsSyncedAgain() = withDevices { fixture, device ->
        val first = device("first")
        val (_, secret) = first.start()
        val keys = first.storedKeys()
        first.sync.afterRound = {
            first.sync.afterRound = {}
            fixture.editFile("README.md") { "$it\nnote\n" }
        }
        first.setup.rotateKeys()
        assertEquals(Triple(GitKeyRotationReport.Outcome.REPLACED, null, 2), first.lastReport())
        first.syncFully()
        assertEquals(FIRST_SECRET, first.secureContent(secret))

        // One that never rests is given up on, and the keys made for it go.
        val before = first.storedKeys()
        assertEquals(keys.size, before.size, "the retired keys are gone")
        var edits = 0
        first.sync.afterRound = { fixture.editFile("README.md") { "$it\n${edits++}\n" } }
        assertFailsWith<GitSetupFailure.Unreachable> { first.setup.rotateKeys() }
        assertEquals(Triple(GitKeyRotationReport.Outcome.NOT_REPLACED, GitKeyRotationReport.Reason.BRANCH_MOVED, 3), first.lastReport())
        assertEquals(before, first.storedKeys())
    }

    /** Sync that fails to start again does not hide the outcome of the push. */
    @Test fun aCoordinatorThatCannotResumeDoesNotLoseTheCode() = withDevices { fixture, device ->
        val first = device("first")
        first.start()
        first.sync.failRestart = IllegalStateException("could not build a transport")
        val code = first.setup.rotateKeys().text
        first.sync.failRestart = null
        assertEquals(fixture.datasetId(), first.coordinates!!.datasetId)
        first.syncFully()
        device("second").join(code)
    }

    private companion object {
        const val FIRST_SECRET = "correct horse battery staple"
        const val SECOND_SECRET = "4711 is not the code"
    }
}
