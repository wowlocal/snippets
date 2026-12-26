package com.khm.snippets.android.app

import com.khm.snippets.android.BuildConfig
import com.khm.snippets.core.icloud.CloudKitEnvironment
import com.khm.snippets.core.icloud.CloudKitHttpEngine
import com.khm.snippets.core.icloud.OkHttpCloudKitHttpEngine

/**
 * What this build can sync with besides Git. iCloud needs an API token of the container
 * (`snippets.icloud.apiToken.development` / `.production` in `local.properties`); without one it
 * does not exist in the app, not even disabled (D45). Snippets Cloud has a flag (D42).
 */
class ProviderBuild(val iCloud: ICloudBuild? = null, val hasSnippetsCloud: Boolean = false) {
    companion object {
        val Current: ProviderBuild
            get() = ProviderBuild(
                iCloud = BuildConfig.ICLOUD_API_TOKEN.takeIf { it.isNotEmpty() }?.let { token ->
                    ICloudBuild(CloudKitEnvironment.entries.first { it.rawValue == BuildConfig.ICLOUD_ENVIRONMENT }, token)
                },
                hasSnippetsCloud = BuildConfig.SNIPPETS_CLOUD,
            )
    }
}

/** @param token Identifies the app and not the user; it is part of the address of every request. */
class ICloudBuild(val environment: CloudKitEnvironment, val token: String, val engine: () -> CloudKitHttpEngine = ::OkHttpCloudKitHttpEngine)
