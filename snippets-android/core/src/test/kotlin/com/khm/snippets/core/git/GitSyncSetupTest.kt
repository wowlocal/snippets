package com.khm.snippets.core.git

import com.khm.snippets.core.git.testing.FakeForge
import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.git.testing.SetupDevice
import com.khm.snippets.core.git.testing.SoftwareSshSigner
import com.khm.snippets.core.git.testing.SshServer
import com.khm.snippets.core.git.testing.assertStrictlyValid
import com.khm.snippets.core.git.testing.code
import com.khm.snippets.core.git.testing.createForeignBranch
import com.khm.snippets.core.git.testing.datasetId
import com.khm.snippets.core.git.testing.files
import com.khm.snippets.core.git.testing.history
import com.khm.snippets.core.git.testing.keyAccount
import com.khm.snippets.core.git.testing.keyFile
import com.khm.snippets.core.git.testing.lastMessage
import com.khm.snippets.core.git.testing.removeFile
import com.khm.snippets.core.git.testing.show
import com.khm.snippets.core.git.testing.snippet
import com.khm.snippets.core.git.testing.withGitFixture
import com.khm.snippets.core.sync.engine.SyncHoldReason
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.SecureSnippetStore.LibraryVaultAvailability
import com.khm.snippets.core.vault.VaultAuthenticationReason
import java.io.File
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Creating, joining and looking after a Git library, against the real `git http-backend`:
 * the setup half of `GitSyncSettingsMacTests.swift`. Replacing the keys is in
 * [GitSyncKeyRotationTest], failures at every request in [GitSyncSetupFaultTest].
 */
class GitSyncSetupTest {
    private val someCode = GitSyncRecovery.Kit.generate(UUID.randomUUID()).code

    private fun withDevices(body: suspend (GitFixture, (String) -> SetupDevice) -> Unit) = withGitFixture { fixture ->
        val devices = ArrayList<SetupDevice>()
        try {
            body(fixture) { name -> SetupDevice(fixture, name).also { devices.add(it) } }
        } finally {
            devices.forEach { it.close() }
        }
    }

    // MARK: Creating and joining

    @Test fun createThenJoinFromASecondDeviceWithTheRecoveryCode() = withDevices { fixture, device ->
        val first = device("first")
        first.snippets = listOf(snippet())
        val code = first.create()
        assertTrue(first.status().isReady)
        assertFalse(first.status().isActive, "connecting alone never switches providers")
        assertEquals(0, first.sync.rounds)
        first.switchToGit()
        assertEquals(1, fixture.files().count { it.startsWith("records/") })

        val second = device("second")
        val found = assertIs<GitInspection.Library>(second.setup.inspect(second.form()))
        assertEquals(GitInspection.Library(fixture.datasetId(), GitLibraryMode.ENCRYPTED, keyAvailable = false, recoveryAvailable = true), found)
        assertFailsWith<GitSetupFailure.RecoveryCodeRequired> { second.setup.connect(second.form(), found.datasetId) }
        assertFailsWith<GitSetupFailure.InvalidRecoveryCode> { second.setup.connect(second.form(), found.datasetId, recoveryCode = "not a code") }
        assertFailsWith<GitSetupFailure.IncorrectRecoveryCode> { second.setup.connect(second.form(), found.datasetId, recoveryCode = someCode) }
        assertNull(second.coordinates)
        assertEquals(emptySet(), second.storedKeys(), "a refused code leaves nothing behind")
        assertEquals(GitSetupOutcome.Connected, second.setup.connect(second.form(), found.datasetId, recoveryCode = " ${code.lowercase()} "))
        assertTrue(second.status().isReady)
        second.switchToGit()
        assertEquals(listOf(snippet().content), second.snippets.map { it.content })
        // Joining again needs no code.
        assertTrue(second.join().keyAvailable)
        fixture.assertStrictlyValid()
        assertFalse(fixture.history().contains(code))
    }

    /** What the setup writes is exactly a library: nothing that names the device, the account or the address. */
    @Test fun aNewLibraryHoldsOnlyItsFiles() = withDevices { fixture, device ->
        device("first").create()
        assertEquals(listOf("README.md", "keys/recovery.json", "keys/vault.json", "snippets-sync.json"), fixture.files())
        assertEquals("1", fixture.bareGit("rev-list", "--count", "main"))
        assertFalse(fixture.history().contains(fixture.username))
        assertFalse(fixture.history().contains("127.0.0.1"))
    }

    /** Another device made a library between `inspect` and `createLibrary`: it is reported, and nothing of ours stays. */
    @Test fun aLibraryCreatedMeanwhileIsNotReplaced() = withDevices { fixture, device ->
        val first = device("first")
        val second = device("second")
        assertEquals(GitInspection.Empty, second.setup.inspect(second.form()))
        first.create()
        val head = fixture.head()
        val failure = assertFailsWith<GitSetupFailure.LibraryExists> { second.setup.createLibrary(second.form()) }
        assertEquals(fixture.datasetId(), failure.datasetId)
        // In the middle of the push, too.
        fixture.bareGit("update-ref", "-d", "refs/heads/main")
        fixture.server.beforeNextReceivePack { fixture.bareGit("update-ref", "refs/heads/main", head.hex) }
        assertFailsWith<GitSetupFailure.LibraryExists> { second.setup.createLibrary(second.form()) }
        assertEquals(head, fixture.head())
        assertNull(second.coordinates)
        assertEquals(emptySet(), second.storedKeys())
    }

