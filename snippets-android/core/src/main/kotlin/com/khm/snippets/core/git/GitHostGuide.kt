package com.khm.snippets.core.git

import java.util.Locale

/**
 * What a repository address, possibly still being typed, says about its host: which
 * fields a form needs and which page of the host helps. The app phrases the advice.
 */
object GitHostGuide {
    enum class Host { GITHUB, GITLAB, OTHER }

    /** The branch offered when the one entered already holds someone else's files. */
    const val SUGGESTED_BRANCH = "snippets"

    fun host(address: String): Host {
        val name = hostName(address)
        return when {
            name == "github.com" || name.endsWith(".github.com") -> Host.GITHUB
            name == "gitlab.com" -> Host.GITLAB
            else -> Host.OTHER
        }
    }

    /** The lowercase host name in an HTTPS or SSH address; empty before there is one. */
    fun hostName(address: String): String {
        var rest = address.trimFoundationWhitespace().lowercase(Locale.ROOT).substringAfter("://")
        val at = rest.indexOf('@')
        if (at >= 0 && !rest.substring(0, at).contains('/')) rest = rest.substring(at + 1)
        return rest.takeWhile { it != '/' && it != ':' }
    }

    /**
     * Whether the address is an SSH one, recognized while it is still being typed so that a
     * form can hide the user name and token.
     */
    fun looksLikeSsh(address: String): Boolean {
        val text = address.trimFoundationWhitespace().lowercase(Locale.ROOT)
        if (text.startsWith("ssh://") || text.startsWith("git+ssh://")) return true
        if (text.contains("://")) return false
        val colon = text.indexOf(':')
        if (colon < 0) return text.startsWith("git@")
        // `https:` while the rest of the scheme is still being typed is not scp syntax.
        val before = text.substring(0, colon)
        return before != "http" && before != "https" && !before.contains('/')
    }

    /**
     * The user name sent with a token when the field is left empty. GitHub and GitLab accept
     * any name with a token; other hosts need the account name.
     */
    fun defaultUsername(address: String): String? = when (host(address)) {
        Host.GITHUB -> "x-access-token"
        Host.GITLAB -> "oauth2"
        Host.OTHER -> null
    }

    /** The page that creates an access token; null when the host is not known or the address is incomplete. */
    fun tokenPage(address: String): String? = when (host(address)) {
        Host.GITHUB -> "https://github.com/settings/personal-access-tokens/new"
        Host.GITLAB -> repositoryPath(address)?.let { "https://gitlab.com/$it/-/settings/access_tokens" }
        Host.OTHER -> null
    }

    /** The page that adds a deploy key to the repository. */
    fun deployKeyPage(address: String): String? {
        val path = repositoryPath(address) ?: return null
        return when (host(address)) {
            Host.GITHUB -> "https://github.com/$path/settings/keys/new"
            Host.GITLAB -> "https://gitlab.com/$path/-/settings/repository#js-deploy-keys-settings"
            Host.OTHER -> null
        }
    }

    /** `owner/repo`, when it is made of nothing that would need escaping in a link. */
    private fun repositoryPath(address: String): String? {
        val location = try {
            GitRepositoryLocation.parse(address)
        } catch (_: GitRemoteConfigurationException) {
            return null
        }
        val path = when (location) {
            is GitRepositoryLocation.Https -> location.url.path
            is GitRepositoryLocation.Ssh -> location.location.path
        }.trim('/').removeSuffix(".git")
        val valid = path.split('/').count { it.isNotEmpty() } >= 2 && path.all { it.isLetterOrDigit() || it in "-_./" }
        return path.takeIf { valid }
    }
}

/** Whether anyone can clone a repository without signing in. */
enum class GitRepositoryVisibility { PUBLIC, PRIVATE, UNKNOWN }

/** The anonymous check before a plain-text library is created (`repositoryVisibility`). */
internal object GitVisibilityCheck {
    /**
     * Asks without credentials, cookies or cache, following redirects within the same
     * origin only. An SSH address is checked only at the well-known hosts whose HTTPS
     * address it maps to; an alias or a self-hosted SSH host is unknown, never guessed.
     */
    suspend fun visibility(location: GitRepositoryLocation, engine: GitHttpEngine): GitRepositoryVisibility {
        val probe = probe(location) ?: return GitRepositoryVisibility.UNKNOWN
        val headers = listOf(
            "User-Agent" to GitSmartHttpClient.USER_AGENT, "Pragma" to "no-cache", "Cache-Control" to "no-cache",
        )
        var address = probe
        repeat(GitSmartHttpClient.MAXIMUM_REDIRECTS + 1) {
            val response = try {
                engine.execute(GitHttpRequest("GET", address, headers), GitWire.MAXIMUM_ADVERTISEMENT_BYTES)
            } catch (_: GitRemoteFailure) {
                return GitRepositoryVisibility.UNKNOWN
            }
            when (response.status) {
                200 -> return if (GitSmartHttpClient.mediaType(response) == "application/x-git-upload-pack-advertisement") {
                    GitRepositoryVisibility.PUBLIC
                } else {
                    GitRepositoryVisibility.UNKNOWN
                }
                401, 403, 404 -> return GitRepositoryVisibility.PRIVATE
            }
            address = GitSmartHttpClient.redirectTarget("GET", probe, address, response) ?: return GitRepositoryVisibility.UNKNOWN
        }
        return GitRepositoryVisibility.UNKNOWN
    }

    /** The `info/refs` address that tells whether `location` is public; null when none is known to. */
    fun probe(location: GitRepositoryLocation): String? {
        val base = when (location) {
            is GitRepositoryLocation.Https -> location.url.toString()
            is GitRepositoryLocation.Ssh -> {
                val forge = publicForge(location.location) ?: return null
                try {
                    GitRemote.normalizedUrl("https://$forge/${location.location.path.trim('/')}").toString()
                } catch (_: GitRemoteConfigurationException) {
                    return null
                }
            }
        }
        return "$base/info/refs?service=${GitService.UPLOAD_PACK.serviceName}"
    }

    /** The HTTPS host of a well-known forge an SSH address points at, if it does. */
    fun publicForge(location: GitSshLocation): String? {
        val port = location.port ?: GitSshHostKeyStore.DEFAULT_PORT
        return when (location.host.lowercase(Locale.ROOT)) {
            "github.com" -> "github.com".takeIf { port == 22 }
            "ssh.github.com" -> "github.com".takeIf { port == 22 || port == 443 }
            "gitlab.com" -> "gitlab.com".takeIf { port == 22 }
            "altssh.gitlab.com" -> "gitlab.com".takeIf { port == 443 }
            "codeberg.org" -> "codeberg.org".takeIf { port == 22 }
            "bitbucket.org" -> "bitbucket.org".takeIf { port == 22 }
            else -> null
        }
    }
}
