package com.khm.snippets.android.ui.components

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.android.ui.model.SecurePanelState
import com.khm.snippets.android.ui.theme.SnippetsTheme
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The lock comes when the app has left the screen. The field, which holds the body and its undo history, must not wait
 * for the next time somebody looks. Without a compose rule: that would recompose with a clock of its own.
 */
@RunWith(AndroidJUnit4::class)
class SecureBodyBehindTheAppTest {
    private var state by mutableStateOf<SecurePanelState>(SecurePanelState.Revealed("fictional"))

    @Test
    fun theFieldGoesWhileTheAppIsInTheBackground() {
        val shown = CountDownLatch(1)
        val gone = CountDownLatch(1)
        val probe = Modifier.composed {
            DisposableEffect(Unit) {
                shown.countDown()
                onDispose { gone.countDown() }
            }
            Modifier
        }
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { SnippetsTheme { SecureBodyPanel(state = state, onReveal = {}, onLock = {}, onBodyChange = {}, bodyModifier = probe) } }
            }
            assertTrue(shown.await(5, TimeUnit.SECONDS))
            scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue("being stopped alone does not end it", gone.count == 1L)
            scenario.onActivity { state = SecurePanelState.Locked() }
            assertTrue(gone.await(5, TimeUnit.SECONDS))
        }
    }
}
