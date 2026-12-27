package com.khm.snippets.android.nav

import androidx.navigation3.runtime.NavKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppNavigatorTest {
    private val stack = mutableListOf<NavKey>(LibraryRoute)
    private val navigator = AppNavigator(stack)

    @Test
    fun anEditorOnTopIsReplacedNotStacked() {
        navigator.openEditor("a", focusBody = true)
        navigator.openEditor("b")
        assertEquals(listOf(LibraryRoute, EditorRoute("b")), stack)
        assertEquals("b", navigator.selectedSnippetId)
        navigator.openEditor("b", focusBody = true)
        assertEquals(listOf(LibraryRoute, EditorRoute("b")), stack)
    }

    @Test
    fun closeEditorOnlyClosesThatEditor() {
        navigator.openEditor("a")
        navigator.closeEditor("b")
        assertEquals(2, stack.size)
        navigator.closeEditor("a")
        assertEquals(listOf<NavKey>(LibraryRoute), stack)
        assertNull(navigator.selectedSnippetId)
    }

    @Test
    fun settingsPreselectSyncInTwoPanes() {
        navigator.openSettings(pane = null, isTwoPane = true)
        assertEquals(listOf(LibraryRoute, SettingsRoute, SettingsSyncRoute), stack)
    }

    @Test
    fun settingsOnAPhoneOpenTheListOrTheGivenPane() {
        navigator.openSettings(pane = null, isTwoPane = false)
        assertEquals(listOf<NavKey>(LibraryRoute, SettingsRoute), stack)
        navigator.openSettings(pane = SettingsSecureRoute, isTwoPane = false)
        assertEquals(listOf(LibraryRoute, SettingsRoute, SettingsSecureRoute), stack)
    }

    @Test
    fun backFollowsThePolicyAndKeepsTheStart() {
        navigator.openEditor("a")
        navigator.back(isTwoPane = false)
        assertEquals(listOf<NavKey>(LibraryRoute), stack)
        navigator.back(isTwoPane = false)
        assertEquals(listOf<NavKey>(LibraryRoute), stack)
    }

    @Test
    fun twoPaneBackFromSettingsReturnsToTheLibraryWithItsSelection() {
        navigator.openEditor("a")
        navigator.openSettings(pane = null, isTwoPane = true)
        navigator.back(isTwoPane = true)
        assertEquals(listOf(LibraryRoute, EditorRoute("a")), stack)
    }

    @Test
    fun aPaneReplacesTheOldOneInTwoPanesAndStacksOnAPhone() {
        navigator.openSettings(pane = null, isTwoPane = true)
        navigator.navigate(SettingsSyncGitRoute)
        assertEquals(SettingsSyncRoute, navigator.settingsPane)
        navigator.openSettingsPane(SettingsSecureRoute, isTwoPane = true)
        assertEquals(listOf(LibraryRoute, SettingsRoute, SettingsSecureRoute), stack)
        navigator.openSettingsPane(SettingsSyncRoute, isTwoPane = false)
        assertEquals(listOf(LibraryRoute, SettingsRoute, SettingsSecureRoute, SettingsSyncRoute), stack)
        navigator.leaveSettings()
        assertEquals(listOf<NavKey>(LibraryRoute), stack)
    }

    @Test
    fun onlyWhatLiesOnAPaneOfSettingsIsPushed() {
        val navigator = AppNavigator(mutableListOf(LibraryRoute))
        assertFalse(navigator.hasPushedSettings)
        navigator.openSettings(null, isTwoPane = true)
        assertFalse(navigator.hasPushedSettings)
        navigator.navigate(SettingsSyncGitRoute)
        assertTrue(navigator.hasPushedSettings)
        navigator.back(isTwoPane = true)
        assertFalse(navigator.hasPushedSettings)
    }

    @Test
    fun contentFromOutsideOpensOverTheLibraryWhateverWasOpen() {
        navigator.openSettings(pane = SettingsSecureRoute, isTwoPane = false)
        navigator.openFromOutside("a")
        assertEquals(listOf(LibraryRoute, EditorRoute("a")), stack)
    }

    @Test
    fun navigateDoesNotDuplicateTheTop() {
        navigator.navigate(SyncReviewRoute)
        navigator.navigate(SyncReviewRoute)
        assertEquals(listOf(LibraryRoute, SyncReviewRoute), stack)
    }

    @Test
    fun routeNamesAreTheDesignNames() {
        assertEquals("editor/x", EditorRoute("x").routeName)
        assertEquals("settings/sync/git", SettingsSyncGitRoute.routeName)
        assertEquals("sync/review", SyncReviewRoute.routeName)
    }

    /** Where the library is not shown, the app itself handles the shortcuts that work everywhere. */
    @Test
    fun theLibraryShowsAloneOrBesideTheEditor() {
        val stack = mutableListOf<NavKey>(LibraryRoute)
        val navigator = AppNavigator(stack)
        assertEquals(listOf(true, true), listOf(false, true).map(navigator::showsLibrary))
        navigator.openEditor("a")
        assertEquals(listOf(false, true), listOf(false, true).map(navigator::showsLibrary))
        navigator.openSettings(null, isTwoPane = true)
        assertEquals(listOf(false, false), listOf(false, true).map(navigator::showsLibrary))
        assertEquals(true, navigator.isInSettings)
    }
}