    @Test fun aPlainTextLibraryIsReadableAndNeedsConsent() = withDevices { fixture, device ->
        val first = device("plain")
        first.snippets = listOf(snippet())
        // The address of the test server is one nobody can vouch for without asking it.
        val code = first.create(GitLibraryMode.PLAIN_TEXT)
        assertEquals(GitLibraryMode.PLAIN_TEXT, first.coordinates?.mode)
        first.switchToGit()
        assertEquals("snippets/settings-git-617a0002.md", fixture.files().single { it.startsWith("snippets/") })
        assertTrue(fixture.show("snippets/settings-git-617a0002.md").contains(snippet().content))
        assertFalse(first.setup.needsPlainTextConsent(first.coordinates!!.datasetId, GitLibraryMode.PLAIN_TEXT, first.form()))
        assertTrue(first.setup.needsPlainTextConsent(first.coordinates!!.datasetId, GitLibraryMode.PLAIN_TEXT, first.form(branch = "mirror")))
        assertTrue(first.setup.needsPlainTextConsent(UUID.randomUUID(), GitLibraryMode.PLAIN_TEXT, first.form()))

        val second = device("plain-2")
        val found = assertIs<GitInspection.Library>(second.setup.inspect(second.form()))
        assertEquals(GitLibraryMode.PLAIN_TEXT, found.mode)
        assertTrue(second.setup.needsPlainTextConsent(found.datasetId, found.mode, second.form()))
        assertFalse(second.setup.needsPlainTextConsent(found.datasetId, GitLibraryMode.ENCRYPTED, second.form()))
        // Agreeing to something else than what is there connects nothing.
        assertFailsWith<GitSetupFailure.LibraryChanged> { second.setup.connect(second.form(), found.datasetId, GitLibraryMode.ENCRYPTED, code) }
        second.setup.connect(second.form(), found.datasetId, found.mode, code)
        second.switchToGit()
        assertEquals(listOf(snippet().content), second.snippets.map { it.content })
    }

    @Test fun aPublicRepositoryIsRefusedForPlainText() = withDevices { fixture, device ->
        val forge = FakeForge(fixture.engine())
        val first = SetupDevice(fixture, "visible", httpEngine = forge)
        val expected = mapOf(
            200 to GitRepositoryVisibility.PUBLIC, 401 to GitRepositoryVisibility.PRIVATE, 403 to GitRepositoryVisibility.PRIVATE,
            404 to GitRepositoryVisibility.PRIVATE, 500 to GitRepositoryVisibility.UNKNOWN,
        )
        for ((status, visibility) in expected) {
            forge.anonymous = { GitHttpResponse(status, mapOf("Content-Type" to "application/x-git-upload-pack-advertisement; charset=x"), ByteArray(0)) }
            assertEquals(visibility, first.setup.repositoryVisibility(first.form()), "$status")
        }
        assertTrue(forge.anonymousRequests.all { "Authorization" !in it.headers.map { header -> header.first } })
        // A login page is not a repository, and a redirect elsewhere is not an answer.
        forge.anonymous = { GitHttpResponse(200, mapOf("Content-Type" to "text/html"), ByteArray(0)) }
        assertEquals(GitRepositoryVisibility.UNKNOWN, first.setup.repositoryVisibility(first.form()))
        forge.anonymous = { GitHttpResponse(301, mapOf("Location" to "https://elsewhere.example/info/refs?service=git-upload-pack"), ByteArray(0)) }
        assertEquals(GitRepositoryVisibility.UNKNOWN, first.setup.repositoryVisibility(first.form()))
        assertEquals(1, forge.anonymousRequests.count { it.url.contains("/repo.git/") && forge.anonymousRequests.last() === it })
        forge.anonymous = { request ->
            if (request.url.contains("/moved/")) GitHttpResponse(404, emptyMap(), ByteArray(0))
            else GitHttpResponse(302, mapOf("Location" to "/moved/info/refs?service=git-upload-pack"), ByteArray(0))
        }
        assertEquals(GitRepositoryVisibility.PRIVATE, first.setup.repositoryVisibility(first.form()))

        forge.anonymous = { GitHttpResponse(200, mapOf("Content-Type" to "application/x-git-upload-pack-advertisement"), ByteArray(0)) }
        assertFailsWith<GitSetupFailure.PublicRepository> { first.setup.createLibrary(first.form(), GitLibraryMode.PLAIN_TEXT, confirmedPrivate = true) }
        forge.anonymous = { throw GitRemoteFailure.Unreachable("network") }
        assertFailsWith<GitSetupFailure.VisibilityUnknown> { first.setup.createLibrary(first.form(), GitLibraryMode.PLAIN_TEXT) }
        assertNull(fixture.headOrNull())
        assertEquals(emptySet(), first.storedKeys())
        first.setup.createLibrary(first.form(), GitLibraryMode.PLAIN_TEXT, confirmedPrivate = true)
        first.close()
    }

    @Test fun onlyKnownForgesAreAskedForAnSshAddress() {
        fun probe(address: String) = GitVisibilityCheck.probe(GitRepositoryLocation.parse(address))
        val query = "/info/refs?service=git-upload-pack"
        assertEquals("https://github.com/me/lib.git$query", probe("git@github.com:me/lib.git"))
        assertEquals("https://github.com/me/lib.git$query", probe("ssh://git@ssh.github.com:443/me/lib.git"))
        assertEquals("https://gitlab.com/me/lib$query", probe("ssh://git@altssh.gitlab.com:443/me/lib"))
        assertEquals("https://codeberg.org/me/lib$query", probe("git@codeberg.org:me/lib"))
        assertEquals("https://bitbucket.org/me/lib$query", probe("git@bitbucket.org:me/lib"))
        assertEquals("https://git.example.com:8443/me/lib$query", probe("https://git.example.com:8443/me/lib/"))
        for (unknown in listOf("ssh://git@github.com:2222/me/lib", "git@work:me/lib", "ssh://git@altssh.gitlab.com/me/lib", "git@git.example.com:me/lib")) {
            assertNull(probe(unknown), unknown)
        }
    }

