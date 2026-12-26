package com.khm.snippets.core.backup

import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.model.SnippetTagging
import com.khm.snippets.core.text.FoundationText
import com.khm.snippets.core.vault.VaultDocument
import com.khm.snippets.core.vault.VaultRecord
import java.util.UUID

/**
 * [BackupMerge.plan] as it was ported from Swift, line for line, scanning both files for
 * every record. The reference for `BackupMergeDifferentialTest`; too slow to run while the
 * library guard is held.
 */
internal object ScanningBackupMerge {

    @Throws(BackupImportFailure::class)
    fun plan(
        currentSnippets: List<Snippet>,
        currentVault: VaultDocument?,
        incomingSnippets: List<Snippet>,
        incomingVault: VaultDocument?,
        importDate: Double,
        importedClocks: Map<UUID, Hlc>,
        authoritativeOrdinaryRecovery: Boolean = false,
    ): BackupMerge.Plan {
        val incomingPlain = incomingSnippets.map(::normalizedBackupSnippet)
        val incoming = incomingVault?.removingLocalConflictInstallReceipts()
        val existingPlain = if (authoritativeOrdinaryRecovery) emptyList() else currentSnippets
        val existingSecure = currentVault?.records.orEmpty()

        if (incoming != null && currentVault != null) {
            if (currentVault.schemaVersion != incoming.schemaVersion ||
                currentVault.kid != incoming.kid ||
                currentVault.vaultSalt != incoming.vaultSalt
            ) {
                throw BackupImportFailure.IncompatibleVault()
            }
        }

        val conflicts = ArrayList<BackupMerge.Conflict>()
        for (snippet in incomingPlain) {
            val secureById = existingSecure.firstOrNull { it.id == snippet.id }
            if (secureById != null) {
                conflicts.add(BackupMerge.Conflict.OrdinaryIdIsSecure(snippet.displayName, displayName(secureById)))
                continue
            }
            val key = keywordKey(snippet.keyword)
            val secureByKeyword = if (key.isEmpty()) null else existingSecure.firstOrNull { keywordKey(it.keyword) == key }
            if (secureByKeyword != null) {
                conflicts.add(BackupMerge.Conflict.OrdinaryKeywordIsSecure(snippet.normalizedKeyword, displayName(secureByKeyword)))
                continue
            }
            val idMatch = existingPlain.firstOrNull { it.id == snippet.id }
            if (idMatch != null && key.isNotEmpty()) {
                val keywordMatch = existingPlain.firstOrNull { it.id != snippet.id && keywordKey(it.keyword) == key }
                if (keywordMatch != null) {
                    conflicts.add(
                        BackupMerge.Conflict.OrdinaryIdMatchesButKeywordIsTaken(
                            snippet.displayName, idMatch.displayName, snippet.normalizedKeyword, keywordMatch.displayName,
                        ),
                    )
                }
            }
        }
        for (record in incoming?.records.orEmpty()) {
            val ordinaryById = existingPlain.firstOrNull { it.id == record.id }
            if (ordinaryById != null) {
                conflicts.add(BackupMerge.Conflict.SecureIdIsOrdinary(displayName(record), ordinaryById.displayName))
                continue
            }
            val key = keywordKey(record.keyword)
            if (key.isEmpty()) continue
            val keyword = Snippet.sanitizedKeyword(record.keyword)
            val ordinaryByKeyword = existingPlain.firstOrNull { keywordKey(it.keyword) == key }
            if (ordinaryByKeyword != null) {
                conflicts.add(BackupMerge.Conflict.SecureKeywordIsOrdinary(keyword, ordinaryByKeyword.displayName))
                continue
            }
            val keywordMatch = existingSecure.firstOrNull { it.id != record.id && keywordKey(it.keyword) == key }
            if (keywordMatch != null) {
                conflicts.add(BackupMerge.Conflict.SecureKeywordIsTaken(displayName(record), keyword, displayName(keywordMatch)))
            }
        }
        if (conflicts.isNotEmpty()) throw BackupImportFailure.Conflicts(conflicts.take(BackupMerge.MAXIMUM_REPORTED_CONFLICTS))

        val mergedPlain = ArrayList(existingPlain)
        for (snippet in incomingPlain) upsertBackupSnippet(snippet, mergedPlain)

        val mergedVault = when {
            incoming == null -> currentVault
            currentVault == null -> incoming
            else -> mergeVault(currentVault, incoming, importDate, importedClocks)
        }
        return BackupMerge.Plan(mergedPlain, mergedVault, incomingPlain.size, incoming?.records?.size ?: 0)
    }

    private fun mergeVault(
        current: VaultDocument,
        incoming: VaultDocument,
        importDate: Double,
        importedClocks: Map<UUID, Hlc>,
    ): VaultDocument {
        val records = ArrayList(current.records)
        for (record in incoming.records) {
            val index = records.indexOfFirst { it.id == record.id }
            if (index >= 0 && sameBackupRecord(records[index], record)) continue
            val installed = record.copy(
                updatedAt = maxOf(importDate, record.updatedAt),
                hlc = importedClocks[record.id] ?: record.hlc,
            )
            if (index >= 0) records[index] = installed else records.add(installed)
        }
        return current.copy(
            // This device's doors stay. The recovery wrap is portable and safe to fill;
            // passphrase and CLI wraps belong to the device that made them.
            wrapRecovery = current.wrapRecovery ?: incoming.wrapRecovery,
            x = incoming.x.filterKeys { it !in current.x } + current.x,
            records = records,
        )
    }

    private fun normalizedBackupSnippet(snippet: Snippet): Snippet = snippet.copy(
        keyword = snippet.normalizedKeyword,
        tags = SnippetTagging.normalizedTags(snippet.tags),
        updatedAt = if (snippet.updatedAt < snippet.createdAt) snippet.createdAt else snippet.updatedAt,
    )

    private fun upsertBackupSnippet(incoming: Snippet, merged: MutableList<Snippet>) {
        val sameId = merged.indexOfFirst { it.id == incoming.id }
        if (sameId >= 0) {
            merged[sameId] = incoming
            return
        }
        val key = keywordKey(incoming.keyword)
        val sameKeyword = if (key.isEmpty()) -1 else merged.indexOfFirst { keywordKey(it.keyword) == key }
        if (sameKeyword >= 0) {
            merged[sameKeyword] = incoming.copy(id = merged[sameKeyword].id, createdAt = merged[sameKeyword].createdAt)
            return
        }
        merged.add(0, incoming)
    }

    private fun keywordKey(keyword: String): String = SnippetTagging.filterKey(Snippet.sanitizedKeyword(keyword))

    private fun displayName(record: VaultRecord): String =
        FoundationText.trimWhitespaceAndNewlines(record.name).ifEmpty { "Untitled Snippet" }

    /**
     * Everything but the merge clocks, which the first import stamps locally. The exact
     * ciphertext counts, so importing a good backup can repair a record whose `sealed`
     * was damaged even when its stored hash survived.
     */
    private fun sameBackupRecord(first: VaultRecord, second: VaultRecord): Boolean =
        first.copy(updatedAt = second.updatedAt, hlc = second.hlc) == second
}
