package com.khm.snippets.android.feature.editor

import androidx.lifecycle.ViewModelStore
import com.khm.snippets.android.data.EditorNotice
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.testing.EditorHarness
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.id
import com.khm.snippets.android.testing.onBodyChange
import com.khm.snippets.android.testing.seed
import com.khm.snippets.android.testing.snippet
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test

/** What two editors have to say at the same time. */
class EditorNoticesReviewTest {
    @get:Rule val main = MainDispatcherRule()

    private val one = seed(snippet(2, name = "Token", keyword = "tok"), secureBody = "s3cret")
    private val two = seed(snippet(3, name = "Other", keyword = "oth"), secureBody = "0ther")

    private fun TestScope.harness() = EditorHarness(this).also { it.fakes.seed(listOf(one, two)) }

    private fun TestScope.revealed(h: EditorHarness, number: Int, store: ViewModelStore): EditorViewModel = h.editor(id(number), store).also {
        it.onReveal()
        advanceTimeBy(1)
        runCurrent()
    }

    /** Two snippets lose a secure edit; the user has read about one of them in its editor. */
    @Ignore("Open: the notice does not say which snippet, so reading one ends both")
    @Test
    fun aDroppedEditOfAnotherSnippetIsStillTold() {
        for (isOpenFirst in listOf(true, false)) runTest(main.dispatcher) {
            val h = harness()
            val stores = List(2) { ViewModelStore() }
            h.fakes.controls.bodyError = VaultError.WriteFailed
            var open: EditorViewModel? = null
            for (isOpen in listOf(isOpenFirst, !isOpenFirst)) {
                if (isOpen) {
                    open = revealed(h, 2, stores[0]).also { it.onSecureBodyChange("typed one") }
                } else {
                    revealed(h, 3, stores[1]).onSecureBodyChange("typed two")
                    stores[1].clear()
                    runCurrent()
                }
            }
            advanceTimeBy(5_000)
            h.vault.lock(VaultLockCause.Manual)
            advanceTimeBy(31 * 60_000)
            assertEquals(listOf(EditorNotice.SecureEditDropped), h.fakes.settings.editorNotices.value)
            open!!.onVisibilityChanged(true)
            val told = async { h.notices.next() }
            advanceTimeBy(60_000)
            assertTrue("open first $isOpenFirst: nobody said it for the snippet that is not open", told.isCompleted)
        }
    }

    @Test
    fun aHeldNoticeIsToldWhenItsEditorGoesUnread() = runTest {
        val h = harness()
        val open = revealed(h, 2, h.store)
        h.fakes.controls.bodyError = VaultError.WriteFailed
        open.onSecureBodyChange("typed one")
        h.vault.lock(VaultLockCause.Manual)
        advanceTimeBy(31 * 60_000)
        val told = async { h.notices.next() }
        runCurrent()
        assertTrue(!told.isCompleted)
        h.store.clear()
        runCurrent()
        assertEquals(EditorNotice.SecureEditDropped, told.await())
        h.notices.seen(EditorNotice.SecureEditDropped)
        runCurrent()
        assertEquals(emptyList<EditorNotice>(), h.fakes.settings.editorNotices.value)
    }
}
