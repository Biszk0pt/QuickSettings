package com.example.system

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import com.example.data.PanelPreferences
import com.example.model.CommandExecutionMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Switches the stock SystemUI shade OFF while the custom panel is active, the same way SuperShade
 * does it: `cmd statusbar send-disable-flag statusbar-expansion`, run through Shizuku or root.
 *
 * Why: without this the app can only react AFTER the stock shade has started opening (it waits for
 * an accessibility event, then collapses it). That is a race: sometimes the stock shade stays,
 * sometimes it flashes and disappears. With expansion disabled at the system level the stock shade
 * simply never opens, so there is nothing to race against.
 *
 * Behaviour:
 *  - Active only while a panel service is running, "override system QS" and the "block system
 *    shade" preference are on, and Shizuku or root is available. Otherwise the old
 *    detect-and-collapse logic remains the (only) mechanism.
 *  - Released while the keyguard is showing, so notifications can still be pulled down on the
 *    lock screen (the custom panel does not run there).
 *  - Released when the last panel service stops or the user turns the option off.
 *
 * The flag lives inside system_server. If the process is killed without a clean shutdown it can
 * stay set until reboot or `cmd statusbar send-disable-flag none` (also: turn the option off).
 */
object SystemShadeBlocker {
    private const val TAG = "SystemShadeBlocker"
    private const val CMD_BLOCK = "cmd statusbar send-disable-flag statusbar-expansion"
    private const val CMD_CLEAR = "cmd statusbar send-disable-flag none"
    private const val REASSERT_MIN_INTERVAL_MS = 3_000L
    private const val STATE_SETTLE_DELAY_MS = 400L
    private const val RELEASE_ON_DESTROY_TIMEOUT_MS = 2_000L

    private enum class Executor { SHIZUKU, ROOT }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val engines = ConcurrentHashMap<Any, PrivilegeEngine>()
    private val ownerJobs = ConcurrentHashMap<Any, Job>()

