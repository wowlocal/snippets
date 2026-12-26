package com.khm.snippets.android.nav

import androidx.compose.runtime.Composable
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.scene.OverlayScene
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SceneStrategyScope

/**
 * A route that draws a window of its own (`FullScreenDialogHost`): the screens below stay as they
 * are, behind the scrim on a large window (DESIGN.md §3.2).
 */
class OverlaySceneStrategy<T : Any> : SceneStrategy<T> {
    override fun SceneStrategyScope<T>.calculateScene(entries: List<NavEntry<T>>): Scene<T>? {
        val top = entries.lastOrNull()?.takeIf { it.metadata[KEY] == true } ?: return null
        val below = entries.dropLast(1)
        return if (below.isEmpty()) null else OverlayEntryScene(top, below)
    }

    companion object {
        private const val KEY = "snippets.overlay"

        fun overlay(): Map<String, Any> = mapOf(KEY to true)
    }
}

private data class OverlayEntryScene<T : Any>(private val entry: NavEntry<T>, private val below: List<NavEntry<T>>) : OverlayScene<T> {
    override val key: Any get() = "overlay" to entry.contentKey
    override val entries: List<NavEntry<T>> get() = listOf(entry)
    override val previousEntries: List<NavEntry<T>> get() = below
    override val overlaidEntries: List<NavEntry<T>> get() = below
    override val content: @Composable () -> Unit = { entry.Content() }
}
