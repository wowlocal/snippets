package com.khm.snippets.core.icloud.testing

import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.icloud.CloudKitSchema
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * CloudKit Web Services on a loopback port, as far as `docs/spec/05-icloud.md` §2 to §4 uses
 * it: users with a private database each, zones with a change feed, change tags, conditional
 * writes, partial failures, limits, physical deletions, zone deletion, and web tokens that
 * are replaced by every answer.
 *
 * It answers what the specification marks as documented or observed. Where that is an
 * assumption (an experiment of §11 will tell), the behaviour is a `var` here, so that both
 * answers can be tested.
 *
 * An Apple device does not come through the web service. The API token [DEVICE_TOKEN] stands
 * for one: it is signed in as [DEVICE_USER] without a web token.
 */
class FakeCloudKit(private val environment: String = "production") : Closeable {

    // What the experiments may overturn

    /** E7: whether a web token is worthless as soon as the next one was issued. */
    @Volatile var strictTokens = true

    /** E8: the most a record may hold, in blob bytes. */
    @Volatile var maximumBlobBytes = 1_000_000

    /** E8: the most a request may hold, as sent. Above it: 413 without a code. */
    @Volatile var maximumRequestBytes = Int.MAX_VALUE

    /** E4: the answer to a sync token this service does not honour. */
    @Volatile var staleCursorCode = "BAD_REQUEST"

    /** E8: the words for a create of something that exists, and for an update of something that does not. */
    @Volatile var existsCode = "CONFLICT"
    @Volatile var missingCode = "NOT_FOUND"

    /** E5: whether `users/caller` names the user at the top level or in `users[0]`. */
    @Volatile var callerAtTopLevel = true

    /** The most records one page of a feed holds, whatever was asked for. */
    @Volatile var pageLimit = 200

    // Accounts

    @Volatile var apiTokenRevoked = false

    /** Advanced Data Protection: the private database is closed to the web service. */
    @Volatile var privateDatabaseBlocked = false

    @Volatile var storageFull = false

    /** The clock that records are stamped with. The `Date` header of an answer is always the real time. */
    @Volatile var now: () -> Long = System::currentTimeMillis

    private class Session(val user: String) {
        val issued = ArrayList<String>()
        var current = ""
        var ended = false
    }

    // Data

    private class Record(
        val name: String, val type: String, var tag: String, val fields: LinkedHashMap<String, JsonElement>, val created: Long,
    ) {
        var modified = created
        var sequence = 0L
        var isRemoved = false
    }

    /** [generation] changes when a zone is deleted and created again. */
    private class Zone(val generation: String) {
        val records = LinkedHashMap<String, Record>()
        var sequence = 0L
    }

    private val lock = Any()
    private val databases = HashMap<String, LinkedHashMap<String, Zone>>()
    private val sessions = ArrayList<Session>()
    private var nextTag = 1_000L
    private var nextToken = 1

    /** Frozen copies of the zones, for reads that lag behind. */
    private var frozen: Map<String, Map<String, Zone>>? = null

    // Faults

    sealed class Fault {
        /** The connection breaks before the request is looked at. */
        object LostRequest : Fault()

        /** The request is carried out and its answer never arrives. */
        object LostAnswer : Fault()

        /** The headers arrive and the body breaks off. */
        object BrokenBody : Fault()

        /** The request is refused without being carried out. */
        class Refuse(val status: Int, val code: String?, val retryAfter: Double? = null) : Fault()

        /** The request is carried out and the answer is an error all the same. */
        class RefuseAfterDoing(val status: Int, val code: String?) : Fault()

        /** One record of the request is refused with [code]; the others are carried out. */
        class RefuseRecord(val name: String, val code: String, val retryAfter: Double? = null) : Fault()

        /** The answer leaves out this record. */
        class ForgetRecord(val name: String) : Fault()

        /** A read is answered from the state at the last [freeze]. */
        object StaleRead : Fault()

        /** The answer is this text. */
        class Answer(val text: String) : Fault()

        /** The answer waits until [release] is called. */
        class Hold : Fault() {
            val reached = java.util.concurrent.CountDownLatch(1)
            val gate = java.util.concurrent.CountDownLatch(1)
            fun release() = gate.countDown()
        }
    }

    private class Planned(val path: String?, val fault: Fault)

    private val faults = CopyOnWriteArrayList<Planned>()

    /** The next request whose path ends in [path] (any, when `null`) meets [fault]. Faults for one path are met in the order they were planned. */
    fun plan(fault: Fault, path: String? = null, times: Int = 1) = repeat(times) { faults.add(Planned(path, fault)) }

