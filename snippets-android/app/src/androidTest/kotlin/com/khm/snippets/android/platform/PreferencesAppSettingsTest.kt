package com.khm.snippets.android.platform

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.data.EditorNotice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** What has to be there in the next run. */
@RunWith(AndroidJUnit4::class)
class PreferencesAppSettingsTest {
    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = CoroutineScope(Job() + Dispatchers.Default)

    /** The app's own settings stay as they are. */
    private val context = object : ContextWrapper(target) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = target.getSharedPreferences(FILE, mode)
    }

    @After
    fun tearDown() {
        scope.cancel()
        target.deleteSharedPreferences(FILE)
    }

    private suspend fun open() = PreferencesAppSettings(context, scope, Dispatchers.IO).also { settings -> settings.isLoaded.first { it } }

    @Test
    fun whatNobodySawIsThereInTheNextRun() = runBlocking {
        val copy = EditorNotice.KeptAsOrdinary(UUID(1, 2))
        with(open()) {
            addEditorNotice(copy)
            addEditorNotice(EditorNotice.SecureEditDropped)
            addEditorNotice(copy)
        }
        with(open()) {
            assertEquals(listOf(copy, EditorNotice.SecureEditDropped), editorNotices.value)
            removeEditorNotice(copy)
        }
        with(open()) {
            assertEquals(listOf(EditorNotice.SecureEditDropped), editorNotices.value)
            removeEditorNotice(EditorNotice.SecureEditDropped)
        }
        assertEquals(emptyList<EditorNotice>(), open().editorNotices.value)
        assertEquals(emptyMap<String, Any>(), target.getSharedPreferences(FILE, Context.MODE_PRIVATE).all)
    }

    @Test
    fun aNoticeThisVersionDoesNotKnowIsLeftOut() = runBlocking {
        target.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString("editor.unseen-notices", "later,ordinary-copy:x,secure-edit-dropped").commit()
        assertEquals(listOf(EditorNotice.SecureEditDropped), open().editorNotices.value)
    }

    private companion object {
        const val FILE = "settings-test"
    }
}