    // MARK: The form

    @Test fun theFormIsCheckedBeforeAnythingIsAsked() = withDevices { fixture, device ->
        val first = device("form")
        val good = first.form()
        val cases = listOf(
            good.copy(repository = "") to GitSetupFailure.InvalidUrl::class,
            good.copy(repository = "ftp://example.com/x") to GitSetupFailure.InvalidUrl::class,
            good.copy(repository = "http://example.com/me/lib") to GitSetupFailure.InvalidUrl::class,
            good.copy(branch = "a..b") to GitSetupFailure.InvalidBranch::class,
            good.copy(branch = "  ") to GitSetupFailure.InvalidBranch::class,
            good.copy(username = "") to GitSetupFailure.InvalidUsername::class,
            good.copy(username = "a:b") to GitSetupFailure.InvalidUsername::class,
            good.copy(token = "") to GitSetupFailure.MissingToken::class,
            good.copy(token = "a\nb") to GitSetupFailure.MissingToken::class,
            // No SSH on this device.
            good.copy(repository = "git@example.com:me/lib") to GitSetupFailure.SshUnavailable::class,
            // GitHub needs no user name, so the token is what is missing.
            good.copy(repository = "https://github.com/me/lib", username = "", token = "") to GitSetupFailure.MissingToken::class,
        )
        for ((form, failure) in cases) assertEquals(failure, assertFailsWith<GitSetupFailure> { first.setup.inspect(form) }::class)
        assertEquals(emptyList(), fixture.server.requests)
        assertEquals(GitInspection.Empty, first.setup.inspect(good.copy(repository = "\n${good.repository}/ ", branch = " main ", token = " ${good.token}\n")))
        assertFalse(good.toString().contains(fixture.password) || good.toString().contains("repo"))
    }

    @Test fun aWrongTokenAndAForeignBranchSaveNothing() = withDevices { fixture, device ->
        val first = device("errors")
        assertFailsWith<GitSetupFailure.Authentication> { first.setup.inspect(first.form(token = "not-the-token")) }
        fixture.createForeignBranch()
        assertEquals(GitInspection.Foreign, first.setup.inspect(first.form()))
        assertFailsWith<GitSetupFailure.ForeignBranch> { first.setup.createLibrary(first.form()) }
        assertNull(first.coordinates)
        assertEquals(emptySet(), first.storedKeys())
        assertEquals(listOf("main.c"), fixture.files())
        assertFailsWith<GitSetupFailure.RepositoryNotFound> { first.setup.inspect(first.form().copy(repository = "${fixture.server.origin}/other.git")) }

        // The branch offered instead gets the library and leaves main alone.
        first.create(form = first.form(branch = GitHostGuide.SUGGESTED_BRANCH))
        assertEquals(GitHostGuide.SUGGESTED_BRANCH, first.coordinates?.branch)
        assertEquals(listOf("main.c"), fixture.files())
        assertTrue("snippets-sync.json" in fixture.files(GitHostGuide.SUGGESTED_BRANCH))
    }

    /** A token that may only read is refused when connecting, not at the first sync. */
    @Test fun aReadOnlyTokenCannotJoin() = withDevices { fixture, device ->
        val code = device("first").create()
        val second = device("second")
        val found = assertIs<GitInspection.Library>(second.setup.inspect(second.form()))
        fixture.server.intercept = { request ->
            if (request.query == "service=git-receive-pack") com.khm.snippets.core.git.testing.GitTestServer.Response(403) else null
        }
        assertFailsWith<GitSetupFailure.Authentication> { second.setup.connect(second.form(), found.datasetId, recoveryCode = code) }
        assertEquals(emptySet(), second.storedKeys())
    }

    @Test fun guidanceFollowsTheAddress() {
        assertEquals(GitHostGuide.Host.OTHER, GitHostGuide.host(""))
        assertNull(GitHostGuide.tokenPage(""))
        val github = "https://github.com/you/snippets-library"
        assertEquals("https://github.com/settings/personal-access-tokens/new", GitHostGuide.tokenPage(github))
        assertEquals("x-access-token", GitHostGuide.defaultUsername(github))
        assertEquals("https://github.com/you/snippets-library/settings/keys/new", GitHostGuide.deployKeyPage("git@github.com:you/snippets-library.git"))
        assertEquals("oauth2", GitHostGuide.defaultUsername("gitlab.com/you/lib"))
        assertEquals("https://gitlab.com/a/b/lib/-/settings/access_tokens", GitHostGuide.tokenPage("https://gitlab.com/a/b/lib.git"))
        assertEquals("https://gitlab.com/you/lib/-/settings/repository#js-deploy-keys-settings", GitHostGuide.deployKeyPage("git@gitlab.com:you/lib"))
        assertNull(GitHostGuide.tokenPage("https://gitlab.com/you"))
        val other = "https://gitea.example.com/you/snippets-library"
        assertNull(GitHostGuide.defaultUsername(other))
        assertNull(GitHostGuide.deployKeyPage(other))
        // A host that merely looks like one of them gets no token meant for it.
        for (lookalike in listOf("https://github.com.evil.example/a/b", "https://notgithub.com/a/b", "https://evil.example/github.com/a")) {
            assertEquals(GitHostGuide.Host.OTHER, GitHostGuide.host(lookalike), lookalike)
        }
        for (ssh in listOf("git@github.com", "git@h:x", "ssh://h/x", "GIT+SSH://h", "h:x")) assertTrue(GitHostGuide.looksLikeSsh(ssh), ssh)
        for (https in listOf("", "https:", "http://h:80/x", "github.com/a/b", "h/a:b")) assertFalse(GitHostGuide.looksLikeSsh(https), https)
    }

    // MARK: New codes, disconnecting, moving

