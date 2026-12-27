package com.khm.snippets.core.store

import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.interchange.SnippetDeepLink
import com.khm.snippets.core.interchange.SnippetExport
import com.khm.snippets.core.interchange.SnippetImportParser
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.model.SnippetTagging
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import java.util.Random
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Imports and received links: `preparedImport` and `upsertImportedSnippet` of
 * `SnippetStore.swift`, the import tests of `SnippetsIOSTests.swift`, and
 * `IncomingSnippetLinkCoordinatorTests.swift`.
 */
class StoreImportTest {

    /** Secure rows without a vault behind them. */
    private class FixedRows(private val shells: List<Snippet>) : SecureRows {
        override val revision = MutableStateFlow(0L)
        override fun secureShellsForDisplay(): List<Snippet> = shells
        override fun isSecure(id: UUID): Boolean = shells.any { it.id == id }
        override fun reconcileInterruptedMove() = Unit
        override fun update(id: UUID, changes: SnippetChanges) = error("not used")
        override fun delete(id: UUID) = error("not used")
    }

    private suspend fun StoreFixture.withSecure(vararg shells: Snippet): LibraryStore =
        process().also { store -> store.load { FixedRows(shells.toList()) } }

    /** `testImportingTheSameNativeExportTwiceDoesNotCreateDuplicates` */
    @Test fun theSameExportTwiceAddsNothing() = storeTest("twice") { f ->
        val store = f.opened()
        val file = SnippetExport.encode(listOf(plain(1, keyword = "once"), plain(2)))
        val incoming = SnippetImportParser.parse(file).snippets
        assertEquals(ImportPreview(total = 2, added = 2, replaced = 0), store.previewImport(incoming).value())
        assertTrue(store.ordinary.isEmpty())
        assertEquals(2, store.importSnippets(incoming).value())
        assertEquals(ImportPreview(total = 2, added = 0, replaced = 2), store.previewImport(incoming).value())
        assertEquals(2, store.importSnippets(incoming).value())
        assertEquals(incoming.toSet(), store.ordinary.toSet())
        store.saved()
        assertEquals(store.ordinary, f.disk())
    }

    /** `testExportStructurallyExcludesSecureShells` */
    @Test fun anExportHasNoSecureRow() = storeTest("export") { f ->
        f.seed(plain(1, name = "Ordinary"))
        val secret = plain(2, name = "Encrypted", content = "a body that must not be here")
        val store = f.withSecure(secret)
        assertEquals("", store.state.value.secureShells.single().content, "a body that came along is dropped")
        val text = String(SnippetExport.encode(store.exportableSnippets().value()))
        assertTrue("Ordinary" in text)
        assertFalse("Encrypted" in text || secret.id.toString().uppercase() in text)
        assertEquals(StoreFailure.NotAvailableForSecure, store.shareLink(secret.id).reason())
        assertEquals(StoreFailure.NotAvailableForSecure, store.duplicate(secret.id).reason())
    }

    @Test fun aRecordReplacesItsIdElseItsKeywordElseGoesToTheFront() = storeTest("upsert") { f ->
        f.seed(plain(1, keyword = "one"), plain(2, keyword = "Größe"), plain(3))
        val store = f.opened()
        val sameId = plain(3, name = "same id", keyword = "\\three ").copy(tags = listOf("a", "A"), updatedAt = 1.0, createdAt = 5.0)
        val sameKeyword = plain(20, name = "same keyword", keyword = "GROSSE", updatedAt = 900_000_000.0)
        assertEquals(4, store.importSnippets(listOf(sameId, sameKeyword, plain(21), plain(22))).value())

        assertEquals(listOf(22, 21, 1, 2, 3).map { plain(it).id }, store.ordinary.map { it.id })
        assertEquals(sameId.copy(keyword = "three", tags = listOf("a"), updatedAt = 5.0), store.ordinary.last())
        assertEquals(sameKeyword.copy(id = plain(2).id, createdAt = plain(2).createdAt), store.ordinary[3])
        assertTrue(store.undo().value())
        assertEquals(3, store.ordinary.size, "one step")
    }

