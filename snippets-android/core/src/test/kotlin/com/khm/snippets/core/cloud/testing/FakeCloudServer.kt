package com.khm.snippets.core.cloud.testing

import com.khm.snippets.core.cloud.CloudAccountKey
import com.khm.snippets.core.cloud.CloudFeature
import com.khm.snippets.core.cloud.CloudHttp
import com.khm.snippets.core.cloud.CloudOrigin
import com.khm.snippets.core.cloud.JdkEd25519
import com.khm.snippets.core.crypto.P256
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Snippets Cloud on a loopback port: `api/snippets-sync-v2.yaml`, with the order of checks and the
 * error codes of the server's own in-memory store (`server/internal/domain/memory_store.go`) and
 * of its sign-in (`server/internal/auth/native.go`, migration 0003).
 *
 * As there, a delta is the **history** of the library: a record that changed three times is in it
 * three times. A request with a member too many, one too few or Base64 that is not canonical is
 * refused, so a test that passes here has sent what the contract says.
 */
internal class FakeCloudServer(
    originText: String = "https://sync.example",
    val instance: UUID = UUID.fromString("10000000-0000-4000-8000-0000000000aa"),
) : Closeable {
    val origin: CloudOrigin = CloudOrigin.of(originText)!!
    val feature: CloudFeature = CloudFeature.of(true, originText)!!

    /** Seconds the server's clock, and the one a test gives its devices, are ahead of the real one. */
    @Volatile var skewSeconds = 0L
    fun now(): Long = System.currentTimeMillis() / 1_000 + skewSeconds

    // What tests change

    /** The installation behind the address was replaced: another id, the same data. */
    @Volatile var instanceNow: UUID = instance
    @Volatile var capabilities: List<String> = ALL_CAPABILITIES

    /** Changes the discovery document. */
    @Volatile var discovery: (Map<String, JsonElement>) -> Map<String, JsonElement> = { it }

    /** Changes any successful answer of an operation, named by the last word of its path or `space`. */
    @Volatile var rewrite: (operation: String, JsonObject) -> JsonObject = { _, answer -> answer }

    /** The limit of a page, whatever is asked for. */
    @Volatile var pageLimit = 50

    /** Whether an answer says when to come back in its body or in its header. */
    @Volatile var retryAfterInBody = true

    // Accounts

    class Account(val id: UUID, val key: String) {
        /** Not active: signing in, renewing and revoking go on, and everything else is refused, as at the real server. */
        @Volatile var isRefused = false
    }

    private class Family(val account: Account, val expiresAt: Long) {
        var isRevoked = false
    }

    private class Token(val family: Family, val isAccess: Boolean, var expiresAt: Long) {
        var isSpent = false
    }

    private class DeviceRequest(val poll: String, val publicKey: ByteArray, val nonce: ByteArray, val expiresAt: Long) {
        var account: Account? = null
        var space: UUID? = null
        var pairing: UUID? = null
        var family: Family? = null
        var claims = 0
    }

    // Libraries

    private class Record(val id: UUID, val rev: String, val deleted: Boolean, val blob: String, val generation: Int)
    private class Change(val sequence: Long, val record: Record)
    private class Envelope(val version: Int, val epoch: Int, val algorithm: String, val ciphertext: String, val createdAt: Long)
    private class Challenge(val action: String, val epoch: Int, val hash: ByteArray, val nonce: ByteArray, val expiresAt: Long, val account: Account, val scope: JsonObject) {
        var receipt: JsonObject? = null
    }

    private class Pairing(val id: UUID, val publicKey: ByteArray, val nonce: ByteArray, val expiresAt: Long) {
        var ciphertext: String? = null
        var claimedBy: Account? = null
    }

    private class Library(val id: UUID) {
        val roles = LinkedHashMap<Account, String>()
        val bindings = HashMap<Account, String>()
        var dataset: UUID = UUID.randomUUID()
        var feed: UUID = UUID.randomUUID()
        var keyEpoch = 1
        val records = LinkedHashMap<UUID, Record>()
        var changes = ArrayList<Change>()
        var sequence = 0L
        var authority: ByteArray? = null
        var recovery: Envelope? = null
        val challenges = HashMap<UUID, Challenge>()
        val pairings = HashMap<UUID, Pairing>()
    }

    private val lock = Any()
    private val accounts = ArrayList<Account>()
    private val tokens = HashMap<String, Token>()
    private val requests = HashMap<UUID, DeviceRequest>()
    private val libraries = LinkedHashMap<UUID, Library>()
    private val createdBy = HashMap<Pair<Account, String>, UUID>()
    private val random = SecureRandom()

    // Faults

    sealed class Fault {
        /** The connection breaks before the request is looked at. */
        object LostRequest : Fault()

        /** The request is carried out and its answer never arrives. */
        object LostAnswer : Fault()

        /** The headers arrive and the body breaks off. */
        object BrokenBody : Fault()

        /** The request is refused without being carried out. */
        class Refuse(val status: Int, val code: String?, val retryAfter: Int? = null) : Fault()

        /** The answer is this text; the request is not carried out. */
        class Answer(val status: Int, val text: String, val headers: Map<String, String> = emptyMap()) : Fault()

        /** One record of the batch is refused, the others are carried out. */
        class RefuseRecord(val id: UUID, val code: String, val retryAfter: Int? = null) : Fault()

        /** Something happens on the server just before the request is carried out. */
        class Before(val action: () -> Unit) : Fault()

        /** The request waits until [release] is called. */
        class Hold : Fault() {
            val reached = CountDownLatch(1)
            val gate = CountDownLatch(1)
            fun release() = gate.countDown()
        }
    }

    /** Asked before and after every request is carried out; `true` breaks the connection there. */
    @Volatile var breaksAt: (operation: String, isCarriedOut: Boolean) -> Boolean = { _, _ -> false }

    private class Planned(val operation: String?, val fault: Fault)

    private val faults = CopyOnWriteArrayList<Planned>()

    /** The next requests of [operation] (`POST sign-in`, `GET changes`, …; any, when `null`) meet [fault]. */
    fun plan(fault: Fault, operation: String? = null, times: Int = 1) = repeat(times) { faults.add(Planned(operation, fault)) }
    fun forgetFaults() = faults.clear()

    // What a test looks at

    class Call(val operation: String, val path: String, val query: Map<String, String>, val token: String?, val body: JsonObject?, val status: Int, val code: String?) {
        override fun toString(): String = "$operation $status${code?.let { " $it" }.orEmpty()}"
    }

    /** Every request in order, the ones that met a fault included. */
    val calls = CopyOnWriteArrayList<Call>()
    fun operations(): List<String> = calls.map { it.operation }
    fun count(operation: String): Int = calls.count { it.operation == operation }

    /** Everything that was ever secret: what must be in no log, no failure and no `toString`. */
    val secrets = CopyOnWriteArrayList<String>()

    private val refreshes = AtomicInteger()
    val mostRefreshesAtOnce = AtomicInteger()

    // The server

    private val executor: ExecutorService = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        executor = this@FakeCloudServer.executor
        createContext("/") { exchange ->
            try {
                answer(exchange)
            } catch (broken: Throwable) {
                // Without this a mistake of the fake would look like a lost connection.
                if (broken !is java.io.IOException) mistakes.add(broken)
            } finally {
                exchange.close()
            }
        }
        start()
    }
    private val clients = CopyOnWriteArrayList<CloudHttp>()

    /** A connection as one device has it. */
    fun http(limitMillis: Long = 10_000): CloudHttp = CloudHttp.loopback(origin, server.address.port, limitMillis) { skewSeconds }.also(clients::add)

    private val mistakes = CopyOnWriteArrayList<Throwable>()

    override fun close() {
        faults.forEach { (it.fault as? Fault.Hold)?.release() }
        clients.forEach { it.close() }
        server.stop(0)
        executor.shutdownNow()
        mistakes.firstOrNull()?.let { throw AssertionError("the fake server made a mistake", it) }
    }

    // Test controls

    fun account(): Account = synchronized(lock) { newAccount() }
    fun accountOf(key: String): Account = synchronized(lock) { accounts.first { it.key == key } }

    /** An access token of a new session of [account]. */
    fun accessToken(account: Account): String = synchronized(lock) { issue(Family(account, now() + FAMILY_SECONDS)).first }

    /** Whether the server still takes [token]. */
    fun isAlive(token: String): Boolean = synchronized(lock) {
        val known = tokens[token] ?: return@synchronized false
        !known.isSpent && !known.family.isRevoked && known.expiresAt > now() && known.family.expiresAt > now()
    }

    /** How many sessions of [account] could go on being renewed. */
    fun liveSessions(account: Account? = null): Int = synchronized(lock) {
        tokens.values.filter { !it.isAccess && !it.isSpent && !it.family.isRevoked && it.family.expiresAt > now() }
            .filter { account == null || it.family.account === account }.distinctBy { it.family }.size
    }

    fun endSessions(account: Account) = synchronized(lock) { tokens.values.filter { it.family.account === account }.forEach { it.family.isRevoked = true } }

    /** The access tokens are over; the sessions are not. */
    fun expireAccessTokens() = synchronized(lock) { tokens.values.filter { it.isAccess }.forEach { it.expiresAt = 0 } }

    fun newLibrary(owner: Account): UUID = synchronized(lock) { library(owner).id }
    fun setRole(library: UUID, account: Account, role: String?) = synchronized(lock) {
        val found = libraries.getValue(library)
        if (role == null) {
            found.roles.remove(account)
        } else {
            found.roles[account] = role
            found.bindings.getOrPut(account) { opaque(32) }
        }
    }

    fun libraries(account: Account): List<UUID> = synchronized(lock) { libraries.values.filter { account in it.roles }.map { it.id } }
    fun binding(library: UUID, account: Account): String = synchronized(lock) { libraries.getValue(library).bindings.getValue(account) }
    fun rebind(library: UUID, account: Account) = synchronized(lock) { libraries.getValue(library).bindings[account] = opaque(32) }

    /** As the server's housekeeping: one change per record, and every cursor is worthless. */
    fun rotateFeed(library: UUID) = synchronized(lock) { rebuild(libraries.getValue(library)) }

    /** As a restored backup: another data set. */
    fun rotateDataset(library: UUID) = synchronized(lock) {
        val found = libraries.getValue(library)
        found.dataset = UUID.randomUUID()
        rebuild(found)
    }

    fun feed(library: UUID): UUID = synchronized(lock) { libraries.getValue(library).feed }
    /** How often a record was stored since the feed was made. */
    fun changeCount(library: UUID): Int = synchronized(lock) { libraries.getValue(library).changes.size }
    fun recordCount(library: UUID): Int = synchronized(lock) { libraries.getValue(library).records.size }
    fun recoveryVersion(library: UUID): Int? = synchronized(lock) { libraries.getValue(library).recovery?.version }
    fun recoveryCiphertext(library: UUID): String? = synchronized(lock) { libraries.getValue(library).recovery?.ciphertext }
    fun authority(library: UUID): ByteArray? = synchronized(lock) { libraries.getValue(library).authority }
    fun setAuthority(library: UUID, publicKey: ByteArray?) = synchronized(lock) { libraries.getValue(library).authority = publicKey }
    fun pairings(library: UUID): Int = synchronized(lock) { libraries.getValue(library).pairings.size }

    private fun rebuild(library: Library) {
        library.feed = UUID.randomUUID()
        library.sequence = 0
        library.changes = library.records.values.sortedBy { it.id.toString() }.mapTo(ArrayList()) { Change(++library.sequence, it) }
    }

    private fun newAccount(): Account {
        val body = (1..26).map { "0123456789ABCDEFGHJKMNPQRSTVWXYZ"[random.nextInt(32)] }.joinToString("")
        val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        val hash = sha256("snippets-account-key-check-v1\n$body".toByteArray())
        val check = (hash[0].toInt() and 0xff shl 2) or (hash[1].toInt() and 0xff shr 6)
        val key = "$body${alphabet[check shr 5]}${alphabet[check and 31]}"
        check(CloudAccountKey.canonical(key) != null)
        secrets.add(key)
        return Account(UUID.randomUUID(), key).also(accounts::add)
    }

    private fun library(owner: Account): Library {
        val library = Library(UUID.randomUUID())
        library.roles[owner] = "owner"
        library.bindings[owner] = opaque(32)
        libraries[library.id] = library
        return library
    }

    private fun issue(family: Family): Pair<String, String> {
        val access = "sn_a_" + opaque(32)
        val refresh = "sn_r_" + opaque(32)
        tokens[access] = Token(family, true, now() + ACCESS_SECONDS)
        tokens[refresh] = Token(family, false, family.expiresAt)
        secrets.add(access)
        secrets.add(refresh)
        return access to refresh
    }

    private fun opaque(size: Int): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes(size))
    private fun bytes(size: Int) = ByteArray(size).also(random::nextBytes)

    // Answering

    private class Refusal(val code: String, val status: Int = STATUS.getValue(code), val retryAfter: Int? = null) : Exception()

    private class Reply(val status: Int, val body: JsonObject?)

    private fun answer(exchange: HttpExchange) {
        val path = exchange.requestURI.path.removePrefix("/")
        val query = exchange.requestURI.rawQuery.orEmpty().split('&').filter { '=' in it }
            .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        val bytes = exchange.requestBody.readBytes()
        val parts = path.split('/')
        val operation = exchange.requestMethod + " " + if (parts.size == 3 && parts[1] == "spaces") "space" else parts.last()
        val token = exchange.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")
        val body = if (bytes.isEmpty()) null else runCatching { Json.parseToJsonElement(String(bytes, Charsets.UTF_8)).jsonObject }.getOrNull()
        val planned = faults.firstOrNull { it.operation == null || it.operation == operation }?.also { faults.remove(it) }?.fault
        fun note(status: Int, code: String? = null) = calls.add(Call(operation, path, query, token, body, status, code))

        if (planned === Fault.LostRequest || breaksAt(operation, false)) {
            note(0)
            return
        }
        if (planned is Fault.Hold) {
            planned.reached.countDown()
            planned.gate.await()
        }
        if (planned is Fault.Before) planned.action()
        if (planned is Fault.Answer) {
            note(planned.status)
            planned.headers.forEach { (name, value) -> exchange.responseHeaders[name] = listOf(value) }
            return write(exchange, planned.status, planned.text)
        }

        val isRefresh = operation == "POST refresh"
        if (isRefresh) mostRefreshesAtOnce.accumulateAndGet(refreshes.incrementAndGet(), ::maxOf)
        val reply = try {
            if (planned is Fault.Refuse) throw Refusal(planned.code ?: "", planned.status, planned.retryAfter)
            if (bytes.isNotEmpty() && body == null) throw Refusal("invalid_request")
            if (exchange.requestHeaders.getFirst("Accept") != "application/json") throw Refusal("invalid_request")
            if (bytes.isNotEmpty() && exchange.requestHeaders.getFirst("Content-Type") != "application/json") throw Refusal("invalid_request")
            synchronized(lock) { perform(exchange.requestMethod, parts, query, token, body, exchange, planned as? Fault.RefuseRecord) }
                .let { reply -> reply.body?.let { Reply(reply.status, rewrite(operation, it)) } ?: reply }
        } catch (refusal: Refusal) {
            note(refusal.status, refusal.code)
            if (refusal.retryAfter != null && !retryAfterInBody) exchange.responseHeaders["Retry-After"] = listOf("${refusal.retryAfter}")
            return write(exchange, refusal.status, if (refusal.code.isEmpty()) "<html>refused</html>" else problem(refusal).toString())
        } finally {
            if (isRefresh) refreshes.decrementAndGet()
        }
        note(reply.status)
        if (planned === Fault.LostAnswer || breaksAt(operation, true)) return
        val text = reply.body?.toString()
        write(exchange, reply.status, text, if (planned === Fault.BrokenBody) text!!.length / 2 else null)
    }

    private fun write(exchange: HttpExchange, status: Int, text: String?, cutAt: Int? = null) {
        exchange.responseHeaders["Content-Type"] = listOf(if (status < 300) "application/json" else "application/problem+json")
        val bytes = text?.toByteArray(Charsets.UTF_8)
        exchange.sendResponseHeaders(status, if (bytes == null || bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes != null && bytes.isNotEmpty()) {
            exchange.responseBody.write(bytes, 0, cutAt ?: bytes.size)
            exchange.responseBody.flush()
        }
    }

    private fun problem(refusal: Refusal): JsonObject = json(
        "type" to "urn:snippets:error:${refusal.code}".js, "status" to JsonPrimitive(refusal.status), "code" to refusal.code.js,
        "requestId" to UUID.randomUUID().js,
        *(if (refusal.retryAfter != null && retryAfterInBody) arrayOf("retryAfterSeconds" to JsonPrimitive(refusal.retryAfter)) else emptyArray()),
    )

    private fun perform(
        method: String, parts: List<String>, query: Map<String, String>, token: String?, body: JsonObject?, exchange: HttpExchange,
        refused: Fault.RefuseRecord?,
    ): Reply {
        fun matches(verb: String, vararg path: String): Boolean =
            method == verb && parts.size == path.size && path.indices.all { path[it] == "*" || path[it] == parts[it] }
        fun nothing() = if (body != null) throw Refusal("invalid_request") else Unit
        fun authenticated(isLeaving: Boolean = false): Account {
            if (token == null || tokens[token]?.isAccess != true || !isAlive(token)) throw Refusal("authentication_required")
            return tokens.getValue(token).family.account.also { if (it.isRefused && !isLeaving) throw Refusal("forbidden") }
        }

        when {
            matches("GET", ".well-known", "snippets-sync") -> return Reply(200, JsonObject(discovery(document())))
            matches("POST", "v2", "auth", "accounts") -> {
                nothing()
                val account = newAccount()
                return Reply(200, json("accountKey" to account.key.js, "session" to session(Family(account, now() + FAMILY_SECONDS))))
            }
            matches("POST", "v2", "auth", "sign-in") -> {
                val key = shape(body, "accountKey").text("accountKey")
                val account = accounts.firstOrNull { it.key == key } ?: throw Refusal("invalid_account_key")
                return Reply(200, session(Family(account, now() + FAMILY_SECONDS)))
            }
            matches("POST", "v2", "auth", "refresh") -> return Reply(200, refresh(shape(body, "refreshToken").text("refreshToken")))
            matches("POST", "v2", "auth", "revoke") -> {
                val fields = shape(body, "token", "tokenTypeHint")
                val isAccess = when (fields.text("tokenTypeHint")) {
                    "access_token" -> true
                    "refresh_token" -> false
                    else -> throw Refusal("invalid_request")
                }
                tokens[fields.text("token")]?.takeIf { it.isAccess == isAccess }?.let { if (isAccess) it.isSpent = true else it.family.isRevoked = true }
                return Reply(204, null)
            }
            matches("POST", "v2", "auth", "device-requests") -> {
                val fields = shape(body, "recipientPublicKey", "nonce")
                val request = DeviceRequest("sn_d_" + opaque(32), fields.point("recipientPublicKey"), fields.data("nonce", 32), now() + 600)
                secrets.add(request.poll)
                val id = UUID.randomUUID()
                requests[id] = request
                return Reply(200, json("requestId" to id.js, "pollToken" to request.poll.js, "expiresAt" to date(request.expiresAt)))
            }
            matches("POST", "v2", "auth", "device-requests", "*", "approval") -> {
                val account = authenticated()
                val fields = shape(body, "spaceId", "pairingId")
                val space = fields.uuid("spaceId")
                val pairing = pairing(member(space, account), fields.uuid("pairingId"))
                requireWriter(space, account)
                if (pairing.ciphertext == null) throw Refusal("conflict")
                val request = requests[parsed(parts[3])] ?: throw Refusal("not_found")
                if (request.expiresAt <= now()) throw Refusal("pairing_expired")
                if (!request.publicKey.contentEquals(pairing.publicKey) || !request.nonce.contentEquals(pairing.nonce)) throw Refusal("conflict")
                if (request.account != null && (request.account !== account || request.space != space || request.pairing != pairing.id)) throw Refusal("conflict")
                request.account = account
                request.space = space
                request.pairing = pairing.id
                return Reply(204, null)
            }
            matches("POST", "v2", "auth", "device-requests", "*", "claim") -> {
                val poll = shape(body, "pollToken").text("pollToken")
                val request = requests[parsed(parts[3])]?.takeIf { it.poll == poll } ?: throw Refusal("not_found")
                if (request.expiresAt <= now()) throw Refusal("pairing_expired")
                val account = request.account ?: return Reply(200, json("state" to "pending".js, "expiresAt" to date(request.expiresAt)))
                if (request.claims >= 5) throw Refusal("conflict")
                request.family?.isRevoked = true
                val family = Family(account, now() + FAMILY_SECONDS)
                request.family = family
                request.claims += 1
                return Reply(200, json(
                    "state" to "approved".js, "expiresAt" to date(request.expiresAt), "spaceId" to request.space!!.js,
                    "pairingId" to request.pairing!!.js, "session" to session(family)))
            }
            matches("DELETE", "v2", "session") -> {
                nothing()
                authenticated(isLeaving = true)
                tokens.getValue(token!!).isSpent = true
                return Reply(204, null)
            }
            matches("GET", "v2", "spaces") -> {
                val account = authenticated()
                val mine = libraries.values.filter { account in it.roles }.sortedBy { it.id.toString() }
                return Reply(200, json("spaces" to JsonArray(mine.map { space(it, account) })))
            }
            matches("POST", "v2", "spaces") -> {
                nothing()
                val account = authenticated()
                val key = exchange.requestHeaders.getFirst("Idempotency-Key")?.also(::parsed) ?: throw Refusal("invalid_request")
                val id = createdBy.getOrPut(account to key) { library(account).id }
                return Reply(201, space(libraries.getValue(id), account))
            }
        }
        if (parts.size < 3 || parts[0] != "v2" || parts[1] != "spaces") throw Refusal("not_found")
        val account = authenticated()
        val id = parsed(parts[2])
        // The real server locks the library before it looks at the membership, and says this when it cannot.
        val isLocking = method != "GET" && parts.size == 4 && parts[3] in setOf("recovery-envelope", "key-bootstrap", "key-challenges")
        if (isLocking && libraries[id]?.roles?.containsKey(account) != true) throw Refusal("forbidden")
        val library = member(id, account)
        val scope = scope(library, account)
        fun pairingReply(status: Int, pairing: Pairing) = Reply(status, json("scope" to scope, "pairing" to json(
            "pairingId" to pairing.id.js, "recipientPublicKey" to base64(pairing.publicKey).js, "nonce" to base64(pairing.nonce).js,
            "authenticationTag" to tag(pairing.nonce, pairing.publicKey).js,
            "state" to (if (pairing.ciphertext == null) "pending" else "approved").js, "expiresAt" to date(pairing.expiresAt))))

        return when {
            matches("GET", "v2", "spaces", "*") -> Reply(200, space(library, account))
            matches("GET", "v2", "spaces", "*", "changes") -> Reply(200, changes(library, scope, query))
            matches("POST", "v2", "spaces", "*", "records", "batch") -> Reply(200, submit(library, account, body, refused))
            matches("GET", "v2", "spaces", "*", "recovery-envelope") -> Reply(200, recovery(library, scope))
            matches("PUT", "v2", "spaces", "*", "recovery-envelope") -> {
                val fields = shape(body, "proof", "expectedVersion", "keyEpoch", "algorithm", "ciphertext")
                if (library.roles[account] != "owner") throw Refusal("forbidden")
                val expected = fields.getValue("expectedVersion").let { if (it is JsonNull) null else it.jsonPrimitive.int }
                val envelope = envelope(fields, (library.recovery?.version ?: 0) + 1)
                if (envelope.epoch != library.keyEpoch) throw Refusal("conflict")
                val hash = sha256("snippets-recovery-action-v1\n${envelope.epoch}\n${expected ?: "null"}\n${envelope.algorithm}\n${envelope.ciphertext}".toByteArray())
                val challenge = proven(library, account, fields.getValue("proof").jsonObject, "replace_recovery", hash)
                challenge.receipt?.let { return Reply(200, it) }
                if (expected != library.recovery?.version) throw Refusal("conflict")
                library.recovery = envelope
                Reply(200, recovery(library, scope).also { challenge.receipt = it })
            }
            matches("GET", "v2", "spaces", "*", "key-authority") -> Reply(200, json(
                "scope" to scope, "keyEpoch" to JsonPrimitive(library.keyEpoch), "publicKey" to (library.authority?.let { base64(it).js } ?: JsonNull)))
            matches("POST", "v2", "spaces", "*", "key-bootstrap") -> {
                val fields = shape(body, "expectedScope", "publicKey", "recovery")
                requireScope(fields.getValue("expectedScope").jsonObject, scope)
                if (library.roles[account] != "owner") throw Refusal("forbidden")
                val recovery = shape(fields.getValue("recovery").jsonObject, "expectedVersion", "keyEpoch", "algorithm", "ciphertext")
                if (recovery.getValue("expectedVersion") !is JsonNull) throw Refusal("invalid_request")
                val envelope = envelope(recovery, 1)
                if (envelope.epoch != library.keyEpoch || library.authority != null || library.recovery != null || library.changes.isNotEmpty()) throw Refusal("conflict")
                library.authority = fields.data("publicKey", 32)
                library.recovery = envelope
                Reply(200, recovery(library, scope))
            }
            matches("POST", "v2", "spaces", "*", "key-challenges") -> {
                val fields = shape(body, "expectedScope", "action", "keyEpoch", "requestHash")
                val action = fields.text("action")
                if (action != "replace_recovery" && action != "approve_pairing") throw Refusal("invalid_request")
                requireScope(fields.getValue("expectedScope").jsonObject, scope)
                requireWriter(library.id, account)
                if (library.authority == null) throw Refusal("incompatible_version")
                if (fields.getValue("keyEpoch").jsonPrimitive.int != library.keyEpoch) throw Refusal("conflict")
                val id = UUID.randomUUID()
                val challenge = Challenge(action, library.keyEpoch, fields.data("requestHash", 32), bytes(32), now() + 300, account, scope)
                library.challenges[id] = challenge
                Reply(200, json("scope" to scope, "challenge" to json(
                    "challengeId" to id.js, "action" to action.js, "keyEpoch" to JsonPrimitive(challenge.epoch),
                    "requestHash" to base64(challenge.hash).js, "nonce" to base64(challenge.nonce).js, "expiresAt" to date(challenge.expiresAt))))
            }
            matches("POST", "v2", "spaces", "*", "pairings") -> {
                val fields = shape(body, "recipientPublicKey", "nonce", "expiresInSeconds")
                requireWriter(library.id, account)
                val seconds = fields.getValue("expiresInSeconds").jsonPrimitive.int
                if (seconds !in 60..600) throw Refusal("invalid_request")
                val pairing = Pairing(UUID.randomUUID(), fields.point("recipientPublicKey"), fields.data("nonce", 32), now() + seconds)
                library.pairings[pairing.id] = pairing
                pairingReply(201, pairing)
            }
            matches("GET", "v2", "spaces", "*", "pairings", "*") -> pairingReply(200, pairing(library, parsed(parts[4])))
            matches("DELETE", "v2", "spaces", "*", "pairings", "*") -> {
                requireWriter(library.id, account)
                library.pairings.remove(parsed(parts[4]))
                Reply(204, null)
            }
            matches("PUT", "v2", "spaces", "*", "pairings", "*", "approval") -> {
                val fields = shape(body, "proof", "recipientKeyHash", "algorithm", "ciphertext")
                requireWriter(library.id, account)
                val ciphertext = base64(fields.data("ciphertext"))
                if (fields.text("algorithm") != PAIRING_ALGORITHM) throw Refusal("invalid_request")
                val keyHash = fields.data("recipientKeyHash", 32)
                val hash = sha256("snippets-pairing-action-v1\n${parts[4]}\n${base64(keyHash)}\n$PAIRING_ALGORITHM\n$ciphertext".toByteArray())
                val challenge = proven(library, account, fields.getValue("proof").jsonObject, "approve_pairing", hash)
                challenge.receipt?.let { return Reply(200, it) }
                val pairing = pairing(library, parsed(parts[4]))
                if (pairing.ciphertext != null || !keyHash.contentEquals(sha256(pairing.publicKey))) throw Refusal("conflict")
                pairing.ciphertext = ciphertext
                pairingReply(200, pairing).also { challenge.receipt = it.body }
            }
            matches("POST", "v2", "spaces", "*", "pairings", "*", "claim") -> {
                nothing()
                val pairing = pairing(library, parsed(parts[4]))
                val ciphertext = pairing.ciphertext ?: throw Refusal("conflict")
                if (pairing.claimedBy != null && pairing.claimedBy !== account) throw Refusal("conflict")
                pairing.claimedBy = account
                Reply(200, json("scope" to scope, "pairingId" to pairing.id.js, "algorithm" to PAIRING_ALGORITHM.js, "ciphertext" to ciphertext.js))
            }
            else -> throw Refusal("not_found")
        }
    }

    private fun document(): Map<String, JsonElement> {
        val base = origin.text
        return json(
            "protocolMajor" to JsonPrimitive(2), "protocolMinor" to JsonPrimitive(1), "serverVersion" to "fake".js,
            "serverInstanceId" to instanceNow.js, "apiBase" to "$base/v2".js, "recordProfile" to "snippets-wire-v1".js,
            "capabilities" to JsonArray(capabilities.map { it.js }),
            "nativeAuth" to json(
                "flow" to "account_key".js, "createAccountEndpoint" to "$base/v2/auth/accounts".js,
                "signInEndpoint" to "$base/v2/auth/sign-in".js, "refreshEndpoint" to "$base/v2/auth/refresh".js,
                "revokeEndpoint" to "$base/v2/auth/revoke".js),
            "limits" to json(
                "maxBlobBytes" to JsonPrimitive(900_000), "maxRevisionBytes" to JsonPrimitive(256), "maxBatchRecords" to JsonPrimitive(50),
                "maxPageRecords" to JsonPrimitive(50), "maxRequestBytes" to JsonPrimitive(16_777_216),
                "maxResponseBytes" to JsonPrimitive(67_108_864), "maxKeyEnvelopeBytes" to JsonPrimitive(4_096),
                "maxPairingSeconds" to JsonPrimitive(600)),
        )
    }

    private fun session(family: Family): JsonObject {
        val (access, refresh) = issue(family)
        return json(
            "access_token" to access.js, "refresh_token" to refresh.js, "expires_in" to JsonPrimitive(ACCESS_SECONDS),
            "token_type" to "Bearer".js, "account" to json("id" to family.account.id.js))
    }

    private fun refresh(token: String): JsonObject {
        val known = tokens[token]?.takeIf { !it.isAccess } ?: throw Refusal("authentication_required")
        if (known.family.isRevoked || known.family.expiresAt <= now()) throw Refusal("authentication_required")
        if (known.isSpent) {
            known.family.isRevoked = true
            throw Refusal("authentication_required")
        }
        known.isSpent = true
        return session(known.family)
    }

    private fun member(id: UUID, account: Account): Library = libraries[id]?.takeIf { account in it.roles } ?: throw Refusal("not_found")
    private fun requireWriter(id: UUID, account: Account) {
        if (libraries.getValue(id).roles[account] == "reader") throw Refusal("forbidden")
    }

    private fun pairing(library: Library, id: UUID): Pairing {
        val pairing = library.pairings[id] ?: throw Refusal("not_found")
        if (pairing.expiresAt <= now()) throw Refusal("pairing_expired")
        return pairing
    }

    private fun scope(library: Library, account: Account): JsonObject = json(
        "serverInstanceId" to instanceNow.js, "spaceId" to library.id.js, "scopeBinding" to library.bindings.getValue(account).js,
        "datasetGeneration" to library.dataset.js, "feedEpoch" to library.feed.js)

    private fun space(library: Library, account: Account): JsonObject = json(
        "scope" to scope(library, account), "role" to library.roles.getValue(account).js, "keyEpoch" to JsonPrimitive(library.keyEpoch))

    private fun requireScope(expected: JsonObject, current: JsonObject) {
        if (expected.keys != current.keys) throw Refusal("invalid_request")
        for (key in listOf("serverInstanceId", "spaceId", "scopeBinding")) if (expected[key] != current[key]) throw Refusal("forbidden")
        if (expected["datasetGeneration"] != current["datasetGeneration"]) throw Refusal("dataset_reset")
        if (expected["feedEpoch"] != current["feedEpoch"]) throw Refusal("cursor_invalid")
    }

    private fun envelope(fields: JsonObject, version: Int): Envelope {
        if (fields.text("algorithm") != "snippets-recovery-hkdf-sha256-aes256gcm-v1") throw Refusal("invalid_request")
        return Envelope(version, fields.getValue("keyEpoch").jsonPrimitive.int, fields.text("algorithm"), base64(fields.data("ciphertext")), now())
    }

    private fun recovery(library: Library, scope: JsonObject): JsonObject = json(
        "scope" to scope, "keyEpoch" to JsonPrimitive(library.keyEpoch),
        "recovery" to (library.recovery?.let {
            json(
                "purpose" to "recovery".js, "version" to JsonPrimitive(it.version), "keyEpoch" to JsonPrimitive(it.epoch),
                "algorithm" to it.algorithm.js, "ciphertext" to it.ciphertext.js, "createdAt" to date(it.createdAt))
        } ?: JsonNull))

    private fun proven(library: Library, account: Account, proof: JsonObject, action: String, hash: ByteArray): Challenge {
        val fields = shape(proof, "challengeId", "signature")
        val authority = library.authority ?: throw Refusal("incompatible_version")
        val challenge = library.challenges[fields.uuid("challengeId")]?.takeIf { it.account === account } ?: throw Refusal("forbidden")
        requireScope(challenge.scope, scope(library, account))
        val message = "snippets-library-action-proof-v1\n".toByteArray() + challenge.nonce
        if (challenge.action != action || !challenge.hash.contentEquals(hash) || challenge.expiresAt <= now() ||
            !JdkEd25519.verifies(authority, message, fields.data("signature", 64))
        ) {
            throw Refusal("forbidden")
        }
        return challenge
    }

    // Records

    private fun version(library: Library, record: Record): String =
        "v2." + Base64.getUrlEncoder().withoutPadding().encodeToString(sha256("${library.id}/${library.dataset}/${record.id}/${record.generation}".toByteArray()))

    private fun server(library: Library, record: Record): JsonObject = json(
        "id" to record.id.js, "rev" to record.rev.js, "deleted" to JsonPrimitive(record.deleted), "blob" to record.blob.js,
        "recordVersion" to version(library, record).js)

    private fun changes(library: Library, scope: JsonObject, query: Map<String, String>): JsonObject {
        if (query.keys.any { it != "limit" && it != "cursor" }) throw Refusal("invalid_request")
        val asked = query["limit"]?.toIntOrNull() ?: 50
        if (asked !in 1..50) throw Refusal("invalid_request")
        val limit = minOf(asked, pageLimit)
        val cursor = query["cursor"]?.split('.')
        if (cursor != null) {
            if (cursor.size != 6 || cursor[0] != "v2") throw Refusal("cursor_invalid")
            if (cursor[1] != library.dataset.toString()) throw Refusal("dataset_reset")
            if (cursor[2] != library.feed.toString()) throw Refusal("cursor_invalid")
        }
        fun next(kind: String, sequence: Long, after: String) = "v2.${library.dataset}.${library.feed}.$kind.$sequence.$after".js
        if (cursor != null && cursor[3] == "delta") {
            val available = library.changes.filter { it.sequence > cursor[4].toLong() }
            val page = available.take(limit)
            return json(
                "scope" to scope, "records" to JsonArray(page.map { server(library, it.record) }),
                "cursor" to next("delta", page.lastOrNull()?.sequence ?: cursor[4].toLong(), "-"),
                "hasMore" to JsonPrimitive(available.size > page.size), "fullSnapshot" to JsonPrimitive(false))
        }
        // A snapshot is the library as it was when its first page was read.
        val highWater = cursor?.get(4)?.toLong() ?: library.sequence
        val after = cursor?.get(5) ?: ""
        val state = library.changes.filter { it.sequence <= highWater }.associate { it.record.id.toString() to it.record }
        val available = state.toSortedMap().filterKeys { it > after }.values.toList()
        val page = available.take(limit)
        val hasMore = available.size > page.size
        return json(
            "scope" to scope, "records" to JsonArray(page.map { server(library, it) }),
            "cursor" to if (hasMore) next("snapshot", highWater, page.last().id.toString()) else next("delta", highWater, "-"),
            "hasMore" to JsonPrimitive(hasMore), "fullSnapshot" to JsonPrimitive(true))
    }

    private fun submit(library: Library, account: Account, body: JsonObject?, refused: Fault.RefuseRecord?): JsonObject {
        val fields = shape(body, "expectedScope", "items")
        val items = fields.getValue("items").jsonArray.map { shape(it.jsonObject, "record", "expectedRecordVersion") }
        val records = items.map { shape(it.getValue("record").jsonObject, "id", "rev", "deleted", "blob") }
        val ids = records.map { it.uuid("id") }
        if (items.size !in 1..50 || ids.toSet().size != ids.size) throw Refusal("invalid_request")
        requireWriter(library.id, account)
        requireScope(fields.getValue("expectedScope").jsonObject, scope(library, account))
        val outcomes = items.indices.map { index ->
            val sent = records[index]
            val expected = items[index].getValue("expectedRecordVersion").let { if (it is JsonNull) null else it.jsonPrimitive.content }
            val current = library.records[ids[index]]
            val blob = base64(sent.data("blob"))
            when {
                refused?.id == ids[index] -> json(
                    "kind" to "rejected".js, "errorCode" to refused.code.js,
                    *(refused.retryAfter?.let { arrayOf("retryAfterSeconds" to JsonPrimitive(it)) } ?: emptyArray()))
                current?.let { version(library, it) } != expected -> json(
                    "kind" to "conflict".js, *(current?.let { arrayOf("authoritativeRecord" to server(library, it)) } ?: emptyArray()))
                else -> {
                    val record = Record(ids[index], sent.text("rev"), sent.getValue("deleted").jsonPrimitive.boolean, blob, (current?.generation ?: 0) + 1)
                    library.records[record.id] = record
                    library.changes.add(Change(++library.sequence, record))
                    json("kind" to "accepted".js, "recordVersion" to version(library, record).js, "revision" to record.rev.js)
                }
            }
        }
        return json(
            "scope" to scope(library, account), "outcomes" to JsonArray(outcomes),
            "partial" to JsonPrimitive(outcomes.any { it["kind"] != "accepted".js }))
    }

    // Reading requests

    private fun shape(body: JsonObject?, vararg members: String): JsonObject {
        if (body == null || body.keys != members.toSet()) throw Refusal("invalid_request")
        return body
    }

    private fun JsonObject.text(key: String): String =
        getValue(key).jsonPrimitive.takeIf { it.isString }?.contentOrNull ?: throw Refusal("invalid_request")

    private fun JsonObject.uuid(key: String): UUID = parsed(text(key))
    private fun parsed(text: String): UUID = runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text } ?: throw Refusal("invalid_request")

    private fun JsonObject.data(key: String, size: Int? = null): ByteArray {
        val bytes = runCatching { Base64.getDecoder().decode(text(key)) }.getOrNull()?.takeIf { base64(it) == text(key) } ?: throw Refusal("invalid_request")
        if (size != null && bytes.size != size) throw Refusal("invalid_request")
        return bytes
    }

    private fun JsonObject.point(key: String): ByteArray = data(key, 65).also { if (!P256.isPublicKey(it)) throw Refusal("invalid_request") }

    private fun tag(nonce: ByteArray, publicKey: ByteArray): String =
        sha256("snippets-pairing-confirm-v1".toByteArray() + nonce + publicKey).take(8)
            .map { "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"[it.toInt() and 31] }.joinToString("")

    companion object {
        const val ACCESS_SECONDS = 300L
        const val FAMILY_SECONDS = 30L * 86_400
        const val DEVICE_SIGN_IN = "native-device-sign-in-v1"
        const val PAIRING_ALGORITHM = "snippets-pairing-p256-hkdf-sha256-aes256gcm-v1"
        val ALL_CAPABILITIES = listOf(
            "native-account-key-v1", "library-action-proof-v1", "pairing-v2", "offline-recovery-v1", "resource-session-revocation", DEVICE_SIGN_IN,
        )

        private val STATUS = mapOf(
            "invalid_request" to 400, "authentication_required" to 401, "reauthentication_required" to 401, "invalid_account_key" to 401,
            "forbidden" to 403, "not_found" to 404, "conflict" to 409, "cursor_invalid" to 409, "dataset_reset" to 409,
            "pairing_expired" to 410, "payload_too_large" to 413, "incompatible_version" to 426, "quota_exceeded" to 429,
            "rate_limited" to 429, "dependency_unavailable" to 503, "internal_error" to 500,
        )

        private fun json(vararg members: Pair<String, JsonElement>) = JsonObject(members.toMap())
        private val String.js get() = JsonPrimitive(this)
        private val UUID.js get() = JsonPrimitive(toString())
        private fun date(seconds: Long) = JsonPrimitive(Instant.ofEpochSecond(seconds).toString())
        private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
        private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}