    @Test fun aNewRecoveryCodeReplacesTheEnvelopeAndRemovingKeepsTheKey() = withDevices { fixture, device ->
        val first = device("recovery")
        val code = first.create()
        val coordinates = first.coordinates!!
        assertEquals(0, first.vaultPrompts, "a new library's vault is minted without a prompt")
        val replaced = first.setup.replaceRecoveryCode().text
        assertEquals(1, first.vaultPrompts, "wrapping the vault key under the new code asks for the owner")
        assertEquals(VaultAuthenticationReason.NewGitRecoveryCode, first.vault.owner.reasons.last())
        assertEquals(0, first.ownerPrompts, "and that is the only prompt")
        assertNotEquals(code, replaced)
        val material = first.connection.keys.material(coordinates.keyScope)!!
        val envelope = fixture.keyFile("recovery.json")
        assertContentEquals(material, GitSyncRecovery.open(envelope, GitSyncRecovery.Kit.fromCode(replaced, coordinates.datasetId)))
        assertFailsWith<GitSyncRecovery.Failure.IncorrectCode> {
            GitSyncRecovery.open(envelope, GitSyncRecovery.Kit.fromCode(code, coordinates.datasetId))
        }
        assertEquals("Replace recovery envelope", fixture.lastMessage())
        assertEquals(
            listOf("keys/recovery.json", "keys/vault.json"),
            fixture.bareGit("show", "--name-only", "--format=", "main").split('\n').sorted(), "one commit replaces both envelopes",
        )

        // Reconnecting the same repository without retyping the token reuses it.
        first.join(form = first.form(token = ""))
        assertEquals(GitSetupForm(fixture.url, "main", fixture.username, ""), first.setup.savedForm())
        first.setup.disconnect()
        assertNull(first.setup.status())
        assertContentEquals(material, first.connection.keys.material(coordinates.keyScope))
        assertEquals(setOf(fixture.keyAccount(coordinates.datasetId)), first.secrets.names, "no token stays")
        assertFailsWith<GitSetupFailure.NotConfigured> { first.setup.replaceRecoveryCode() }
        assertFailsWith<GitSetupFailure.MissingToken> { first.setup.inspect(first.form(token = "")) }
        first.join()
    }

    @Test fun activeGitCannotBeRetargetedToAnotherLibrary() = withDevices { fixture, device ->
        val first = device("active")
        first.create()
        first.switchToGit()
        val active = first.coordinates!!
        val elsewhere = first.form(branch = "other")
        assertEquals(GitInspection.Empty, first.setup.inspect(elsewhere))
        val failure = assertFailsWith<GitSetupFailure.OtherLibraryActive> { first.setup.createLibrary(elsewhere) }
        assertEquals(active.displayLocation, failure.location)
        assertFalse(failure.toString().contains("repo") || failure.message!!.contains("repo"))
        assertEquals(active, first.coordinates)
        assertNull(fixture.headOrNull("other"))
        assertFailsWith<GitSetupFailure.RemoveWhileActive> { first.setup.disconnect() }

        val stops = first.sync.stops
        first.join(form = first.form(token = ""))
        assertEquals(stops + 1, first.sync.stops, "the active connection is rewritten only with sync stopped")
        first.sync.isBusy = true
        assertFailsWith<GitSetupFailure.Busy> { first.join() }
        assertEquals(active, first.coordinates)
    }

    /** The library Git was syncing is gone from the branch. Exactly there a new one may be created. */
    @Test fun aDeletedActiveLibraryCanBeRecreatedOnTheSameBranch() = withDevices { fixture, device ->
        val first = device("recreate")
        first.snippets = listOf(snippet())
        first.create()
        first.switchToGit()
        val original = first.coordinates!!
        fixture.bareGit("update-ref", "-d", "refs/heads/main")
        assertEquals(GitSyncRoundResult.NOT_SYNCED, first.sync.syncNow())
        assertEquals("git_repository_not_initialized", first.sync.attentionDetail)
        assertTrue(first.status().needsReconnect)
        assertTrue(first.setup.replacesActiveLibrary(first.form(token = ""), null))
        assertFalse(first.setup.replacesActiveLibrary(first.form(branch = "other"), null))
        first.create(form = first.form(token = ""))
        assertNotEquals(original.datasetId, first.coordinates!!.datasetId)
        first.syncFully()
        assertFalse(first.status().needsReconnect)
        assertEquals(1, fixture.files().count { it.startsWith("records/") }, "the local library is merged into the new one")
    }

    /** An unfinished provider switch pins the location its receipt names. */
    @Test fun anUnfinishedSwitchPinsTheLibrary() = withDevices { _, device ->
        val first = device("pinned")
        first.create()
        val saved = first.coordinates!!
        first.sync.pinnedLocation = saved.syncStateFolderKey
        first.sync.hasUnfinishedProviderSwitch = true
        first.join()
        val failure = assertFailsWith<GitSetupFailure.CreatedButNotSaved> { first.setup.createLibrary(first.form(branch = "other")) }
        assertNotNull(failure.undeliveredRecoveryCode)
        assertFalse(failure.toString().contains(failure.recoveryCode.text) || failure.message!!.contains(failure.recoveryCode.text))
        assertEquals(saved, first.coordinates)
        assertFailsWith<GitSetupFailure.SwitchInProgress> { first.setup.disconnect() }
        first.activate()
        assertFailsWith<GitSetupFailure.SwitchInProgress> { first.setup.rotateKeys() }
    }

    // MARK: SSH

