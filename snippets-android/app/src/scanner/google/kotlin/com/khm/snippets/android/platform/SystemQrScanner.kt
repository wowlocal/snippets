package com.khm.snippets.android.platform

import android.content.Context
import com.google.mlkit.common.MlKit
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * For `Open-Source Notices`: what comes with the scanner under an open-source licence. The scanner
 * itself is under the ML Kit Terms of Service.
 */
val SCANNER_PARTS: String? = "Firebase Components and Data Transport"

/** The code scanner of Google Play services: its own screen, without a camera permission of the app. */
fun qrScanner(context: Context): QrScanner = GoogleQrScanner(context.applicationContext)

private class GoogleQrScanner(private val context: Context) : QrScanner {
    /** ML Kit would start with every start of the app. The manifest beside this file prevents that, so the first scan does it. */
    private fun startMlKit() {
        try {
            MlKit.initialize(context)
        } catch (_: IllegalStateException) {
            // It runs already: it can be started once in a process.
        }
    }

    override suspend fun scan(): QrScan = suspendCancellableCoroutine { continuation ->
        fun end(scan: QrScan) {
            if (continuation.isActive) continuation.resume(scan)
        }
        try {
            startMlKit()
            val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
            GmsBarcodeScanning.getClient(context, options).startScan()
                .addOnSuccessListener { code -> end(code.rawValue?.let(QrScan::Found) ?: QrScan.Found("")) }
                .addOnCanceledListener { end(QrScan.Cancelled) }
                .addOnFailureListener { failure ->
                    end(
                        when ((failure as? MlKitException)?.errorCode) {
                            MlKitException.CODE_SCANNER_CANCELLED -> QrScan.Cancelled
                            // Google Play services has begun the download with this very call.
                            MlKitException.CODE_SCANNER_UNAVAILABLE -> QrScan.Downloading
                            else -> QrScan.Unavailable
                        },
                    )
                }
        } catch (_: RuntimeException) {
            // A device without Google Play services.
            end(QrScan.Unavailable)
        }
    }
}
