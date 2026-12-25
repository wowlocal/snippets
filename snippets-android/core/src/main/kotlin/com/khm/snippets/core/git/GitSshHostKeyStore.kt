package com.khm.snippets.core.git

import java.io.IOException
import java.util.Locale

/** A host key a connection saw but did not trust. Public information. */
data class GitSshPresentedHostKey(
    /** `ssh-ed25519 AAAA…`, without a comment. */
    val openSshKey: String,
    /** `SHA256:…`, as `ssh-keygen -lf` and the hosts' documentation print it. */
    val fingerprint: String,
    /** A different key was trusted for this host before: warn, and let the user confirm it deliberately. */
    val replacesTrustedKey: Boolean,
    /**
     * The host's name when this exact key is one it publishes (GitHub, GitLab, …), so the
     * trust prompt can say the comparison was made. The user still confirms.
     */
    val publishedBy: String? = null,
)

/**
 * Where trusted host keys are kept: host id to `<key type> <base64>`. Host keys are
 * public, so ordinary preferences will do. Both functions may block.
 */
interface GitSshTrustedKeys {
    @Throws(IOException::class)
    fun load(): Map<String, String>

    /** Replaces the whole map, durably. */
    @Throws(IOException::class)
    fun save(keys: Map<String, String>)

    /** For tests and previews. */
    class InMemory : GitSshTrustedKeys {
        @Volatile private var keys: Map<String, String> = emptyMap()
        override fun load(): Map<String, String> = keys
        override fun save(keys: Map<String, String>) {
            this.keys = keys.toMap()
        }
    }
}

/**
 * Host keys trusted on first use, after the user confirmed the fingerprint
 * (`GitSSHHostKeyStore`). Nothing here ever trusts a key by itself, and a changed key is
 * never accepted silently.
 *
 * One key per host. [JschGitSshConnector] asks a host for the type of key it is trusted
 * with first, so a host with several keys keeps presenting the trusted one; a verdict of
 * [Verdict.CHANGED] means that the host no longer has it.
 *
 * Thread-safe. Functions that read or write [GitSshTrustedKeys] block.
 */
class GitSshHostKeyStore(private val storage: GitSshTrustedKeys) {
    enum class Verdict { TRUSTED, UNKNOWN, CHANGED }

    private val lock = Any()
    private val presented = HashMap<String, GitSshPresentedHostKey>()

    /**
     * Checks `openSshKey` for `hostId`. An untrusted key is remembered (in memory) so that
     * Settings can show its fingerprint and, if the user confirms, trust exactly that key.
     */
    @Throws(IOException::class)
    fun check(hostId: String, openSshKey: String): Verdict = synchronized(lock) {
        val key = keyOnly(openSshKey)
        val trusted = storage.load()[hostId]
        if (trusted == key) return Verdict.TRUSTED
        presented[hostId] = GitSshPresentedHostKey(
            openSshKey = key,
            fingerprint = OpenSshKeys.fingerprint(key) ?: "unknown",
            replacesTrustedKey = trusted != null,
        )
        if (trusted == null) Verdict.UNKNOWN else Verdict.CHANGED
    }

    /** The untrusted key this host presented last, until it is trusted. */
    fun presentedKey(location: GitSshLocation): GitSshPresentedHostKey? {
        val key = synchronized(lock) { presented[hostId(location)] } ?: return null
        return key.copy(publishedBy = publisher(key.fingerprint, location))
    }

    /**
     * Trusts the key last presented by this host, and only that key: false, and nothing
     * stored, when `fingerprint` (the one the user saw and confirmed) is not its.
     */
    @Throws(IOException::class)
    fun trustPresentedKey(location: GitSshLocation, fingerprint: String): Boolean = synchronized(lock) {
        val hostId = hostId(location)
        val key = presented[hostId]?.takeIf { it.fingerprint == fingerprint } ?: return false
        storage.save(storage.load() + (hostId to key.openSshKey))
        presented.remove(hostId)
        true
    }

    /** `<type> <base64>` of the key trusted for this host. */
    @Throws(IOException::class)
    fun trustedKey(location: GitSshLocation): String? = synchronized(lock) { storage.load()[hostId(location)] }

    /** The type of the key trusted for `hostId`, to ask the host for that key and no other. */
    @Throws(IOException::class)
    internal fun trustedKeyType(hostId: String): String? =
        synchronized(lock) { storage.load()[hostId]?.substringBefore(' ') }

    companion object {
        private class Publisher(val name: String, val fingerprints: Set<String>)

        /**
         * SHA-256 fingerprints the big hosts publish for their SSH host keys. The same table
         * as in `GitSSHSupport.swift`; update both only from the host's documentation,
         * checked against a live scan (last on 2026-12-25). Only an exact match on port 22
         * counts.
         */
        private val PUBLISHED = mapOf(
            "github.com" to Publisher(
                "GitHub",
                setOf(
                    "SHA256:+DiY3wvvV6TuJJhbpZisF/zLDA0zPMSvHdkr4UvCOqU",
                    "SHA256:p2QAMXNIC1TJYWeIOttrVc98/R1BUFWu3/LiyKgUfQM",
                    "SHA256:uNiVztksCsDhcc0u9e8BujQXVUpKZIDTMczCvj3tD2s",
                ),
            ),
            "gitlab.com" to Publisher(
                "GitLab",
                setOf(
                    "SHA256:eUXGGm1YGsMAS7vkcx6JOJdOGHPem5gQp4taiCfCLB8",
                    "SHA256:HbW3g8zUjNSksFbqTiUWPWg2Bq1x8xdGUrliXFzSnUw",
                    "SHA256:ROQFvPThGrW4RuWLoL9tq9I9zJ42fK4XywyRtbOz/EQ",
                ),
            ),
            "codeberg.org" to Publisher(
                "Codeberg",
                setOf(
                    "SHA256:mIlxA9k46MmM6qdJOdMnAQpzGxF4WIVVL+fj+wZbw0g",
                    "SHA256:T9FYDEHELhVkulEKKwge5aVhVTbqCW0MIRwAfpARs/E",
                    "SHA256:6QQmYi4ppFS4/+zSZ5S4IU+4sa6rwvQ4PbhCtPEBekQ",
                ),
            ),
            "bitbucket.org" to Publisher(
                "Bitbucket",
                setOf(
                    "SHA256:ybgmFkzwOSotHTHLJgHO0QN8L0xErw6vd0VhFA9m3SM",
                    "SHA256:FC73VB6C4OQLSCrjEayhMp9UMxS97caD/Yyi2bhW/J0",
                    "SHA256:46OSHA1Rmj8E8ERTC6xkNcmGOw9oFxYr0WF6zWW8l1E",
                ),
            ),
        )

        /** The name of the host that publishes `fingerprint` as its own, if `location` is that host. */
        fun publisher(fingerprint: String, location: GitSshLocation): String? {
            if (location.port != null && location.port != DEFAULT_PORT) return null
            return PUBLISHED[location.host.lowercase(Locale.ROOT)]?.takeIf { fingerprint in it.fingerprints }?.name
        }

        /** `host` or `[host]:port`, as OpenSSH writes `known_hosts`. */
        fun hostId(location: GitSshLocation): String {
            val host = location.host.lowercase(Locale.ROOT)
            return if (location.port == null || location.port == DEFAULT_PORT) host else "[$host]:${location.port}"
        }

        internal const val DEFAULT_PORT = 22

        private fun keyOnly(openSshKey: String): String =
            openSshKey.split(' ').filter { it.isNotEmpty() }.take(2).joinToString(" ")
    }
}