    /** An SSH address needs no token; the device's key and the host's confirmed key are what it needs. */
    @Test fun anSshAddressConnectsAfterItsHostKeyWasConfirmed() = withGitFixture { fixture ->
        SshServer(fixture.root).use { server ->
            val ssh = GitSshDevice(server.connector(), server.signer, server.hostKeyStore, "snippets-test")
            val address = server.location(fixture.bare).spec
            SetupDevice(fixture, "ssh", ssh = ssh).use { first ->
                first.snippets = listOf(snippet())
                val form = GitSetupForm(address)
                assertTrue(form.usesSsh)
                val unknown = assertFailsWith<GitSetupFailure.SshHostKeyUnknown> { first.setup.inspect(form) }
                assertTrue(unknown.isUntrustedSshHostKey)
                assertEquals("[127.0.0.1]:${server.port}", unknown.host?.label)
                val presented = assertNotNull(first.setup.presentedHostKey(form))
                assertEquals(server.hostKeyFingerprint("ecdsa"), presented.fingerprint)
                assertFalse(first.setup.trustPresentedHostKey(form, "SHA256:something else"))
                assertTrue(first.setup.trustPresentedHostKey(form, presented.fingerprint))
                assertEquals(OpenSshKeys.publicKeyLine(server.signer.publicPoint(), "snippets-test"), first.setup.devicePublicKey())

                // The host does not know this device's key yet: nothing is saved.
                server.authorize(SoftwareSshSigner())
                assertFailsWith<GitSetupFailure.SshPermissionDenied> { first.setup.createLibrary(form) }
                assertNull(first.coordinates)
                assertEquals(emptySet(), first.storedKeys())
                server.authorize(server.signer)

                val code = first.create(form = form)
                assertTrue(first.coordinates!!.usesSsh)
                assertEquals(address, first.coordinates!!.displayLocation)
                assertEquals(1, first.secrets.names.size, "the library key, and no token")
                assertTrue(first.status().isReady)
                first.switchToGit()
                first.setup.replaceRecoveryCode()
                val newCode = first.setup.rotateKeys().text
                assertNotEquals(code, newCode)
                first.syncFully()
                fixture.assertStrictlyValid()
            }
        }
    }

    /** One repository moved between HTTPS and SSH keeps its library key, and an SSH connection leaves no token behind. */
    @Test fun movingBetweenHttpsAndSshKeepsTheKeyAndDropsTheToken() = withGitFixture { fixture ->
        val ssh = GitSshDevice(fixture.sshConnector, SoftwareSshSigner(), GitSshHostKeyStore(GitSshTrustedKeys.InMemory()), "x")
        SetupDevice(fixture, "move", ssh = ssh).use { first ->
            first.create()
            first.switchToGit()
            val https = first.coordinates!!
            assertEquals(2, first.secrets.names.size)
            // The same host and path over SSH: the library and its key are found as they are, also while Git is active.
            val form = GitSetupForm("git@127.0.0.1:repo.git")
            assertTrue(first.join(form = form).keyAvailable)
            val moved = first.coordinates!!
            assertTrue(moved.usesSsh)
            assertEquals(https.keyScope, moved.keyScope)
            assertEquals(https.syncStateFolderKey, moved.syncStateFolderKey)
            assertEquals(setOf(https.keyScope.account), first.secrets.names, "an SSH connection keeps no access token")
            first.syncFully()
            // Back to HTTPS needs the token again.
            assertFailsWith<GitSetupFailure.MissingToken> { first.setup.inspect(first.form(token = "")) }
            first.join()
            assertEquals(https, first.coordinates)
        }
    }

    // MARK: Secure snippets

    @Test fun secureSnippetsOpenOnOtherDevicesWithOnlyTheRecoveryCode() = secureSnippetsTravel(GitLibraryMode.ENCRYPTED)

    @Test fun secureSnippetsOpenOnOtherDevicesInAPlainTextLibrary() = secureSnippetsTravel(GitLibraryMode.PLAIN_TEXT)

    private fun secureSnippetsTravel(mode: GitLibraryMode) = withDevices { fixture, device ->
        val first = device("first")
        first.snippets = listOf(snippet())
        val code = first.create(mode)
        assertEquals(0, first.vaultPrompts + first.ownerPrompts, "a device without secure snippets is not asked for anything")
        assertEquals(GitSecureSnippetsStatus.READY, first.status().secureSnippets)
        first.switchToGit()
        val firstSecret = first.addSecure("Server Password", FIRST_SECRET)
        first.syncFully()

        val second = device("second")
        second.join(code)
        assertEquals(first.vault.store.document?.kid, second.vault.store.document?.kid)
        assertEquals(GitSecureSnippetsStatus.READY, second.status().secureSnippets)
        second.switchToGit()
        assertEquals(FIRST_SECRET, second.secureContent(firstSecret))
        val secondSecret = second.addSecure("Door Code", SECOND_SECRET)
        second.syncFully()

        val third = device("third")
        third.join(code)
        third.switchToGit()
        assertEquals(listOf(FIRST_SECRET, SECOND_SECRET), listOf(third.secureContent(firstSecret), third.secureContent(secondSecret)))

        assertEquals(if (mode == GitLibraryMode.PLAIN_TEXT) 2 else 3, fixture.files().count { it.startsWith("records/") })
        val history = fixture.history()
        for (hidden in listOf(FIRST_SECRET, SECOND_SECRET, "Server Password", "Door Code", code)) assertFalse(history.contains(hidden))
        assertEquals(mode == GitLibraryMode.PLAIN_TEXT, history.contains(snippet().content))
    }

