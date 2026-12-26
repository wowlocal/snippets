package com.khm.snippets.core.sync.app

import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.store.saved
import com.khm.snippets.core.store.value
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.sync.transport.SyncRejection
import java.util.UUID
import kotlinx.coroutines.delay
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What the app relies on when it says "synced", and how often it asks the backend for that. */
class CoordinatorWiringTest {

    private fun PhoneTest.phoneWithGit(cloud: Cloud, name: String = "aaaaaaa1") = phone(name) { listOf(TestBackend(SyncProviderId.GIT, cloud, it)) }
    private val Phone.git get() = backends.single() as TestBackend

    /** The backend takes a part and puts off the rest. Nobody looks at the app, so nothing polls. */
    @Test fun aSwitchThatSentAPartIsFinishedOnTimeByItself() = phoneTest {
        val cloud = Cloud()
        val phone = phone { listOf(TestBackend(SyncProviderId.ICLOUD, Cloud(2), it), TestBackend(SyncProviderId.GIT, cloud, it)) }
        val app = phone.launch()
        app.sync.switchTo(SyncProviderId.ICLOUD)
        repeat(5) { app.add("snippet $it") }
        wait(10.0)
        cloud.memory.configure {
            acceptAtMostPerBatch = 2
            partialBatchRejection = SyncRejection.RateLimited(25.0)
        }
        val before = seconds
        assertEquals(SyncActionResult.NotSynced, app.sync.switchTo(SyncProviderId.GIT))
        assertEquals(2, cloud.bodies().size)
        val state = assertIs<SyncEngineState.Offline>(app.engineState)
        assertEquals(25.0, state.retryAfter - now(), 0.001)
        assertTrue(app.sync.hasUnfinishedProviderSwitch)
        assertFalse(app.sync.pushWaitingChange(), "whoever may try later should")

        wait(24.0 - (seconds - before))
        assertEquals(1, cloud.memory.submittedBatches.size, "not before its time")
        wait(1.5)
        assertEquals(4, cloud.bodies().size)
        assertTrue(app.sync.hasUnfinishedProviderSwitch)
        wait(25.0)
        app.assertSynced()
        assertEquals(5, cloud.bodies().size)
        assertFalse(app.sync.hasUnfinishedProviderSwitch)
        assertEquals(listOf(5, 3, 1), cloud.memory.submittedBatches.map { it.size })
    }

    @Test fun aKeyStoreThatDidNotAnswerIsAskedAgain() = phoneTest {
        val phone = phoneWithGit(Cloud())
        phone.launch().sync.switchTo(SyncProviderId.GIT)
        phone.git.before = { if (it == "open") throw SyncStartFailure(SyncStartIssue.KEY_UNREADABLE) }
        val app = phone.launch()
        app.add("typed before leaving")
        assertEquals(SyncRunState.CannotStart(SyncStartIssue.KEY_UNREADABLE), app.state)
        assertFalse(app.sync.pushWaitingChange())
        assertFalse(app.sync.checkForChanges())
        phone.git.before = {}
        wait(61.0)
        app.assertSynced()
        assertEquals(setOf("typed before leaving"), phone.git.cloud.bodies())
    }

    /** What opens a session begins with a round. Whoever asked for sync gets that one. */
    @Test fun turningSyncOnRunsOneRound() = phoneTest {
        val phone = phoneWithGit(Cloud())
        val app = phone.launch()
        suspend fun rounds(action: suspend () -> SyncActionResult): Int {
            assertEquals(SyncActionResult.Done, action())
            wait(5.0)
            return phone.git.transport.fetches
        }
        assertEquals(1, rounds { app.sync.switchTo(SyncProviderId.GIT) }, "the first time")
        app.sync.setEnabled(false)
        assertEquals(1, rounds { app.sync.switchTo(SyncProviderId.GIT) }, "the provider before")
        phone.git.before = { if (it == "open") throw SyncStartFailure(SyncStartIssue.TEMPORARY) }
        val next = phone.launch()
        phone.git.before = {}
        assertEquals(1, rounds { next.sync.syncByHand() }, "one that could not start")
        next.sync.connectionsChanged()
        wait(5.0)
        assertEquals(1, phone.git.transport.fetches, "a new connection")
    }

    @Test fun aLaunchInFrontOfTheUserRunsOneRound() = phoneTest {
        val phone = phoneWithGit(Cloud())
        phone.launch().sync.switchTo(SyncProviderId.GIT)
        val app = phone.launch(starts = false)
        app.sync.start(isForeground = true)
        app.sync.setForeground(true)
        wait(5.0)
        app.assertSynced()
        assertEquals(1, phone.git.transport.fetches)
        // It polls all the same, and one that was started for work only does when it comes to the front.
        wait(phone.git.transport.pollInterval)
        assertEquals(2, phone.git.transport.fetches)
        phone.git.beforeCall = { if (it == "fetch") delay(1_000) }
        val atWork = phone.launch()
        atWork.sync.setForeground(true)
        wait(5.0)
        assertEquals(1, phone.git.transport.fetches, "the round of the start is at work")
    }

    /** Fetching a snippet turns off the older one with its keyword. Nobody typed that, so nothing else would send it. */
    @Test fun aKeywordTurnedOffByWhatWasFetchedIsSentBeforeItIsSynced() = phoneTest {
        val cloud = Cloud()
        suspend fun Phone.App.write(id: UUID, body: String) {
            store.importSnippets(listOf(Snippet(id, body, ";k", body, createdAt = now(), updatedAt = now()))).value()
            store.saved()
        }
        val first = phoneWithGit(cloud).launch()
        val second = phoneWithGit(cloud, "bbbbbbb2").launch()
        first.sync.switchTo(SyncProviderId.GIT)
        second.sync.switchTo(SyncProviderId.GIT)
        val older = UUID.randomUUID()
        first.write(older, "older")
        wait(5.0)
        second.write(UUID.randomUUID(), "newer")
        second.sync.syncByHand()
        first.sync.syncByHand()
        first.assertSynced()
        val shown = first.store.state.value.ordinary.associate { it.content to it.isEnabled }
        assertEquals(mapOf("older" to false, "newer" to true), shown)
        assertEquals(shown, cloud.held().values.associate { String(it.fields!!.content, Charsets.UTF_8) to it.fields!!.isEnabled })
    }
}