    @Volatile private var appContext: Context? = null
    @Volatile private var receiverRegistered = false
    @Volatile private var blockedByUs = false
    @Volatile private var lastReassertMs = 0L
    @Volatile private var prefWatcher: Job? = null

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // Keyguard state settles a moment after these broadcasts.
            scope.launch {
                delay(STATE_SETTLE_DELAY_MS)
                applyDesiredState()
            }
        }
    }

    /** A panel service (accessibility or overlay) started. */
    fun attach(owner: Any, context: Context, engine: PrivilegeEngine) {
        val ctx = context.applicationContext
        appContext = ctx
        engines[owner] = engine
        registerReceiverIfNeeded(ctx)
        startPrefWatcherIfNeeded()

        ownerJobs.remove(owner)?.cancel()
        ownerJobs[owner] = scope.launch {
            // Re-evaluate when Shizuku / root becomes available (or goes away) later on.
            combine(engine.isShizukuAvailable, engine.isRootAvailable) { shizuku, root -> shizuku || root }
                .collect { applyDesiredState() }
        }
    }

    /** A panel service stopped. When the last one goes, the stock shade is handed back synchronously. */
    fun detach(owner: Any) {
        ownerJobs.remove(owner)?.cancel()
        val engine = engines[owner]
        val wasLast: Boolean
        synchronized(this) {
            engines.remove(owner)
            wasLast = engines.isEmpty()
        }
        if (wasLast) {
            unregisterReceiver()
            prefWatcher?.cancel()
            prefWatcher = null
            if (blockedByUs && engine != null) {
                releaseBlocking(engine)
            }
        } else {
            scope.launch { applyDesiredState() }
        }
    }

    /** Re-evaluate now (e.g. after a privilege change). */
    fun refresh() {
        scope.launch { applyDesiredState() }
    }

    /**
     * Called when a stock shade was seen opening although we should be blocking it (something else
     * cleared the flag). Re-applies the block, rate limited.
     */
    fun reassertIfExpected() {
        if (!blockedByUs) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastReassertMs < REASSERT_MIN_INTERVAL_MS) return
        lastReassertMs = now
        scope.launch {
            mutex.withLock {
                val engine = engines.values.firstOrNull() ?: return@withLock
                val executor = resolveExecutor(engine) ?: return@withLock
                runShellCommand(engine, executor, CMD_BLOCK)
            }
        }
    }

    private fun startPrefWatcherIfNeeded() {
        if (prefWatcher?.isActive == true) return
        prefWatcher = scope.launch {
            var previouslyWanted: Boolean? = null
            combine(PanelPreferences.overrideSystemQs, PanelPreferences.blockSystemShade) { override, block ->
                override && block
            }.collect { wanted ->
                // Turning the feature off must always hand the shade back, even if this process
                // did not set the flag itself (e.g. it was started before an earlier crash).
                val forceClear = previouslyWanted == true && !wanted
                previouslyWanted = wanted
                applyDesiredState(forceClear)
            }
        }
    }

    private suspend fun applyDesiredState(forceClear: Boolean = false) {
        mutex.withLock {
            val ctx = appContext ?: return@withLock
            val engine = engines.values.firstOrNull() ?: return@withLock

            val featureOn = PanelPreferences.overrideSystemQs.value && PanelPreferences.blockSystemShade.value
            val want = featureOn && engines.isNotEmpty() && !isKeyguardShowing(ctx)
            val executor = resolveExecutor(engine)

            when {
                want && executor != null -> {
                    if (!blockedByUs && runShellCommand(engine, executor, CMD_BLOCK)) {
                        blockedByUs = true
                    }
                }
                (blockedByUs || forceClear) && executor != null -> {
                    if (runShellCommand(engine, executor, CMD_CLEAR)) {
                        blockedByUs = false
                    }
                }
            }
        }
    }

    private fun releaseBlocking(engine: PrivilegeEngine) {
        try {
            runBlocking {
                withTimeoutOrNull(RELEASE_ON_DESTROY_TIMEOUT_MS) {
                    mutex.withLock {
                        val executor = resolveExecutor(engine)
                        if (executor != null && runShellCommand(engine, executor, CMD_CLEAR)) {
                            blockedByUs = false
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Releasing system shade on shutdown failed: ${e.message}")
        }
    }

    private fun resolveExecutor(engine: PrivilegeEngine): Executor? = when {
        engine.isShizukuGranted() -> Executor.SHIZUKU
        engine.isRootGranted() -> Executor.ROOT
        else -> null
    }

    private suspend fun runShellCommand(engine: PrivilegeEngine, executor: Executor, command: String): Boolean {
        val ok = try {
            when (executor) {
                Executor.SHIZUKU -> engine.executeShizukuShell(command).first
                Executor.ROOT -> engine.executeCommandWithMode(command, CommandExecutionMode.ROOT)
            }
        } catch (e: Exception) {
            Log.w(TAG, "'$command' via $executor threw: ${e.message}")
            false
        }
        Log.i(TAG, "'$command' via $executor -> ${if (ok) "ok" else "FAILED"}")
        return ok
    }

    private fun isKeyguardShowing(ctx: Context): Boolean {
        return try {
            (ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
        } catch (_: Exception) {
            false
        }
    }

    private fun registerReceiverIfNeeded(ctx: Context) {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            androidx.core.content.ContextCompat.registerReceiver(
                ctx,
                stateReceiver,
                filter,
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )
            receiverRegistered = true
        } catch (e: Throwable) {
            Log.w(TAG, "Could not register screen-state receiver: ${e.message}")
        }
    }

    private fun unregisterReceiver() {
        if (!receiverRegistered) return
        receiverRegistered = false
        try {
            appContext?.unregisterReceiver(stateReceiver)
        } catch (_: Throwable) {
        }
    }
}