    /** A device that already has secure snippets brings its vault into the library it creates, after one prompt. */
    @Test fun anExistingVaultJoinsItsLibraryAndSurvivesANewRecoveryCode() = withDevices { _, device ->
        val first = device("owner")
        val vaultRecoveryKey = first.vault.createVault()
        val own = first.vault.store.document!!
        val secret = first.addSecure("Server Password", FIRST_SECRET)
        val prompts = first.vaultPrompts
        val code = first.create()
        assertEquals(prompts + 1, first.vaultPrompts, "including existing secure snippets asks once")
        assertEquals(VaultAuthenticationReason.ShareVaultWithGitLibrary, first.vault.owner.reasons.last())
        assertEquals(own.kid, first.vault.store.document?.kid, "the library uses this device's vault")
        assertEquals(own.wrapRecovery, first.vault.store.document?.wrapRecovery)
        first.switchToGit()
        val newCode = first.setup.replaceRecoveryCode().text
        assertEquals(prompts + 2, first.vaultPrompts)
        assertEquals(0, first.ownerPrompts)

        val second = device("joiner")
        assertFailsWith<GitSetupFailure.IncorrectRecoveryCode> { second.join(code) }
        second.join(newCode)
        second.switchToGit()
        assertEquals(FIRST_SECRET, second.secureContent(secret))
        first.vault.store.restoreKey(vaultRecoveryKey)
    }

    /** The owner does not confirm that existing secure snippets go under the new code: nothing is created. */
    @Test fun aRefusedPromptCreatesNothing() = withDevices { fixture, device ->
        val first = device("owner")
        first.vault.createVault()
        first.addSecure("Server Password", FIRST_SECRET)
        val keys = first.storedKeys()
        first.vault.owner.result = com.khm.snippets.core.vault.VaultAuthenticationResult.CANCELLED
        assertFailsWith<GitSetupFailure.VaultAuthentication> { first.setup.createLibrary(first.form()) }
        assertNull(fixture.headOrNull())
        assertEquals(keys, first.storedKeys())
        assertNull(first.coordinates)
    }

    /** Adopting the library's vault would orphan secure snippets sealed under another one. */
    @Test fun aDeviceWithAnotherVaultIsRefusedBeforeAnythingIsSaved() = withDevices { _, device ->
        val first = device("library")
        val code = first.create()
        val second = device("rival")
        second.vault.createVault()
        second.addSecure("Own Secret", SECOND_SECRET)
        val rival = second.vault.store.document
        val keys = second.storedKeys()
        val failure = assertFailsWith<GitSetupFailure.DifferentVault> { second.join(code) }
        assertEquals(1, failure.secureCount)
        assertNull(second.coordinates)
        assertEquals(rival, second.vault.store.document)
        assertEquals(keys, second.storedKeys(), "not even the library key is kept")
    }

    @Test fun anUnusedVaultIsReplacedByTheLibrarysOnJoin() = withDevices { _, device ->
        val first = device("library")
        val code = first.create()
        first.switchToGit()
        val secret = first.addSecure("Server Password", FIRST_SECRET)
        first.syncFully()
        val second = device("mover")
        second.vault.createVault()
        val unused = second.vault.store.document!!.kid
        second.join(code)
        assertNotEquals(unused, second.vault.store.document?.kid)
        assertEquals(first.vault.store.document?.kid, second.vault.store.document?.kid)
        second.switchToGit()
        assertEquals(FIRST_SECRET, second.secureContent(secret))
    }

    /** An older library without `keys/vault.json`: the device that holds the vault publishes it with a new code. */
    @Test fun aLibraryWithoutAVaultFileGetsOneFromTheDeviceThatHoldsTheVault() = withDevices { fixture, device ->
        val first = device("holder")
        first.vault.createVault()
        val secret = first.addSecure("Server Password", FIRST_SECRET)
        val oldCode = first.create()
        fixture.removeFile("keys/vault.json")
        first.switchToGit()

        val second = device("waiting")
        second.join(oldCode)
        assertNull(second.vault.store.document)
        assertEquals(GitSecureSnippetsStatus.NEEDS_SETUP, second.status().secureSnippets)
        second.activate()
        assertEquals(GitSyncRoundResult.NOT_SYNCED, second.sync.syncNow())
        assertTrue(second.sync.isWaitingForVault)
        assertFailsWith<GitSetupFailure.VaultHeldElsewhere> { second.setup.setUpSecureSnippets() }
        assertNull(second.vault.store.document, "this device must not mint a rival vault")
        assertFalse("keys/vault.json" in fixture.files())

        val code = first.setup.replaceRecoveryCode().text
        assertEquals(0, first.ownerPrompts, "the vault unlock is the owner check")
        assertTrue("keys/vault.json" in fixture.files())

        assertFailsWith<GitSetupFailure.RecoveryCodeRequired> { second.setup.setUpSecureSnippets() }
        assertEquals(GitSecureSnippetsStatus.NEEDS_RECOVERY_CODE, second.status().secureSnippets)
        assertFailsWith<GitSetupFailure.InvalidRecoveryCode> { second.setup.setUpSecureSnippets("nonsense") }
        assertFailsWith<GitSetupFailure.IncorrectVaultRecoveryCode> { second.setup.setUpSecureSnippets(oldCode) }
        assertEquals(GitSetupOutcome.Connected, second.setup.setUpSecureSnippets(code))
        assertEquals(GitSecureSnippetsStatus.READY, second.status().secureSnippets)
        second.syncFully()
        assertEquals(FIRST_SECRET, second.secureContent(secret))
    }