    /** Remembers the present state for [Fault.StaleRead]. */
    fun freeze() = synchronized(lock) {
        frozen = databases.mapValues { (_, zones) -> zones.mapValues { (_, zone) -> copy(zone) } }
    }

    // What a test looks at

    class Call(val path: String, val body: JsonObject?, val webToken: String?, val status: Int)

    /** Every request in order, the ones that met a fault included. */
    val calls = CopyOnWriteArrayList<Call>()
    fun paths(): List<String> = calls.map { it.path.substringAfter('/') }

    private val running = AtomicInteger()

    /** The most requests with a web token that were under way at the same time. */
    val mostAtOnce = AtomicInteger()

    // The server

    private val executor: ExecutorService = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        executor = this@FakeCloudKit.executor
        createContext("/") { exchange -> exchange.use(::answer) }
        start()
    }

    val origin: String = "http://127.0.0.1:${server.address.port}"

    override fun close() {
        faults.forEach { (it.fault as? Fault.Hold)?.release() }
        server.stop(0)
        executor.shutdownNow()
    }

    private inline fun HttpExchange.use(block: (HttpExchange) -> Unit) = try {
        block(this)
    } finally {
        close()
    }

    // Test controls: what Apple's pages and other devices do

    /** Someone signs in on Apple's page: the web token its callback carries. */
    fun signIn(user: String = DEVICE_USER): String = synchronized(lock) {
        val session = Session(user)
        sessions.add(session)
        issue(session)
    }

    /** Every web session of [user] ends, as after two weeks or a changed password. */
    fun endSessions(user: String = DEVICE_USER) = synchronized(lock) { sessions.filter { it.user == user }.forEach { it.ended = true } }

    fun createZone(name: String, user: String = DEVICE_USER): Unit = synchronized(lock) {
        database(user).putIfAbsent(name, Zone(UUID.randomUUID().toString()))
    }

    fun deleteZone(name: String, user: String = DEVICE_USER) {
        synchronized(lock) { database(user).remove(name) }
    }

    /** Removes a record physically, which no Snippets app does. */
    fun removePhysically(name: String, zone: String = CloudKitSchema.LIBRARY_ZONE, user: String = DEVICE_USER) = synchronized(lock) {
        val stored = database(user).getValue(zone)
        val record = stored.records.getValue(name)
        record.isRemoved = true
        record.sequence = ++stored.sequence
    }

    /** Puts a record in, as another device's unconditional write. Returns its change tag. */
    fun put(
        name: String, fields: Map<String, JsonElement>, zone: String = CloudKitSchema.LIBRARY_ZONE,
        type: String = CloudKitSchema.RECORD_TYPE, user: String = DEVICE_USER,
    ): String = synchronized(lock) { store(database(user).getValue(zone), name, type, fields).tag }

    fun recordNames(zone: String = CloudKitSchema.LIBRARY_ZONE, user: String = DEVICE_USER): Set<String> = synchronized(lock) {
        database(user)[zone]?.records?.values?.filterNot { it.isRemoved }?.mapTo(LinkedHashSet()) { it.name }.orEmpty()
    }

    fun changeTag(name: String, zone: String = CloudKitSchema.LIBRARY_ZONE, user: String = DEVICE_USER): String? = synchronized(lock) {
        database(user)[zone]?.records?.get(name)?.takeUnless { it.isRemoved }?.tag
    }

    fun zoneNames(user: String = DEVICE_USER): Set<String> = synchronized(lock) { database(user).keys.toSet() }

    private fun database(user: String) = databases.getOrPut(user) { LinkedHashMap() }

    private fun copy(zone: Zone): Zone = Zone(zone.generation).also { copy ->
        copy.sequence = zone.sequence
        for ((name, record) in zone.records) {
            copy.records[name] = Record(record.name, record.type, record.tag, LinkedHashMap(record.fields), record.created).also {
                it.modified = record.modified
                it.sequence = record.sequence
                it.isRemoved = record.isRemoved
            }
        }
    }

    // Answering

    private class Refusal(val status: Int, val code: String?, val reason: String, val extra: Map<String, JsonElement> = emptyMap()) : Exception()

    private fun answer(exchange: HttpExchange) {
        val query = exchange.requestURI.rawQuery.orEmpty().split('&').filter { '=' in it }
            .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        val webToken = query["ckWebAuthToken"]
        val body = exchange.requestBody.readBytes()
        val root = "/database/1/${CloudKitSchema.CONTAINER}/$environment/"
        val path = exchange.requestURI.path.removePrefix(root)
        val fault = faults.firstOrNull { it.path == null || path.endsWith(it.path) }?.also { faults.remove(it) }?.fault
        val isDevice = query["ckAPIToken"] == DEVICE_TOKEN
        if (!isDevice) mostAtOnce.accumulateAndGet(running.incrementAndGet(), ::maxOf)
        try {
            val json = if (body.isEmpty()) null else Json.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject
            fun note(status: Int) = calls.add(Call(path, json, webToken, status))
            if (fault === Fault.LostRequest) {
                note(0)
                return
            }
            if (fault is Fault.Hold) {
                fault.reached.countDown()
                fault.gate.await()
            }

            var nextToken: String? = null
            var status = 200
            var text: String
            try {
                if (exchange.requestURI.path == path || !(isDevice || query["ckAPIToken"] == API_TOKEN) || apiTokenRevoked && !isDevice) {
                    throw Refusal(401, "AUTHENTICATION_FAILED", "Authentication failed, please check you have the correct API Token for this container")
                }
                val user = if (isDevice) DEVICE_USER else synchronized(lock) {
                    if (webToken == null) throw signInRequired()
                    val session = sessions.firstOrNull { webToken in it.issued }
                    if (session == null || session.ended) throw signInRequired()
                    if (strictTokens && webToken != session.current) throw Refusal(401, "AUTHENTICATION_FAILED", "Authentication failed")
                    nextToken = issue(session)
                    session.user
                }
                if (body.size > maximumRequestBytes) throw Refusal(413, null, "")
                if (fault is Fault.Refuse) {
                    val extra = fault.retryAfter?.let { mapOf<String, JsonElement>("retryAfter" to JsonPrimitive(it)) }.orEmpty()
                    throw Refusal(fault.status, fault.code, "injected", extra)
                }
                text = synchronized(lock) { perform(path, json, user, fault) }.toString()
                if (fault is Fault.RefuseAfterDoing) throw Refusal(fault.status, fault.code, "injected")
                if (fault is Fault.Answer) text = fault.text
            } catch (refusal: Refusal) {
                status = refusal.status
                text = if (refusal.code == null) "<html>refused</html>" else buildJsonObject {
                    put("uuid", UUID.randomUUID().toString())
                    put("serverErrorCode", refusal.code)
                    put("reason", refusal.reason)
                    refusal.extra.forEach { (key, value) -> put(key, value) }
                }.toString()
            }
            note(status)
            if (fault === Fault.LostAnswer) return

            val bytes = text.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders["Content-Type"] = listOf("application/json; charset=UTF-8")
            nextToken?.let { exchange.responseHeaders["X-Apple-CloudKit-Web-Auth-Token"] = listOf(it) }
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.write(bytes, 0, if (fault === Fault.BrokenBody) bytes.size / 2 else bytes.size)
            exchange.responseBody.flush()
        } finally {
            if (!isDevice) running.decrementAndGet()
        }
    }

    private fun signInRequired() = Refusal(
        421, "AUTHENTICATION_REQUIRED", "request needs authorization",
        mapOf("redirectURL" to JsonPrimitive("https://idmsa.apple.com/IDMSWebAuth/auth?oauth_token=x")),
    )

    /** Tokens hold the characters that go wrong when an address is built carelessly. */
    private fun issue(session: Session): String {
        val token = "82__54__${nextToken++}+/${UUID.randomUUID()}=="
        session.issued.add(token)
        session.current = token
        return token
    }

    private fun perform(path: String, body: JsonObject?, user: String, fault: Fault?): JsonObject {
        if (path == "public/users/caller") return buildJsonObject {
            val named = buildJsonObject { put("userRecordName", user) }
            if (callerAtTopLevel) put("userRecordName", user) else put("users", JsonArray(listOf(named)))
        }
        if (privateDatabaseBlocked) throw Refusal(403, "ACCESS_DENIED", "private db access disabled for this account")
        val zones: Map<String, Zone> = if (fault === Fault.StaleRead) frozen!![user].orEmpty() else database(user)
        return when (path) {
            "private/zones/list" -> buildJsonObject { put("zones", JsonArray(zones.keys.map { zoneEntry(it, user) })) }
            "private/zones/modify" -> modifyZones(body!!, user)
            "private/changes/zone" -> changes(body!!, zones, user)
            "private/records/lookup" -> lookup(body!!, zones)
            "private/records/modify" -> modify(body!!, user, fault)
            else -> throw Refusal(404, "NOT_FOUND", "no such endpoint")
        }
    }

    private fun zoneEntry(name: String, user: String) = buildJsonObject {
        put("zoneID", buildJsonObject { put("zoneName", name); put("ownerRecordName", user) })
    }

    private fun zoneName(json: JsonObject): String = json.getValue("zoneID").jsonObject.getValue("zoneName").jsonPrimitive.content

    private fun modifyZones(body: JsonObject, user: String): JsonObject = buildJsonObject {
        put("zones", JsonArray(body.getValue("operations").jsonArray.map { it.jsonObject }.map { operation ->
            val name = zoneName(operation.getValue("zone").jsonObject)
            when (operation.getValue("operationType").jsonPrimitive.content) {
                "create" -> database(user).putIfAbsent(name, Zone(UUID.randomUUID().toString()))
                "delete" -> database(user).remove(name)
                else -> throw Refusal(400, "BAD_REQUEST", "unknown operation")
            }
            zoneEntry(name, user)
        }))
    }

    // `<generation of the zone>:<sequence>`, in base64: a token of another or an earlier zone is told apart.
    private fun syncToken(zone: Zone, sequence: Long) = Base64Std.encode("${zone.generation}:$sequence".toByteArray())

    private fun changes(body: JsonObject, zones: Map<String, Zone>, user: String): JsonObject {
        val request = body.getValue("zones").jsonArray.single().jsonObject
        val name = zoneName(request)
        // An error for one zone sits inside a successful answer.
        fun refused(code: String) = buildJsonObject {
            put("zones", JsonArray(listOf(JsonObject(zoneEntry(name, user) + mapOf("serverErrorCode" to JsonPrimitive(code), "reason" to JsonPrimitive("x"))))))
        }
        val zone = zones[name] ?: return refused("ZONE_NOT_FOUND")
        val given = request["syncToken"]?.jsonPrimitive?.contentOrNull
        val since = if (given == null) 0L else {
            val parts = Base64Std.decodeCanonical(given)?.let { String(it).split(':') }
            parts?.takeIf { it.size == 2 && it[0] == zone.generation }?.get(1)?.toLongOrNull() ?: return refused(staleCursorCode)
        }
        val limit = minOf(request["resultsLimit"]?.jsonPrimitive?.intOrNull ?: 200, 200, pageLimit)
        // Each record once, at the place of its last change. A read from the beginning does not list what is gone.
        val pending = zone.records.values.filter { it.sequence > since && !(given == null && it.isRemoved) }.sortedBy { it.sequence }
        val page = pending.take(limit)
        val more = pending.size > page.size
        val end = if (more) page.last().sequence else maxOf(zone.sequence, since)
        return buildJsonObject {
            put("zones", JsonArray(listOf(JsonObject(zoneEntry(name, user) + buildJsonObject {
                put("syncToken", syncToken(zone, end))
                put("moreComing", more)
                put("records", JsonArray(page.map { record ->
                    if (record.isRemoved) buildJsonObject { put("recordName", record.name); put("deleted", true) } else describe(record, null)
                }))
            }))))
        }
    }

    private fun describe(record: Record, desiredKeys: Set<String>?): JsonObject = buildJsonObject {
        put("recordName", record.name)
        put("recordType", record.type)
        put("fields", JsonObject(record.fields.filterKeys { desiredKeys == null || it in desiredKeys }))
        put("pluginFields", JsonObject(emptyMap()))
        put("recordChangeTag", record.tag)
        put("created", buildJsonObject { put("timestamp", record.created) })
        put("modified", buildJsonObject { put("timestamp", record.modified) })
        put("deleted", false)
    }

    private fun recordError(name: String, code: String, retryAfter: Double? = null) = buildJsonObject {
        put("recordName", name)
        put("serverErrorCode", code)
        put("reason", "injected or refused")
        retryAfter?.let { put("retryAfter", it) }
    }

    private fun lookup(body: JsonObject, zones: Map<String, Zone>): JsonObject {
        val zone = zones[zoneName(body)] ?: throw Refusal(404, "ZONE_NOT_FOUND", "Zone does not exist")
        return buildJsonObject {
            put("records", JsonArray(body.getValue("records").jsonArray.map { element ->
                val name = element.jsonObject.getValue("recordName").jsonPrimitive.content
                zone.records[name]?.takeUnless { it.isRemoved }?.let { describe(it, null) } ?: recordError(name, "NOT_FOUND")
            }))
        }
    }

    private fun modify(body: JsonObject, user: String, fault: Fault?): JsonObject {
        val zone = database(user)[zoneName(body)] ?: throw Refusal(404, "ZONE_NOT_FOUND", "Zone does not exist")
        val operations = body.getValue("operations").jsonArray.map { it.jsonObject }
        if (operations.size > 200) throw Refusal(400, "BAD_REQUEST", "too many operations")
        val desired = body["desiredKeys"]?.jsonArray?.mapTo(HashSet()) { it.jsonPrimitive.content }
        val isAtomic = body["atomic"]?.jsonPrimitive?.booleanOrNull ?: true

        fun refusal(operation: JsonObject): JsonObject? {
            val record = operation.getValue("record").jsonObject
            val name = record.getValue("recordName").jsonPrimitive.content
            val held = zone.records[name]?.takeUnless { it.isRemoved }
            val tag = record["recordChangeTag"]?.jsonPrimitive?.contentOrNull
            if (fault is Fault.RefuseRecord && fault.name == name) return recordError(name, fault.code, fault.retryAfter)
            val blob = ((record["fields"] as? JsonObject)?.get("blob") as? JsonObject)?.get("value")?.jsonPrimitive?.contentOrNull
            if (blob != null && Base64Std.decodeCanonical(blob).let { it == null || it.size > maximumBlobBytes }) return recordError(name, "BAD_REQUEST")
            return when (operation.getValue("operationType").jsonPrimitive.content) {
                "create" -> when {
                    storageFull -> recordError(name, "QUOTA_EXCEEDED")
                    held != null -> recordError(name, existsCode)
                    else -> null
                }
                "update" -> when {
                    held == null -> recordError(name, missingCode)
                    // Apple refuses an update without a tag.
                    tag == null -> recordError(name, "BAD_REQUEST")
                    tag != held.tag -> recordError(name, "CONFLICT")
                    storageFull -> recordError(name, "QUOTA_EXCEEDED")
                    else -> null
                }
                "delete" -> when {
                    held == null -> recordError(name, "NOT_FOUND")
                    tag != held.tag -> recordError(name, "CONFLICT")
                    else -> null
                }
                // Everything a client could do without a condition. The library must never see one.
                "forceUpdate", "forceReplace" -> null
                else -> recordError(name, "BAD_REQUEST")
            }
        }

        if (isAtomic && operations.any { refusal(it) != null }) return buildJsonObject {
            put("records", JsonArray(operations.map { operation ->
                refusal(operation) ?: recordError(operation.getValue("record").jsonObject.getValue("recordName").jsonPrimitive.content, "ATOMIC_ERROR")
            }))
        }
        val results = operations.map { operation ->
            refusal(operation) ?: run {
                val record = operation.getValue("record").jsonObject
                val name = record.getValue("recordName").jsonPrimitive.content
                if (operation.getValue("operationType").jsonPrimitive.content == "delete") {
                    val held = zone.records.getValue(name)
                    held.isRemoved = true
                    held.sequence = ++zone.sequence
                    buildJsonObject { put("recordName", name); put("deleted", true) }
                } else {
                    val type = record["recordType"]?.jsonPrimitive?.contentOrNull ?: throw Refusal(400, "BAD_REQUEST", "no record type")
                    describe(store(zone, name, type, record.getValue("fields").jsonObject), desired)
                }
            }
        }
        return buildJsonObject {
            put("records", JsonArray(results.filterNot { fault is Fault.ForgetRecord && it["recordName"]?.jsonPrimitive?.content == fault.name }))
        }
    }

    private fun store(zone: Zone, name: String, type: String, fields: Map<String, JsonElement>): Record {
        val time = now()
        val held = zone.records[name]?.takeUnless { it.isRemoved }
        val record = held ?: Record(name, type, "", LinkedHashMap(), time).also {
            zone.records.remove(name)
            zone.records[name] = it
        }
        // An update changes the named fields and keeps the others.
        record.fields.putAll(fields)
        record.modified = time
        record.sequence = ++zone.sequence
        record.tag = java.lang.Long.toString(++nextTag, 36)
        return record
    }

    companion object {
        const val API_TOKEN = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

        /** Stands for an Apple device that is signed in to iCloud. */
        const val DEVICE_TOKEN = "an-apple-device"
        const val DEVICE_USER = "_0123456789abcdef0123456789abcdef"
        const val OTHER_USER = "_fedcba9876543210fedcba9876543210"

        fun fields(rev: String, deleted: Boolean, blob: ByteArray): Map<String, JsonElement> = mapOf(
            "rev" to buildJsonObject { put("value", rev); put("type", "STRING") },
            "deleted" to buildJsonObject { put("value", if (deleted) 1 else 0); put("type", "INT64") },
            "blob" to buildJsonObject { put("value", Base64Std.encode(blob)); put("type", "BYTES") },
        )
    }
}