    @Test fun anyConflictRefusesTheWholeImport() = storeTest("conflicts") { f ->
        f.seed(plain(1, name = "One", keyword = "one"), plain(2, name = "Two", keyword = "two"))
        val secure = plain(3, name = "Secret", keyword = "secret")
        val store = f.withSecure(secure)
        val before = store.state.value

        suspend fun conflicts(vararg incoming: Snippet) =
            assertIs<StoreFailure.ImportConflicts>(store.importSnippets(incoming.toList()).reason()).conflicts

        assertEquals(
            listOf(
                ImportConflict.RepeatedId(plain(8).id, "Snippet 8", "Snippet 8"),
                ImportConflict.RepeatedKeyword("Éa", "Snippet 8", "Snippet 9"),
            ),
            conflicts(plain(8), plain(8, keyword = "ea"), plain(9, keyword = "Éa")),
        )
        assertEquals(
            listOf(
                ImportConflict.IdIsSecure("Snippet 3"),
                ImportConflict.KeywordIsSecure("Snippet 9", "SECRET", "Secret"),
                ImportConflict.KeywordIsTaken("Snippet 1", "One", "two", "Two"),
            ),
            conflicts(plain(3), plain(9, keyword = "SECRET"), plain(1, keyword = "two"), plain(10)),
        )
        val many = store.importSnippets((1..20).flatMap { listOf(plain(it + 100), plain(it + 100)) }).reason()
        assertEquals(20, assertIs<StoreFailure.ImportConflicts>(many).count)
        assertEquals(8, many.conflicts.size)
        assertEquals(StoreFailure.EmptyImport, store.importSnippets(emptyList()).reason())
        assertEquals(StoreFailure.EmptyImport, store.previewImport(emptyList()).reason())
        assertEquals(before, store.state.value, "nothing was changed or published")
        assertFalse(store.undo().value())
    }

    @Test fun aRaycastExportIsImportedInTheChosenReading() = storeTest("raycast") { f ->
        val file = """[{"name":"Mail","text":"me@example.com","keyword":"!mail"},{"name":"Date","text":"{date \"yyyy\"}"}]"""
        val prepared = SnippetImportParser.parse(file.toByteArray())
        val store = f.opened()
        assertEquals(2, store.importSnippets(prepared.snippets(preservingExclamationPrefix = false)).value())
        assertEquals(setOf("mail", ""), store.ordinary.map { it.keyword }.toSet())
        assertEquals(2, store.importSnippets(prepared.snippets(preservingExclamationPrefix = true)).value())
        assertEquals(1, store.ordinary.count { it.keyword == "!mail" })
    }

    /** The indexed merge against the Swift loop, written down as it stands there. */
    @Test fun theMergeAgreesWithTheReferenceLoop() {
        fun reference(imported: List<Snippet>, library: List<Snippet>): List<Snippet> {
            val merged = ArrayList(library)
            for (incoming in imported) {
                val sameId = merged.indexOfFirst { it.id == incoming.id }
                val key = SnippetTagging.filterKey(incoming.normalizedKeyword)
                val sameKeyword = merged.indexOfFirst { SnippetTagging.filterKey(it.normalizedKeyword) == key }
                when {
                    sameId >= 0 -> merged[sameId] = incoming
                    key.isNotEmpty() && sameKeyword >= 0 ->
                        merged[sameKeyword] = incoming.copy(id = merged[sameKeyword].id, createdAt = merged[sameKeyword].createdAt)
                    else -> merged.add(0, incoming)
                }
            }
            return merged
        }
        repeat(3_000) { seed ->
            val random = Random(seed.toLong())
            fun list(size: Int) = (0 until random.nextInt(size)).map {
                plain(random.nextInt(12), name = "n$it", keyword = listOf("", "", "a", "A", "b", "c", "d")[random.nextInt(7)])
            }
            val library = list(9)
            val imported = list(9)
            assertEquals(reference(imported, library), ImportPlanner.merge(imported, library), "seed $seed")
        }
    }

    // Links: `IncomingSnippetLinkCoordinatorTests.swift`

    private suspend fun LibraryStore.trusted(): UUID {
        val id = create(name = "Trusted", content = "trusted body").value()
        update(id, SnippetChanges(keyword = "sig")).value()
        saved()
        return id
    }

    private val sharedLink = SnippetDeepLink.url(plain(50, name = "Incoming", keyword = "SIG", content = "external body"), isSecure = false)