    /** The same older library with no secure snippets anywhere: the first device that wants them mints the vault. */
    @Test fun aLibraryWithoutAnyVaultGetsOneWithANewRecoveryCode() = withDevices { fixture, device ->
        val first = device("creator")
        first.snippets = listOf(snippet())
        val oldCode = first.create()
        fixture.removeFile("keys/vault.json")
        first.switchToGit()

        val second = device("starter")
        second.join(oldCode)
        // Before this device has synced with the library it cannot know that no other device
        // holds secure snippets, so nothing is minted yet.
        assertFailsWith<GitSetupFailure.SyncBeforeSecureSetup> { second.setup.setUpSecureSnippets() }
        assertEquals(0, second.ownerPrompts)
        second.switchToGit()
        assertFailsWith<SecureSnippetStore.Failure.LibraryVaultSetupRequired> { second.vault.store.prepareVaultCreationIfNeeded() }
        // A record that is too large to be taken may be a secure one, so this is no proof either.
        second.sync.heldRecords = mapOf(UUID.randomUUID() to SyncHoldReason.RECORD_TOO_LARGE)
        assertFailsWith<GitSetupFailure.HeldRecords> { second.setup.setUpSecureSnippets() }
        second.sync.heldRecords = emptyMap()
        // Declining leaves neither a key nor a commit.
        val head = fixture.head()
        val keys = second.storedKeys()
        second.owner.result = com.khm.snippets.core.vault.VaultAuthenticationResult.CANCELLED
        val declined = assertFailsWith<GitSetupFailure.VaultAuthentication> { second.setup.setUpSecureSnippets() }
        assertEquals(com.khm.snippets.core.vault.VaultAuthenticationResult.CANCELLED, declined.result)
        assertEquals(head to keys, fixture.head() to second.storedKeys())
        second.owner.result = com.khm.snippets.core.vault.VaultAuthenticationResult.SUCCESS

        val code = second.setup.setUpSecureSnippets().code
        assertEquals(2, second.ownerPrompts)
        assertEquals(0, second.vaultPrompts)
        assertNotEquals(oldCode, code)
        assertEquals(GitSecureSnippetsStatus.READY, second.status().secureSnippets)
        val secret = second.addSecure("Door Code", SECOND_SECRET)
        second.syncFully()

        val third = device("later")
        third.join(code)
        third.switchToGit()
        assertEquals(SECOND_SECRET, third.secureContent(secret))
    }

    /** A code made by a build that rewrote only `keys/recovery.json` opens the library but not its vault. */
    @Test fun aCodeThatOpensOnlyTheLibraryStillJoinsAndAsksForTheVaultCode() = withDevices { fixture, device ->
        val first = device("first")
        val code = first.create()
        first.switchToGit()
        val secret = first.addSecure("Server Password", FIRST_SECRET)
        first.syncFully()
        val coordinates = first.coordinates!!
        val libraryOnly = GitSyncRecovery.Kit.generate(coordinates.datasetId)
        val material = first.connection.keys.material(coordinates.keyScope)!!
        fixture.commitAsAnotherWriter { File(it, "keys/recovery.json").writeBytes(GitSyncRecovery.seal(material, libraryOnly)) }

        val second = device("second")
        second.join(libraryOnly.code)
        assertEquals(GitSecureSnippetsStatus.NEEDS_RECOVERY_CODE, second.status().secureSnippets)
        second.switchToGit()
        assertEquals(listOf("Server Password"), second.vault.store.shells.map { it.name }, "the snippet is filed, locked")
        second.setup.setUpSecureSnippets(code)
        assertEquals(FIRST_SECRET, second.secureContent(secret))
    }

    /**
     * A device that still holds an unused vault of its own must not publish it over the library's
     * with New Recovery Code.
     */
    @Test fun aNewRecoveryCodeNeverReplacesTheLibrarysVaultWithAnother() = withDevices { fixture, device ->
        val first = device("holder")
        first.vault.createVault()
        val oldCode = first.create()
        fixture.removeFile("keys/vault.json")
        val second = device("rival")
        second.vault.createVault()
        val own = second.vault.store.document!!.kid
        second.join(oldCode)
        assertEquals(own, second.vault.store.document?.kid, "the library published no vault to take")

        val code = first.setup.replaceRecoveryCode().text
        val head = fixture.head()
        assertFailsWith<GitSetupFailure.VaultKeyUnavailable> { second.setup.replaceRecoveryCode() }
        assertEquals(head, fixture.head(), "nothing was pushed")
        assertEquals(first.vault.store.document?.kid, second.vault.store.document?.kid, "it took the library's vault")
        assertEquals(LibraryVaultAvailability.KEY_MISSING, second.vault.store.libraryVaultAvailability)
        second.setup.setUpSecureSnippets(code)
        assertEquals(LibraryVaultAvailability.READY, second.vault.store.libraryVaultAvailability)
    }

    /** It syncs first, and finds that another device has uploaded secure snippets since. */
    @Test fun settingUpSecureSnippetsSyncsBeforeItMintsAVault() = withDevices { fixture, device ->
        val first = device("holder")
        first.snippets = listOf(snippet())
        first.vault.createVault()
        val code = first.create()
        fixture.removeFile("keys/vault.json")
        first.switchToGit()
        val second = device("late")
        second.join(code)
        second.switchToGit()
        assertNull(second.vault.store.document)
        first.addSecure("Server Password", FIRST_SECRET)
        first.syncFully()

        assertFailsWith<GitSetupFailure.VaultHeldElsewhere> { second.setup.setUpSecureSnippets() }
        assertEquals(0, second.ownerPrompts, "there is nothing to authorize")
        assertNull(second.vault.store.document)
        assertFalse("keys/vault.json" in fixture.files())
    }

    /** A vault file from a newer build is never overwritten, and does not keep anyone from joining. */
    @Test fun aVaultFileFromANewerBuildIsLeftAlone() = withDevices { fixture, device ->
        val first = device("first")
        val code = first.create()
        fixture.commitAsAnotherWriter { work ->
            File(work, "keys/vault.json").let { it.writeText(it.readText().replace("\"schemaVersion\" : 1", "\"schemaVersion\" : 9")) }
        }
        val newer = fixture.show("keys/vault.json")
        assertFailsWith<GitSetupFailure.VaultUnavailable> { first.setup.replaceRecoveryCode() }
        first.activate()
        first.syncFully()
        assertFailsWith<GitSetupFailure.VaultUnavailable> { first.setup.rotateKeys() }
        val second = device("second")
        second.join(code)
        assertNull(second.vault.store.document)
        assertFailsWith<GitSetupFailure.VaultUnavailable> { second.setup.setUpSecureSnippets(code) }
        assertEquals(newer, fixture.show("keys/vault.json"))
    }

