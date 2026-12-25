package com.khm.snippets.android.app

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.SAVED_STATE_REGISTRY_OWNER_KEY
import androidx.lifecycle.SavedStateViewModelFactory
import androidx.lifecycle.VIEW_MODEL_STORE_OWNER_KEY
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.enableSavedStateHandles
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner

/**
 * What an activity is to ViewModels after process death: a new store, and the saved state of the
 * old one. `StateRestorationTester` restores the composition; this restores its ViewModels.
 */
@Composable
internal fun RestorableOwner(content: @Composable () -> Unit) {
    val saveable = checkNotNull(LocalSaveableStateRegistry.current)
    val owner = remember { Owner(saveable.consumeRestored(KEY) as Bundle?) }
    DisposableEffect(saveable, owner) {
        val entry = saveable.registerProvider(KEY, owner::save)
        onDispose { entry.unregister() }
    }
    CompositionLocalProvider(LocalViewModelStoreOwner provides owner, content = content)
}

private const val KEY = "restorable-owner"

private class Owner(restored: Bundle?) : ViewModelStoreOwner, SavedStateRegistryOwner, HasDefaultViewModelProviderFactory {
    private val registry = LifecycleRegistry.createUnsafe(this)
    private val controller = SavedStateRegistryController.create(this)

    override val viewModelStore = ViewModelStore()
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry
    override val defaultViewModelProviderFactory: ViewModelProvider.Factory = SavedStateViewModelFactory(null, this)
    override val defaultViewModelCreationExtras: CreationExtras
        get() = MutableCreationExtras().apply {
            set(SAVED_STATE_REGISTRY_OWNER_KEY, this@Owner)
            set(VIEW_MODEL_STORE_OWNER_KEY, this@Owner)
        }

    init {
        controller.performAttach()
        enableSavedStateHandles()
        controller.performRestore(restored)
        registry.currentState = Lifecycle.State.RESUMED
    }

    fun save(): Bundle = Bundle().also(controller::performSave)
}
