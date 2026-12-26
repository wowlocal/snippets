package com.khm.snippets.core.sync.app

import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.store.SnippetChanges
import com.khm.snippets.core.store.StoreResult
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The same text typed on two phones for a snippet that became secure: the copies have the same id. */
class TypedCopiesOnTwoPhonesTest {
    private class Setting(val test: PhoneTest, val mine: Phone.App, val theirs: Phone.App, val id: UUID, val base: Snippet) {
        /** @param isOpen the vault takes the copy; else it is an ordinary one. */
        suspend fun type(app: Phone.App, isOpen: Boolean) {
            val result = app.store.update(id, SnippetChanges(content = "typed"), base) { source, typed ->
                if (isOpen) app.vault.addTypedCopy(source, typed) { copy -> app.store.state.value.ordinary.any { it.id == copy } }
                isOpen
            }
            assertIs<StoreResult.Success<*>>(result)
        }

        fun copyOn(app: Phone.App): UUID =
            app.store.state.value.let { it.ordinary + it.secureShells }.single { it.id != id }.id

        suspend fun sync() = repeat(3) {
            for (app in listOf(mine, theirs)) assertEquals(SyncActionResult.Done, app.sync.syncByHand(), "${app.state}")
            test.wait(1.0)
        }

        fun assertBoth(expected: Set<String>, copies: Int, label: String) {
            assertEquals(expected, mine.bodies, label)
            assertEquals(expected, theirs.bodies, label)
            for (app in listOf(mine, theirs)) assertEquals(copies, app.store.state.value.let { it.ordinary.size + it.secureShells.size } - 1, label)
        }
    }

    private fun twoPhones(block: suspend Setting.(isOpen: Boolean, label: String) -> Unit) {
        for (isOpen in listOf(false, true)) phoneTest {
            val cloud = Cloud()
            fun phone(name: String) = phone(name, TestVault.SHARED) { listOf(TestBackend(SyncProviderId.GIT, cloud, it)) }
            val mine = phone("aaaaaaa1").launch()
            val theirs = phone("bbbbbbb2").launch()
            val id = mine.add("seen")
            val base = mine.store.state.value.ordinary.single { it.id == id }
            mine.move(id, isSecure = true)
            for (app in listOf(mine, theirs)) assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.GIT))
            Setting(this, mine, theirs, id, base).apply {
                sync()
                block(isOpen, if (isOpen) "vault open" else "vault locked")
            }
        }
    }

    @Test fun bothTypeTheSame() = twoPhones { isOpen, label ->
        type(mine, isOpen)
        type(theirs, isOpen)
        assertEquals(copyOn(mine), copyOn(theirs))
        sync()
        assertBoth(setOf("seen", "typed"), copies = 1, label)
    }

    @Test fun oneEditsItsCopyBeforeTheOtherArrives() = twoPhones { isOpen, label ->
        type(mine, isOpen)
        mine.edit(copyOn(mine), "edited")
        type(theirs, isOpen)
        sync()
        assertBoth(setOf("seen", "edited", "typed"), copies = 2, label)
    }

    @Test fun theCopyArrivedEditedAndTheSameTextIsTypedAgain() = twoPhones { isOpen, label ->
        type(mine, isOpen)
        sync()
        mine.edit(copyOn(mine), "edited")
        sync()
        type(theirs, isOpen)
        type(theirs, isOpen)
        sync()
        assertBoth(setOf("seen", "edited", "typed"), copies = 2, label)
    }

    @Test fun theCopyWasDeletedThereAndTheSameTextIsTypedAgain() = twoPhones { isOpen, label ->
        type(mine, isOpen)
        sync()
        mine.delete(copyOn(mine))
        sync()
        assertBoth(setOf("seen"), copies = 0, label)
        test.wait(5.0)
        type(theirs, isOpen)
        sync()
        assertBoth(setOf("seen", "typed"), copies = 1, label)
    }

    /** The copy is in the vault now, unread: the text comes once more beside it, and is never lost. */
    @Test fun theCopyBecameSecureAndTheSameTextIsTypedAgain() = twoPhones { isOpen, label ->
        type(mine, isOpen = false)
        sync()
        mine.move(copyOn(mine), isSecure = true)
        sync()
        type(theirs, isOpen)
        sync()
        assertBoth(setOf("seen", "typed"), copies = 2, label)
    }
}