    // MARK: Details

    @Test fun theConnectionStatusSaysWhatIsMissing() = withDevices { fixture, device ->
        val first = device("status")
        assertNull(first.setup.status())
        assertTrue(first.setup.showsTokenHelp(fixture.url))
        first.create()
        assertFalse(first.setup.showsTokenHelp("http://127.0.0.1/another"))
        assertTrue(first.setup.showsTokenHelp("https://github.com/a/b"))
        val coordinates = first.coordinates!!
        first.connection.keys.forget(coordinates.keyScope)
        val status = first.status()
        assertFalse(status.hasLibraryKey)
        assertTrue(status.needsReconnect)
        assertEquals(GitSecureSnippetsStatus.UNAVAILABLE, status.secureSnippets)
        assertFailsWith<GitSetupFailure.KeyUnavailable> { first.setup.replaceRecoveryCode() }
        first.secrets.delete("git-access-token-v1")
        assertTrue(first.status().needsToken)
        assertFalse(status.toString().contains("repo"))
    }

    @Test fun progressIsReportedAndEnds() = withDevices { _, device ->
        val first = device("steps")
        val seen = java.util.concurrent.CopyOnWriteArrayList<GitSetupStep>()
        first.secrets.before = { first.setup.step.value?.let(seen::add) }
        first.engineSteps = seen
        first.create()
        assertNull(first.setup.step.value)
        assertEquals(
            listOf(GitSetupStep.CHECKING_REPOSITORY, GitSetupStep.PREPARING_KEYS, GitSetupStep.WRITING_REPOSITORY, GitSetupStep.SAVING),
            seen.fold(emptyList<GitSetupStep>()) { all, next -> if (all.lastOrNull() == next) all else all + next },
        )
    }

    @Test fun theMainThreadNeverWaits() = GitFixture().use { fixture ->
        SetupDevice(fixture, "main").use { device ->
            com.khm.snippets.core.git.testing.MainThreadWatch().use { watch ->
                watch.onMain {
                    val code = device.create()
                    device.setup.status()
                    device.setup.replaceRecoveryCode()
                    device.join(code = null)
                    device.setup.repositoryVisibility(device.form())
                    device.setup.disconnect()
                    device.setup.finish()
                    code
                }
                assertEquals(emptySet(), watch.heavyWork)
            }
        }
    }

    @Test fun finishingRemovesTheScratchCacheAndSetupStillWorks() = withDevices { fixture, device ->
        val first = device("finish")
        first.create()
        val scratch = File(fixture.root, "setup-finish")
        assertTrue(scratch.exists())
        first.setup.finish()
        assertFalse(scratch.exists())
        first.join()
        first.setup.finish()
        first.setup.finish()
    }

    /** Every transport failure has its meaning in setup (`GitSyncSetup.failure(for:)`), and none of them quotes anything. */
    @Test fun transportFailuresAreMappedLikeSwift() {
        val host = GitSshHost("git", "h", 2222)
        fun rejected(rejection: SyncRejection) = SyncTransportFailure.Rejected(rejection)
        fun authentication(detail: String) = rejected(SyncRejection.AuthenticationRequired(detail))
        fun permanent(detail: String) = rejected(SyncRejection.Permanent(detail))
        val table = listOf(
            authentication("git_http_401") to "authentication", authentication("git_http_403") to "authentication",
            authentication("git_repository_not_found") to "repository_not_found",
            authentication("git_ssh_host_key_unknown") to "ssh_host_key_unknown",
            authentication("git_ssh_host_key_changed") to "ssh_host_key_changed",
            authentication("git_ssh_permission_denied") to "ssh_permission_denied",
            rejected(SyncRejection.RateLimited(5.0)) to "rate_limited",
            permanent("git_branch_not_snippets_library") to "foreign_branch",
            permanent("git_repository_not_initialized") to "not_a_library",
            permanent("git_push_rejected") to "push_rejected", permanent("git_push_too_large") to "push_too_large",
            permanent("git_library_replaced") to "library_changed", permanent("git_library_mode_changed") to "library_changed",
            permanent("git_unsupported_ssh") to "ssh_unavailable", permanent("git_unsupported_ssh_unavailable") to "ssh_unavailable",
            permanent("git_unsupported_ssh_algorithms") to "ssh_incompatible",
            permanent("git_unsupported_ssh_handshake") to "ssh_incompatible",
            permanent("git_unsupported_ssh_no_git") to "ssh_no_git", permanent("git_unsupported_ssh_exec") to "ssh_no_git",
            permanent("git_unsupported_not_smart_http") to "unsupported_server",
            permanent("git_sync_schema_unsupported") to "refused", permanent("git_response_too_large") to "refused",
            SyncTransportFailure.Unreachable("git_network") to "unreachable",
            SyncTransportFailure.RemoteDataReset("dataset_reset") to "library_changed",
            SyncTransportFailure.AccountChanged() to "refused", SyncTransportFailure.PushUnsupported() to "refused",
        )
        for ((failure, code) in table) {
            val mapped = GitSetupFailure.of(failure, host)
            assertEquals(code, mapped.code)
            assertEquals("GitSetupFailure($code)", mapped.toString())
        }
        assertEquals("[h]:2222", (GitSetupFailure.of(authentication("git_ssh_permission_denied"), host) as GitSetupFailure.SshPermissionDenied).host?.label)
        assertEquals("h", GitSshHost(null, "h", 22).label)
    }

    private companion object {
        const val FIRST_SECRET = "correct horse battery staple"
        const val SECOND_SECRET = "4711 is not the code"
    }
}
