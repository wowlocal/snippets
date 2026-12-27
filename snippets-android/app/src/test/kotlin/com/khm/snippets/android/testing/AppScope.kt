package com.khm.snippets.android.testing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope

/**
 * The scope of the process in a test. Not `backgroundScope`: `advanceUntilIdle` does not wait for
 * what only that one does.
 */
fun TestScope.appScope(): CoroutineScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
