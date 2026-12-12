/*
 * SPDX-FileCopyrightText: 2014 Albert Vaca Cintora <albertvaka@gmail.com>
 * SPDX-FileCopyrightText: 2021 Ilmaz Gumerov <ilmaz1309@gmail.com>
 * SPDX-FileCopyrightText: 2026 romanornr
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.clipboard

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.content.getSystemService
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect.plugins.Plugin
import org.kde.kdeconnect_tp.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal class ClipboardLogReader(
    private val context: Context,
    private val lifecycle: Lifecycle = ProcessLifecycleOwner.get().lifecycle,
    private val isTopApp: () -> Boolean = ::processIsTopApp,
    private val clipboardEnabled: () -> Boolean = ::clipboardEnabledOnPairedDevice,
    private val startProcess: (List<String>) -> Process = { ProcessBuilder(it).redirectErrorStream(true).start() },
    private val runInBackground: (Runnable) -> Unit = ThreadHelper::runOnNewThread,
) : DefaultLifecycleObserver {
    private val needsConsent = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    private val main = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("permission_prefs", Context.MODE_PRIVATE)
    private var reader: Reader? = null

    init {
        lifecycle.addObserver(this)
        if (needsConsent) {
            // SystemUI sends this protected broadcast from a different UID.
            ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (reader == null && !prefs.getBoolean(UNANSWERED, false) && enabled()) {
                        context.startActivity(ClipboardFloatingActivity.getLogAccessIntent(context))
                    }
                }
            }, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_EXPORTED)
        } else {
            ensureRunning()
        }
    }

    private fun enabled() = ClipboardPlugin.canSyncAutomatically(context) && clipboardEnabled()
    private fun resumed() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    override fun onResume(owner: LifecycleOwner) = ensureRunning()

    override fun onPause(owner: LifecycleOwner) {
        reader?.probe()
    }

    fun ensureRunning() {
        if (reader != null || !enabled()) return
        if (needsConsent && (!resumed() || !isTopApp())) return
        val next = Reader()
        reader = next
        runInBackground(next)
    }

    private enum class State { WAITING_FOR_CONSENT, UNVERIFIED, PROBING, VERIFIED }

    // The worker posts the process, its lines and its exit in order.
    // Only the main thread can stop it, so a timeout always has a process to destroy.
    private inner class Reader : Runnable {
        private var state = if (needsConsent) State.WAITING_FOR_CONSENT else State.VERIFIED
        private var process: Process? = null
        private var probesLeft = 2

        override fun run() {
            var skipped = false
            try {
                val command = command()
                // The user may have locked the phone while the worker was queued.
                skipped = !enabled() || (needsConsent && !isTopApp())
                if (skipped) return

                val child = startProcess(command)
                post {
                    process = child
                    if (needsConsent) {
                        // Android never reports the answer, so only a system denial re-enables unlock prompts.
                        prefs.edit { putBoolean(UNANSWERED, true) }
                        mark()
                    }
                }
                child.inputStream.bufferedReader().forEachLine { line ->
                    when {
                        line.contains("Denying clipboard access to ${BuildConfig.APPLICATION_ID},") -> post { denied() }
                        line.contains(MARKER) -> post { answered() }
                    }
                }
                post { Log.w(TAG, "Clipboard log reader ended") }
            } catch (e: Exception) {
                post { Log.w(TAG, "Clipboard log reader failed", e) }
            } finally {
                post { stop(retry = skipped) }
            }
        }

        // A timed-out process can still have lines and an exit notification in the queue.
        private fun post(delay: Long = 0, action: () -> Unit) {
            main.postDelayed({ if (reader === this) action() }, delay)
        }

        private fun stop(retry: Boolean = false) {
            reader = null
            process?.destroy()
            if (retry) ensureRunning()
        }

        // A pending reader gets nothing.
        // Even a declined reader gets our own lines once Android decides.
        // Repeat in case logd prunes the marker while the dialog is open.
        private fun mark(remaining: Int = 45) {
            if (state != State.WAITING_FOR_CONSENT) return
            if (remaining == 0) {
                Log.w(TAG, "Clipboard log reader delivered nothing")
                return stop()
            }
            Log.i(MARKER, "Waiting for log access")
            post(10_000) { mark(remaining - 1) }
        }

        private fun answered() {
            if (state != State.WAITING_FOR_CONSENT) return
            state = State.UNVERIFIED
            // Let any copy already queued behind the marker through before sending the probe.
            post { probe() }
        }

        // An unfocused read makes Android log a denial that only a working reader can see.
        fun probe() {
            if (state != State.UNVERIFIED || resumed()) return
            try {
                if (context.getSystemService<ClipboardManager>()!!.primaryClip != null) return
            } catch (_: Exception) {
                return
            }
            state = State.PROBING
            post(2_000) {
                if (state != State.PROBING) return@post
                // Replacing a working reader can cost another dialog, so tolerate one missed denial.
                if (--probesLeft == 0) {
                    Log.w(TAG, "Clipboard log reader missed both probes")
                    return@post stop(retry = true)
                }
                state = State.UNVERIFIED
                post { probe() }
            }
        }

        private fun denied() {
            // A concurrent copy produces a second denial, so suppress just the probe's own read.
            val probeReply = state == State.PROBING
            if (state != State.VERIFIED) {
                state = State.VERIFIED
                prefs.edit { putBoolean(UNANSWERED, false) }
            }
            if (!probeReply) context.startActivity(ClipboardFloatingActivity.getIntent(context, false))
        }
    }

    private fun command(): List<String> = buildList {
        val since = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val filter = if (Build.VERSION.SDK_INT > Build.VERSION_CODES.VANILLA_ICE_CREAM) "E ClipboardService" else "ClipboardService:E"
        addAll(listOf("logcat", "-T", since, filter))
        if (needsConsent) add("$MARKER:I")
        add("*:S")
    }

    companion object {
        private const val TAG = "ClipboardListener"
        private const val MARKER = "ClipboardLogReader"
        private const val UNANSWERED = "clipboard_log_access_unanswered"

        // A disconnected device loses its clipboard observer but keeps its plugin setting.
        private fun clipboardEnabledOnPairedDevice(): Boolean {
            val key = Plugin.getPluginKey(ClipboardPlugin::class.java)
            return KdeConnect.getInstance().devices.values.any { it.isPaired && it.isPluginEnabled(key) }
        }

        // A resumed activity behind the lock screen has TOP_SLEEPING importance.
        private fun processIsTopApp(): Boolean {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            return info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }
    }
}
