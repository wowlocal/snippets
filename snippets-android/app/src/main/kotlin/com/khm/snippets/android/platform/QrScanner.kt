package com.khm.snippets.android.platform

/** How a scan ended. */
sealed interface QrScan {
    class Found(val text: String) : QrScan {
        override fun toString(): String = "Found(<hidden>)"
    }

    data object Cancelled : QrScan

    /** This device has no scanner, or it could not be started. */
    data object Unavailable : QrScan
}

/** Reads one QR code with a scanner of the system. The app itself never uses the camera. */
fun interface QrScanner {
    suspend fun scan(): QrScan
}
