package com.khm.snippets.android.nav

import androidx.compose.runtime.Stable
import androidx.navigation3.runtime.NavKey

/** The pane role of each route; the same table drives scenes and back. */
fun paneRoleOf(key: NavKey): PaneRole? = when (key) {
    LibraryRoute, SettingsRoute -> PaneRole.List
    is EditorRoute -> PaneRole.Detail
    is SettingsDestination -> PaneRole.Detail
    else -> null
}

/**
 * Changes the back stack. The back stack is the single source of truth for where the user is:
 * the selected snippet of a two-pane window is the [EditorRoute] on top, so rotating or resizing
 * between one and two panes needs no translation.
 */
@Stable
class AppNavigator(private val backStack: MutableList<NavKey>) {
    /** The snippet shown in the editor, which in two panes is the selected row. */
    val selectedSnippetId: String? get() = (backStack.lastOrNull() as? EditorRoute)?.id

    val isInSettings: Boolean get() = SettingsRoute in backStack

    /** Nothing was opened from the library: also no snippet beside it. */
    val isAtLibrary: Boolean get() = backStack.lastOrNull() == LibraryRoute

    /** The library is on screen: alone, or beside the editor in two panes. */
    fun showsLibrary(isTwoPane: Boolean): Boolean = when (backStack.lastOrNull()) {
        LibraryRoute -> true
        is EditorRoute -> isTwoPane
        else -> false
    }

    /** Opens [id] in the editor. An editor already on top is replaced, never stacked. */
    fun openEditor(id: String, focusBody: Boolean = false) {
        val route = EditorRoute(id, focusBody)
        val top = backStack.lastOrNull()
        when {
            top is EditorRoute && top.id == id -> Unit
            top is EditorRoute -> backStack[backStack.lastIndex] = route
            else -> backStack.add(route)
        }
    }

    /** Back to the library, whatever is open; then [id] in the editor. For content from outside. */
    fun openFromOutside(id: String, focusBody: Boolean = false) {
        returnToLibrary()
        openEditor(id, focusBody)
    }

    fun returnToLibrary() {
        while (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
    }

    /** The iCloud screen, from wherever: with Settings and Sync below it, as if the user had gone there. */
    fun openICloud() {
        if (backStack.lastOrNull() == SettingsSyncICloudRoute) return
        returnToLibrary()
        listOf(SettingsRoute, SettingsSyncRoute, SettingsSyncICloudRoute).forEach(::navigate)
    }

    /** Leaves the editor of [id], if it is on top. */
    fun closeEditor(id: String) {
        val top = backStack.lastOrNull()
        if (top is EditorRoute && top.id == id) backStack.removeAt(backStack.lastIndex)
    }

    /** Removes [route] if it is still on top: a screen that closes itself may be late. */
    fun close(route: Route) {
        if (backStack.lastOrNull() == route) pop()
    }

    /** Back to [route] if it is below, else on to it. */
    fun closeTo(route: Route) {
        val index = backStack.lastIndexOf(route)
        if (index < 0) return navigate(route)
        while (backStack.size > index + 1) backStack.removeAt(backStack.lastIndex)
    }

    fun navigate(route: Route) {
        if (backStack.lastOrNull() != route) backStack.add(route)
    }

    /** Opens Settings with a pane preselected when two panes show (DESIGN.md §3.2). */
    fun openSettings(pane: SettingsDestination?, isTwoPane: Boolean) {
        navigate(SettingsRoute)
        val detail = pane ?: if (isTwoPane) SettingsSyncRoute else null
        if (detail != null && detail != SettingsRoute) navigate(detail)
    }

    /**
     * Shows a pane of Settings: pushed on a phone, in place of the current one in two panes, so
     * back never walks through the panes that were looked at.
     */
    fun openSettingsPane(pane: SettingsDestination, isTwoPane: Boolean) {
        if (isTwoPane) while (backStack.size > 1 && paneRoleOf(backStack.last()) == PaneRole.Detail) backStack.removeAt(backStack.lastIndex)
        navigate(pane)
    }

    /** The pane of Settings the detail pane shows, whatever is pushed inside it. */
    val settingsPane: SettingsDestination?
        get() {
            val list = backStack.lastIndexOf(SettingsRoute)
            return if (list < 0) null else backStack.getOrNull(list + 1) as? SettingsDestination
        }

    /** Something lies on the pane of Settings: back leaves that first. */
    val hasPushedSettings: Boolean
        get() = backStack.lastIndexOf(SettingsRoute).let { it >= 0 && backStack.size > it + 2 }

    /** Up in the Settings list: leaves Settings together with every pane of it. */
    fun leaveSettings() {
        val list = backStack.lastIndexOf(SettingsRoute)
        if (list > 0) while (backStack.size > list) backStack.removeAt(backStack.lastIndex)
    }

    /** Back and Up: the same decision as the system back button. */
    fun back(isTwoPane: Boolean) {
        repeat(BackPolicy.popCount(backStack.map(::paneRoleOf), isTwoPane)) { pop() }
    }

    /** Removes the top entry; the start destination always stays. */
    fun pop() {
        if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
    }
}
