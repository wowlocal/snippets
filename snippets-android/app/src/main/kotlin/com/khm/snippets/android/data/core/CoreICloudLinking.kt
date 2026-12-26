package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.ICloudError
import com.khm.snippets.android.data.ICloudLinkStep
import com.khm.snippets.android.data.ICloudLinking
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.platform.AuthResult
import com.khm.snippets.android.platform.DeviceVaultAuthenticator
import com.khm.snippets.android.platform.DurableMapFile
import com.khm.snippets.android.platform.sync.asIo
import com.khm.snippets.android.platform.security.SecretRead
import com.khm.snippets.android.platform.security.SecretStore
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.icloud.CloudKitFailure
import com.khm.snippets.core.icloud.CloudKitSchema
import com.khm.snippets.core.icloud.CloudKitWebClient
import com.khm.snippets.core.icloud.ICloudFailureCode
import com.khm.snippets.core.icloud.ICloudKeyCheck
import com.khm.snippets.core.icloud.ICloudLinkFile
import com.khm.snippets.core.icloud.ICloudLinkMailbox
import com.khm.snippets.core.icloud.ICloudTransport
import com.khm.snippets.core.sync.app.ICloudBackend
import com.khm.snippets.core.sync.app.SyncBackend
import com.khm.snippets.core.sync.app.SyncConnection
import com.khm.snippets.core.sync.app.SyncStartFailure
import com.khm.snippets.core.sync.app.SyncStartIssue
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.vault.LinkedVault
import com.khm.snippets.core.crypto.RecoveryKey
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.SecureSnippetStore.LibraryVaultFailure
import com.khm.snippets.core.vault.SecureSnippetStore.LinkedVaultPlan
import com.khm.snippets.core.vault.VaultAuthenticationReason
import com.khm.snippets.core.vault.VaultKeyStoreException
import com.khm.snippets.core.wire.SyncKeyMaterial
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * [ICloudLinking] on Apple's web service (`docs/spec/05-icloud.md` §3, §7.6). The order in which
 * keys are stored is the spec's: library key, vault key, `vault.json`, and last the record that
 * makes this device a linked one.
 *
 * @param stateFolder The provider's own folder, the one its transport will use.
 * @param movePromptTitle The title of the prompt that moves this device's secure snippets.
 */
