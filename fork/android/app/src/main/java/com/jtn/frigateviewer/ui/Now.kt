package com.jtn.frigateviewer.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow

/** Where [ProvideTickingNow] reads the time, in epoch milliseconds; tests provide their own. */
internal val LocalClock = staticCompositionLocalOf<() -> Long> { System::currentTimeMillis }

/**
 * The time now, in epoch milliseconds, for relative times such as "4m ago". Under
 * [ProvideTickingNow] it moves on each minute, so those times stay true while they show.
 */
val LocalNow = compositionLocalOf { System.currentTimeMillis() }

/** Provides a [LocalNow] that moves on at each minute while the app is on screen, and at once on return. */
@Composable
fun ProvideTickingNow(content: @Composable () -> Unit) {
    val clock = LocalClock.current
    var now by remember { mutableLongStateOf(clock()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, clock) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = clock()
                delay(MINUTE_MS - now % MINUTE_MS)
            }
        }
    }
    CompositionLocalProvider(LocalNow provides now, content = content)
}

private const val MINUTE_MS = 60_000L

/** Android broadcasts this when its wall clock changes, including an automatic time correction. */
internal fun Context.timeChanges() = callbackFlow {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_TIME_CHANGED) trySend(Unit)
        }
    }
    ContextCompat.registerReceiver(
        this@timeChanges,
        receiver,
        IntentFilter(Intent.ACTION_TIME_CHANGED),
        ContextCompat.RECEIVER_NOT_EXPORTED,
    )
    awaitClose { unregisterReceiver(receiver) }
}
