package com.khm.snippets.android.platform

import android.content.Context
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import com.khm.snippets.core.diagnostics.DiagnosticAppInfo

/** The installed build, as About and the diagnostics manifest name it. */
data class AppInfo(val versionName: String, val versionCode: Long, val packageName: String, val androidVersion: String, val sdkInt: Int) {
    fun forDiagnostics() = DiagnosticAppInfo(
        version = versionName,
        build = versionCode.toString(),
        bundleId = packageName,
        osVersion = sdkInt.toString(),
        architecture = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown",
    )

    companion object {
        fun read(context: Context): AppInfo {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            return AppInfo(
                versionName = info.versionName.orEmpty(),
                versionCode = PackageInfoCompat.getLongVersionCode(info),
                packageName = context.packageName,
                androidVersion = Build.VERSION.RELEASE,
                sdkInt = Build.VERSION.SDK_INT,
            )
        }
    }
}
