package com.khm.snippets.android.platform

/** How a scan ended. */
sealed interface QrScan {
    class Found(val text: String) : QrScan {
        override fun toString(): String = "Found(<hidden>)"
    }

    data object Cancelled : QrScan

    /** The scanner is not on this device yet and is being downloaded. A later scan finds it. */
    data object Downloading : QrScan

    /** This device has no scanner, or it could not be started. */
    data object Unavailable : QrScan
}

/** Reads one QR code with a scanner of the system. The app itself never uses the camera. */
fun interface QrScanner {
    /**
     * It may never return: when the user leaves the scanner through the app's icon, nobody says so.
     * Whoever waits must be able to go on without it, and to cancel. A new scan ends the one before.
     */
    suspend fun scan(): QrScan
}
