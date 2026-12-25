package com.khm.snippets.android.platform

import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The activity a system prompt can attach to: the resumed one. Every activity that can start an
 * authenticated action calls [follow] in `onCreate`. Main thread only.
 */
class ResumedActivity {
    private val holder = MutableStateFlow<FragmentActivity?>(null)

    val current: StateFlow<FragmentActivity?> = holder.asStateFlow()

    fun follow(activity: FragmentActivity) {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                holder.value = activity
            }

            override fun onPause(owner: LifecycleOwner) {
                holder.compareAndSet(activity, null)
            }
        })
    }
}
