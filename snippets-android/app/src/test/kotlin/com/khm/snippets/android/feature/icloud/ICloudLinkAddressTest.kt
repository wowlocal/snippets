package com.khm.snippets.android.feature.icloud

import com.khm.snippets.core.crypto.RecoveryKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ICloudLinkAddressTest {
    private val symbols = RecoveryKey.encode(ByteArray(RecoveryKey.BYTE_COUNT) { (it * 7).toByte() })
    private val shown = RecoveryKey.grouped(symbols)

    @Test
    fun theQrCodeOfAnAppleDeviceHoldsACode() {
        assertEquals(symbols, ICloudLinkAddress.codeIn("snippets://icloud-link?code=$shown"))
        assertEquals(symbols, ICloudLinkAddress.codeIn("snippets://icloud-link?code=$symbols"))
        assertEquals("a browser's spelling", symbols, ICloudLinkAddress.codeIn("SNIPPETS://iCloud-Link/?code=${shown.lowercase()}"))
    }

    @Test
    fun aTypoIsNoCode() {
        val last = symbols.last()
        val other = RecoveryKey.ALPHABET.first { it != last }
        assertNull(ICloudLinkAddress.codeIn("snippets://icloud-link?code=${symbols.dropLast(1)}$other"))
        assertNull(ICloudLinkAddress.codeIn("snippets://icloud-link?code=${symbols.dropLast(1)}"))
        assertNull(ICloudLinkAddress.codeIn("snippets://icloud-link?code=$symbols$last"))
        assertNull(ICloudLinkAddress.codeIn("snippets://icloud-link?code="))
    }

    @Test
    fun nothingElseIsRead() {
        val others = listOf(
            "", shown, "https://example.com", "https://icloud-link?code=$shown", "snippets:icloud-link?code=$shown",
            "snippets://share?code=$shown", "snippets://icloud-link.example.com?code=$shown", "snippets://me@icloud-link?code=$shown",
            "snippets://icloud-link:80?code=$shown", "snippets://icloud-link/more?code=$shown", "snippets://icloud-link?kode=$shown",
            "snippets://icloud-link?code=$shown&code=$shown", "snippets://icloud-link?a=b&code=$shown", "snippets://icloud-link?code=$shown#x",
            "snippets://icloud-link?code=${shown.replace("-", "%2D")}", "snippets://icloud-link?code=${shown.replace('-', ' ')}",
            " snippets://icloud-link?code=$shown", "snippets://icloud-link?code=$shown\n", "x snippets://icloud-link?code=$shown",
        )
        for (other in others) assertNull(other, ICloudLinkAddress.codeIn(other))
    }
}