class CoreICloudLinking(
    private val client: CloudKitWebClient,
    private val secrets: SecretStore,
    private val stateFolder: File,
    private val prompt: DeviceVaultAuthenticator,
    private val movePromptTitle: () -> String,
    private val io: CoroutineDispatcher,
) : ICloudLinking {
    private val record = DurableMapFile(File(stateFolder, RECORD))
    private val opened = CompletableDeferred<SecureSnippetStore>()
    private val turn = Mutex()
    private val current = MutableStateFlow<ICloudState>(ICloudState.NotLinked())

    /** The name of the library key in the [SecretStore]; what a transport of this provider reads. */
    val keyName: String = "icloud-v1-${client.environment.rawValue}"

    override val state: StateFlow<ICloudState> = current.asStateFlow()

    /** What rounds with this library are made of: this device's session, key and state folder. */
    val backend: SyncBackend = ICloudBackend(
        CloudKitSchema.CONTAINER, client.environment.rawValue,
        // Throws when it cannot be read: a link that is only unreadable is no reason to give it up.
        isLinked = { withContext(io) { IDENTITY in record.load() } },
        connect = { withContext(io) { connect() } },
    )

    private fun connect(): SyncConnection {
        val material = when (val read = secrets.read(keyName)) {
            is SecretRead.Found -> read.value
            SecretRead.Absent, SecretRead.Damaged -> throw SyncStartFailure(SyncStartIssue.KEY_REQUIRED)
            SecretRead.Unavailable -> throw SyncStartFailure(SyncStartIssue.KEY_UNREADABLE)
        }
        try {
            val sealer = SyncKeyMaterial.sealer(material)
            stateFolder.mkdirs()
            return SyncConnection(
                ICloudTransport(client, ICloudKeyCheck.of(sealer), stateFolder, stateFolder, io), sealer, SyncConnection.fingerprintOf(material),
            )
        } finally {
            material.fill(0)
        }
    }

    fun open(vault: SecureSnippetStore) {
        opened.complete(vault)
    }

    override suspend fun refresh() = withContext(io) { publish() }

    override suspend fun signInPage(): Outcome<String, ICloudError> = attempt { client.signInPage() }

    override suspend fun finishSignIn(callbackAddress: String): Outcome<Unit, ICloudError> = attempt {
        val token = client.webTokenIn(callbackAddress) ?: throw Stop(ICloudError.SignInIncomplete)
        try {
            client.signIn(token, expected = linkedIdentity())
        } catch (_: CloudKitFailure.SignInRequired) {
            throw Stop(ICloudError.SignInIncomplete)
        }
        publish()
    }

    override suspend fun findLibrary(): Outcome<Unit, ICloudError> = attempt {
        if (CloudKitSchema.LIBRARY_ZONE !in client.zoneNames()) throw Stop(ICloudError.LibraryMissing)
    }

    override suspend fun link(code: String, movesVault: Boolean, onStep: (ICloudLinkStep) -> Unit): Outcome<Unit, ICloudError> = attempt {
        onStep(ICloudLinkStep.CheckingCode)
        // A typo is told apart without asking anybody.
        try {
            RecoveryKey.decode(code).fill(0)
        } catch (_: RecoveryKey.Failure) {
            throw Stop(ICloudError.CodeInvalid)
        }
        val vault = opened.await()
        val identity = client.signedInIdentity() ?: throw Stop(ICloudError.SignInRequired)
        val mailbox = ICloudLinkMailbox(client)
        val letter = mailbox.read() ?: throw Stop(ICloudError.CodeMissing)
        ICloudLinkFile.open(letter.file, code, identity).use { contents ->
            onStep(ICloudLinkStep.ReadingLibrary)
            prove(contents.material)
            val plan = vault.planLinkedVault(contents.vault?.scope)
            if (plan == LinkedVaultPlan.MOVE && !movesVault) throw Stop(ICloudError.VaultMoveRequired(vault.count))
            onStep(ICloudLinkStep.SavingKeys)
            asIo { secrets.write(keyName, contents.material) }
            takeOver(vault, contents.vault, plan)
            record.save(
                mapOf(IDENTITY to Base64Std.encode(identity.data), VAULT to if (contents.vault == null) WITHOUT_VAULT else WITH_VAULT),
            )
        }
        mailbox.consume(letter)
        publish()
    }

    /** The key must open something in the library, if there is anything. Nothing is stored before that. */
    private suspend fun prove(material: ByteArray) {
        stateFolder.mkdirs()
        val transport = ICloudTransport(client, ICloudKeyCheck.of(SyncKeyMaterial.sealer(material)), stateFolder, stateFolder, io)
        try {
            transport.proveKeyAfterLinking()
        } finally {
            transport.shutdown()
        }
    }

    private suspend fun takeOver(vault: SecureSnippetStore, linked: LinkedVault?, plan: LinkedVaultPlan) {
        if (linked != null && plan == LinkedVaultPlan.MOVE) {
            vault.moveIntoLinkedVault(linked, VaultAuthenticationReason.Other(movePromptTitle()))
        } else {
            vault.adoptLinkedVault(linked)
        }
    }

    override suspend fun unlink(): Outcome<Unit, ICloudError> = attempt {
        // The record first: without it nothing uses the rest, whatever happens in between.
        record.save(emptyMap())
        asIo { secrets.remove(keyName) }
        client.signOut()
        publish()
    }

    private fun linkedIdentity(): SyncAccountIdentity? =
        record.load()[IDENTITY]?.let(Base64Std::decodeCanonical)?.takeIf { it.isNotEmpty() }?.let(::SyncAccountIdentity)

    private suspend fun publish() {
        val values = try {
            record.load()
        } catch (_: IOException) {
            return
        }
        val signedIn = try {
            client.signedInIdentity() != null
        } catch (_: CloudKitFailure) {
            return
        }
        current.value = if (IDENTITY in values) {
            ICloudState.Linked(needsSignIn = !signedIn, hasVault = values[VAULT] == WITH_VAULT)
        } else {
            ICloudState.NotLinked(isSignedIn = signedIn)
        }
    }

    private class Stop(val error: ICloudError) : Exception(error.code)

    private suspend fun <T> attempt(operation: suspend () -> T): Outcome<T, ICloudError> = turn.withLock {
        withContext(io) {
            try {
                Outcome.Success(operation())
            } catch (stop: Stop) {
                Outcome.Failure(stop.error)
            } catch (failure: CloudKitFailure) {
                Outcome.Failure(errorOf(failure))
            } catch (failure: SyncTransportFailure) {
                Outcome.Failure(errorOf(failure))
            } catch (_: ICloudLinkMailbox.Expired) {
                Outcome.Failure(ICloudError.CodeExpired)
            } catch (failure: ICloudLinkFile.Failure) {
                Outcome.Failure(errorOf(failure))
            } catch (failure: LibraryVaultFailure) {
                Outcome.Failure(errorOf(failure))
            } catch (_: VaultKeyStoreException) {
                Outcome.Failure(ICloudError.SaveFailed)
            } catch (_: SnippetCrypto.Failure) {
                Outcome.Failure(ICloudError.SaveFailed)
            } catch (_: IOException) {
                Outcome.Failure(ICloudError.SaveFailed)
            }
        }
    }

    private fun errorOf(failure: CloudKitFailure): ICloudError = when (failure) {
        is CloudKitFailure.SignInRequired -> ICloudError.SignInRequired
        is CloudKitFailure.AppTokenRefused -> ICloudError.AppToken
        is CloudKitFailure.OtherAccount -> ICloudError.OtherAccount
        is CloudKitFailure.Refused -> if (failure.isAccessDenied) ICloudError.Blocked else ICloudError.Offline
        is CloudKitFailure.Unreachable, is CloudKitFailure.AnswerTooLarge, is CloudKitFailure.InvalidAnswer -> ICloudError.Offline
        is CloudKitFailure.SessionStorage -> ICloudError.SaveFailed
    }

    private fun errorOf(failure: SyncTransportFailure): ICloudError {
        val rejection = (failure as? SyncTransportFailure.Rejected)?.rejection
        return when {
            rejection is SyncRejection.AuthenticationRequired -> ICloudError.SignInRequired
            rejection is SyncRejection.Permanent -> when (rejection.detail) {
                ICloudFailureCode.KEY_MISMATCH -> ICloudError.KeyMismatch
                ICloudFailureCode.LIBRARY_MISSING, ICloudFailureCode.ZONE_MISSING -> ICloudError.LibraryMissing
                ICloudFailureCode.BLOCKED -> ICloudError.Blocked
                ICloudFailureCode.APP_TOKEN -> ICloudError.AppToken
                else -> ICloudError.Offline
            }
            failure is SyncTransportFailure.AccountChanged -> ICloudError.CodeOtherAccount
            else -> ICloudError.Offline
        }
    }

    private fun errorOf(failure: ICloudLinkFile.Failure): ICloudError = when (failure) {
        is ICloudLinkFile.Failure.InvalidCode -> ICloudError.CodeInvalid
        // A file that is not one and a code that does not open it look the same to the user: make a new code.
        is ICloudLinkFile.Failure.IncorrectCode, is ICloudLinkFile.Failure.InvalidFile -> ICloudError.CodeIncorrect
        is ICloudLinkFile.Failure.UnsupportedVersion -> ICloudError.CodeTooNew
        is ICloudLinkFile.Failure.OtherAccount -> ICloudError.CodeOtherAccount
    }

    private fun errorOf(failure: LibraryVaultFailure): ICloudError = when (failure) {
        is LibraryVaultFailure.DifferentVault -> ICloudError.DifferentVault(failure.secureCount)
        is LibraryVaultFailure.LibraryHasNoVault -> ICloudError.VaultSetupRequired(failure.secureCount)
        is LibraryVaultFailure.Authentication ->
            if (prompt.lastResult == AuthResult.Cancelled) ICloudError.Cancelled else ICloudError.SaveFailed
        else -> ICloudError.SaveFailed
    }

    private companion object {
        const val RECORD = "link.json"
        const val IDENTITY = "accountIdentity"
        const val VAULT = "vault"
        const val WITH_VAULT = "linked"
        const val WITHOUT_VAULT = "none"
    }
}