    /** `testShareLinkDoesNotMutateBeforeAcceptanceAndReplacementIsDisabled`, `testUnchangedShareReviewStillSucceeds` */
    @Test fun aSharedSnippetReplacesOnlyWhenAcceptedAndArrivesDisabled() = storeTest("link-replace") { f ->
        val store = f.opened()
        val id = store.trusted()
        val before = store.ordinary
        val review = store.reviewLink(sharedLink).value()
        assertEquals(before, store.ordinary)
        assertEquals(id, review.replaced?.id)
        assertEquals("external body", review.incoming.content)

        assertEquals(id, store.acceptLink(review).value())
        val replaced = store.ordinary.single()
        assertEquals("external body", replaced.content)
        assertFalse(replaced.isEnabled)
        assertEquals(before.single().createdAt, replaced.createdAt)
        store.undo().value()
        assertEquals(before, store.ordinary)
    }

    /** `testShareReviewRejectsRecordThatAppearsAfterNonreplacementReview` */
    @Test fun aRecordThatAppearedSinceTheReviewIsNotReplaced() = storeTest("link-appeared") { f ->
        val store = f.opened()
        val review = store.reviewLink(sharedLink).value()
        assertNull(review.replaced)
        store.trusted()
        val before = store.state.value
        val file = f.sandbox.library.readBytes()
        assertEquals(StoreFailure.LinkReviewOutdated, store.acceptLink(review).reason())
        assertEquals(before, store.state.value)
        assertContentEquals(file, f.sandbox.library.readBytes())
    }

    /** `testShareReviewRejectsChangedReplacementWithoutAnyMutation` */
    @Test fun aRecordThatChangedSinceTheReviewIsNotReplaced() = storeTest("link-changed") { f ->
        val store = f.opened()
        val id = store.trusted()
        val review = store.reviewLink(sharedLink).value()
        store.update(id, SnippetChanges(content = "edited while the review was open")).value()
        assertEquals(StoreFailure.LinkReviewOutdated, store.acceptLink(review).reason())
        assertEquals("edited while the review was open", store.ordinary.single().content)
        store.delete(id).value()
        assertEquals(StoreFailure.LinkReviewOutdated, store.acceptLink(review).reason())
        val fresh = store.reviewLink(sharedLink).value()
        store.setPinned(store.create(name = "unrelated").value(), true).value()
        assertEquals(fresh.incoming.id, store.acceptLink(fresh).value(), "an unrelated change does not matter")
        assertFalse(assertNotNull(store.snippet(fresh.incoming.id)).isEnabled)
    }

    /** `testCreationLinkCreatesAUniqueDisabledSnippet` */
    @Test fun aCreationLinkMakesANewDisabledSnippet() = storeTest("link-create") { f ->
        val store = f.opened()
        val existing = store.trusted()
        val review = store.reviewLink("snippets://new?name=New&keyword=sig&content=linked").value()
        assertEquals(SnippetDeepLink.Kind.CREATION, review.kind)
        val id = store.acceptLink(review).value()
        assertNotEquals(existing, id)
        val created = assertNotNull(store.snippet(id))
        assertEquals(listOf("sig", "linked"), listOf(created.keyword, created.content))
        assertFalse(created.isEnabled)
        assertEquals("trusted body", store.snippet(existing)?.content)
        store.saved()
        assertEquals(store.ordinary, f.disk())
        assertTrue(store.undo().value())
        assertEquals(listOf(existing), store.ordinary.map { it.id }, "one step")
    }

    @Test fun aSharedSnippetMayNotTakeASecureKeyword() = storeTest("link-secure") { f ->
        val store = f.withSecure(plain(3, name = "Secret", keyword = "sig"))
        val review = store.reviewLink(sharedLink).value()
        assertIs<ImportConflict.KeywordIsSecure>(assertIs<StoreFailure.ImportConflicts>(store.acceptLink(review).reason()).conflicts.single())
        assertTrue(store.ordinary.isEmpty())
        assertEquals(StoreFailure.InvalidLink(SnippetDeepLink.Error.UNSUPPORTED_URL), store.reviewLink("https://example.com").reason())
    }

    @Test fun anImportOfALibraryFileKeepsEveryField() = storeTest("fields") { f ->
        val snippet = plain(1, keyword = "kw", updatedAt = 812742226.219845).copy(tags = listOf("a", "b"), isEnabled = false, isPinned = true)
        val store = f.opened()
        store.importSnippets(SnippetImportParser.parse(SnippetLibraryCodec.encode(listOf(snippet))).snippets).value()
        assertEquals(listOf(snippet), store.ordinary)
    }
}
