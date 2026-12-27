package com.khm.snippets.android.app

import com.khm.snippets.android.BuildConfig
import com.khm.snippets.core.cloud.CloudAccount
import com.khm.snippets.core.cloud.CloudFeature
import com.khm.snippets.core.cloud.CloudSecretStore
import com.khm.snippets.core.icloud.CloudKitEnvironment
import com.khm.snippets.core.icloud.CloudKitHttpEngine
import com.khm.snippets.core.icloud.OkHttpCloudKitHttpEngine
import com.khm.snippets.core.vault.VaultAuthenticator
import kotlinx.coroutines.CoroutineDispatcher

/**
 * What this build can sync with besides Git. iCloud needs an API token of the container
 * (`snippets.icloud.apiToken.development` / `.production` in `local.properties`); without one it
 * does not exist in the app, not even disabled (D45). Snippets Cloud has a flag (D42), and an
 * address: with the flag alone its screen says that it is not configured, and nothing is there to
 * contact anybody.
 */
class ProviderBuild(val iCloud: ICloudBuild? = null, val hasSnippetsCloud: Boolean = false, cloud: CloudBuild? = null) {
    /** Never without the flag. */
    val cloud: CloudBuild? = cloud.takeIf { hasSnippetsCloud }

    companion object {
        val Current: ProviderBuild
            get() = ProviderBuild(
                iCloud = BuildConfig.ICLOUD_API_TOKEN.takeIf { it.isNotEmpty() }?.let { token ->
                    ICloudBuild(CloudKitEnvironment.entries.first { it.rawValue == BuildConfig.ICLOUD_ENVIRONMENT }, token)
                },
                hasSnippetsCloud = BuildConfig.SNIPPETS_CLOUD,
                cloud = CloudBuild.of(BuildConfig.SNIPPETS_CLOUD, BuildConfig.SNIPPETS_CLOUD_URL),
            )
    }
}

/** @param token Identifies the app and not the user; it is part of the address of every request. */
class ICloudBuild(val environment: CloudKitEnvironment, val token: String, val engine: () -> CloudKitHttpEngine = ::OkHttpCloudKitHttpEngine)

/** Makes the account of a build that has Snippets Cloud. Tests make one at a server of their own. */
fun interface CloudBuild {
    fun account(secrets: CloudSecretStore, owner: VaultAuthenticator, background: CoroutineDispatcher): CloudAccount

    companion object {
        /** `null` unless the flag is set and [address] is one of `https://host[:port]`. */
        fun of(isEnabled: Boolean, address: String): CloudBuild? = CloudFeature.of(isEnabled, address)?.let { feature ->
            CloudBuild { secrets, owner, background -> CloudAccount(feature, secrets, owner, background) }
        }
    }
}
