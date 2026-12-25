package com.khm.snippets.core.icloud

import com.khm.snippets.core.icloud.testing.sealed
import com.khm.snippets.core.json.SwiftVectors
import com.khm.snippets.core.wire.WireFixtures
import com.khm.snippets.core.wire.WireRecord
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Vector `I01`, emitted from the unmodified `CloudKitRecordMapping.swift`. The link files in it are in [ICloudLinkFileTest]. */
class ICloudSwiftVectorsTest {

    private val vectors = SwiftVectors.cases("I01-icloud-link")

    @Test fun theAccountIdentityIsTheOneAppleDevicesDerive() {
        val cases = vectors.filter { it.kind == "account-identity" }
        assertEquals(3, cases.size)
        for (case in cases) {
            assertEquals(CloudKitSchema.CONTAINER, case.string("container"))
            val environment = CloudKitEnvironment.entries.single { it.rawValue == case.string("environment") }
            val identity = CloudKitAccount.identity(environment, case.string("userRecordName"))
            assertContentEquals(case.bytes("identityHex"), identity.data, case.label)
            assertTrue(CloudKitAccount.mayOwn(identity, environment, case.string("userRecordName")))
        }
    }

    @Test fun theFieldsAreTheOnesTheShippingMapperWrites() {
        val cases = vectors.filter { it.kind == "record-fields" }
        assertEquals(2, cases.size)
        for (case in cases) {
            val deleted = case.name == "record-tombstone"
            val body = CloudKitRequests.save(listOf(sealed(1, deleted = deleted)))
            assertEquals(case.string("zoneName"), body.getValue("zoneID").jsonObject.getValue("zoneName").jsonPrimitive.content)
            val written = body.getValue("operations").jsonArray.single().jsonObject.getValue("record").jsonObject
            val fields = written.getValue("fields").jsonObject
            assertEquals(case.strings("fields"), fields.keys.sorted())
            assertEquals(case.string("recordType"), written.getValue("recordType").jsonPrimitive.content)
            assertEquals(case.int("deletedAsInt64").toString(), fields.getValue("deleted").jsonObject.getValue("value").jsonPrimitive.content)
            assertEquals(deleted, case.boolean("webInt64ReadsAs"), "a shipped Apple app reads the INT64 as the flag")
        }
    }

    @Test fun theLargestRecordFitsTheDocumentedShape() {
        val largest = WireRecord(id = WireFixtures.id(1), rev = "r", deleted = false, blob = ByteArray(900_000) { it.toByte() })
        val bytes = CloudKitRequests.save(listOf(largest)).toString().length
        // Base64 adds a third. Whether the service takes it is experiment E8.
        assertTrue(bytes in 1_200_000..1_201_000, "$bytes")
        assertTrue(CloudKitLimits.PAGE_SIZES.last() * bytes < CloudKitLimits.MAXIMUM_ANSWER_BYTES, "the smallest page always fits")
    }
}
