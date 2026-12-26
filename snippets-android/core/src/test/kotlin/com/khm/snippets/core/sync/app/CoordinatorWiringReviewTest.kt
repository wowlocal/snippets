package com.khm.snippets.core.sync.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.junit.Ignore
import org.junit.Test
import kotlin.test.assertEquals

/** Written for the review of how the app drives the coordinator. */
class CoordinatorWiringReviewTest {

    /** The user saves a new token while something else has the coordinator for longer than its patience. */
    @Ignore("connectionsChanged gives up after ten seconds and says nothing")
    @Test fun aRenewedConnectionIsUsedAlsoWhenItWasSavedDuringAnotherChange() = phoneTest {
        val phone = phone { listOf(TestBackend(SyncProviderId.GIT, Cloud(), it), TestBackend(SyncProviderId.ICLOUD, Cloud(2), it)) }
        val git = phone.backends.first { it.id == SyncProviderId.GIT } as TestBackend
        val iCloud = phone.backends.first { it.id == SyncProviderId.ICLOUD } as TestBackend
        val app = phone.launch()
        app.sync.switchTo(SyncProviderId.GIT)
        app.assertSynced()
        val before = git.transport

        // A switch whose destination answers slowly, and refuses in the end.
        val answer = CompletableDeferred<Unit>()
        iCloud.beforeCall = { answer.await(); unreachable() }
        app.scope.launch { app.sync.switchTo(SyncProviderId.ICLOUD) }
        settle()
        app.scope.launch { app.sync.connectionsChanged() }
        wait(20.0)
        answer.complete(Unit)
        wait(60.0)
        assertEquals(SyncProviderId.GIT, app.selection.current.provider)
        assertEquals(false, git.transport === before, "sync goes on with the old credentials")
    }
}
