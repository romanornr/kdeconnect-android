/*
 * SPDX-FileCopyrightText: 2014 Albert Vaca Cintora <albertvaka@gmail.com>
 * SPDX-FileCopyrightText: 2021 Ilmaz Gumerov <ilmaz1309@gmail.com>
 * SPDX-FileCopyrightText: 2026 romanornr
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.clipboard

import android.Manifest
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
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
import org.kde.kdeconnect.plugins.Plugin

// Since Android 13, reading other apps' log lines needs the user's consent, asked for by Android itself.
internal fun needsLogConsent() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

/**
 * Notices clipboard changes made while the app is in the background, on Android 10 and later.
 * Android denies a background app the clipboard but logs the denial. A logcat reader that sees it
 * opens [ClipboardFloatingActivity], which may read the clipboard.
 *
 * Since Android 13 the user must consent to the reader, which Android asks only while the app is the top app.
 * The answer is never reported. A declined reader keeps running but sees only the app's own lines. So a run
 * counts as working only once it shows a line from Android: a real denial, or the one its probe causes after
 * a marker line the app writes itself has arrived.
 *
 * Main thread only. Logcat itself runs in [LogcatProcess].
 */
internal class ClipboardLogReader(
    context: Context,
    private val lifecycle: Lifecycle = ProcessLifecycleOwner.get().lifecycle,
    private val isTopApp: () -> Boolean = ::processIsTopApp,
    private val isClipboardEnabled: () -> Boolean = ::clipboardEnabledOnPairedDevice,
    private val startLogcat: ((LogcatProcess.Event) -> Unit) -> LogcatProcess = { onEvent ->
        LogcatProcess(onEvent, canStart = { !needsLogConsent() || isTopApp() }).apply { start() }
    },
) {
    private val context = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val clipboard = context.getSystemService<ClipboardManager>()!!
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var run: Run? = null

    // Android never reports the answer, so only a verified reader re-enables unlock prompts.
    private var suppressUnlockPrompt: Boolean
        get() = prefs.getBoolean(KEY_SUPPRESS_UNLOCK_PROMPT, false)
        set(value) = prefs.edit { putBoolean(KEY_SUPPRESS_UNLOCK_PROMPT, value) }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) = ensureRunning()
            override fun onPause(owner: LifecycleOwner) {
                run?.probe()
            }
        })
        if (needsLogConsent()) {
            // Exported because SystemUI sends this broadcast under its own UID, which a
            // non-exported receiver would not hear. Only the system may send it.
            ContextCompat.registerReceiver(this.context, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = requestLogAccessIfNeeded()
            }, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_EXPORTED)
        }
        ensureRunning()
    }

    // Starts a reader unless one exists or none can start now. Main thread only. Safe to repeat.
    fun ensureRunning() {
        // Android asks for consent only while the app is the top app. Otherwise it declines without a word,
        // and the reader is blind until it is replaced.
        // Foreground importance alone also covers a process bound by the top app, so the app must be resumed too.
        if (needsLogConsent() && (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !isTopApp())) return
        if (!canSyncAutomatically(context) || !isClipboardEnabled()) return
        run?.let { return it.deferStart() }
        run = Run()
    }

    // The invisible activity briefly brings the app to the foreground so Android can ask for consent.
    private fun requestLogAccessIfNeeded() {
        run?.let { return it.deferUnlock() }
        if (!suppressUnlockPrompt && canSyncAutomatically(context) && isClipboardEnabled()) {
            context.startActivity(ClipboardFloatingActivity.getLogAccessIntent(context))
        }
    }

    // logd holds a new reader back, delivering nothing, until the user answers the consent dialog.
    private sealed interface Phase {
        data class AwaitingConsent(val markersLeft: Int) : Phase
        // Answered either way. Waits for the app to leave the front, where a probe can tell.
        data class Unverified(val probesLeft: Int) : Phase
        data class ProbeSent(val probesLeft: Int) : Phase
        data object Verified : Phase
    }

    // One logcat process. Once it is no longer the current run, its events are ignored.
    // Once its logcat has stopped, lines it read may still be on their way. Until its last event arrives
    // after them, the run decides nothing: its timers do nothing, and requests wait for it to stop.
    private inner class Run {
        private var phase: Phase = if (needsLogConsent()) Phase.AwaitingConsent(CONSENT_MARKER_REPEATS) else Phase.Verified
        private val logcat = startLogcat(::on)
        private var deferredStart = false
        private var deferredUnlock = false

        fun deferStart() {
            if (logcat.isClosed) deferredStart = true
        }

        fun deferUnlock() {
            if (logcat.isClosed) deferredUnlock = true
        }

        private fun on(event: LogcatProcess.Event) {
            if (run !== this) return
            when (event) {
                // The worker's answer may be stale: the app can be back in front within Android's
                // 700 ms pause delay, which reports no pause and no resume.
                LogcatProcess.Event.NotStarted -> stop(startAgain = true)
                LogcatProcess.Event.Started -> if (needsLogConsent()) {
                    suppressUnlockPrompt = true
                    if (!logcat.isClosed) writeConsentMarker()
                }
                LogcatProcess.Event.ConsentMarker -> if (phase is Phase.AwaitingConsent) {
                    phase = Phase.Unverified(PROBE_ATTEMPTS)
                    // Posted, so lines already read behind the marker are handled before the probe's answer is due.
                    schedule(0L) { probe() }
                }
                LogcatProcess.Event.ClipboardDenied -> onClipboardDenied()
                is LogcatProcess.Event.Ended -> {
                    if (event.failure == null) {
                        Log.w(TAG, "Clipboard log reader ended; will retry when the app resumes")
                    } else {
                        Log.w(TAG, "Clipboard log reader failed; will retry when the app resumes", event.failure)
                    }
                    stop()
                }
            }
        }

        // Repeated because logd may prune a single line while the dialog stays open. No marker at all
        // means the reader is unusable.
        private fun writeConsentMarker() {
            val awaiting = phase as? Phase.AwaitingConsent ?: return
            if (awaiting.markersLeft == 0) {
                Log.w(TAG, "Clipboard log reader delivered nothing; stopping it")
                stop()
                return
            }
            phase = Phase.AwaitingConsent(awaiting.markersLeft - 1)
            LogcatProcess.writeConsentMarker()
            schedule(CONSENT_MARKER_INTERVAL_MS) { writeConsentMarker() }
        }

        private fun onClipboardDenied() {
            val answersProbe = phase is Phase.ProbeSent
            // Any denial Android logs proves the reader sees Android's lines, not only the probe's.
            if (phase != Phase.Verified) {
                phase = Phase.Verified
                suppressUnlockPrompt = false
            }
            // A real change during a probe logs a second denial, and each launch reads the latest clip.
            if (!answersProbe) {
                context.startActivity(ClipboardFloatingActivity.getIntent(context, false))
            }
        }

        // A blind reader looks like a working one. Reading the clipboard from the background makes Android
        // log a denial for this app, which a working reader sees within moments.
        fun probe() {
            val unverified = phase as? Phase.Unverified ?: return
            if (logcat.isClosed) return
            // A read while the app is in front succeeds and logs nothing, so wait for the next pause.
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
            val denied = try {
                clipboard.primaryClip == null
            } catch (_: Exception) {
                false
            }
            if (denied) {
                phase = Phase.ProbeSent(unverified.probesLeft)
                schedule(PROBE_TIMEOUT_MS) { onProbeTimeout() }
            }
        }

        private fun onProbeTimeout() {
            val sent = phase as? Phase.ProbeSent ?: return
            // Stopping a working reader costs the user another consent dialog, so one late line is not enough.
            if (sent.probesLeft > 1) {
                phase = Phase.Unverified(sent.probesLeft - 1)
                schedule(0L) { probe() }
                return
            }
            Log.w(TAG, "Clipboard log reader did not show the probe's denial; stopping it")
            // The app may be in front again, with or without a resume this run turned away.
            stop(startAgain = true)
        }

        // Frees the slot, then makes the requests this run held back. Safe to repeat.
        fun stop(startAgain: Boolean = false) {
            logcat.close()
            if (run !== this) return
            run = null
            // A reader that starts asks for consent itself, which makes a held-back unlock unnecessary.
            if (startAgain || deferredStart) {
                ensureRunning()
            }
            if (deferredUnlock) {
                requestLogAccessIfNeeded()
            }
        }

        // Each timer checks its phase when it fires, so one the phase has moved past does nothing.
        private fun schedule(delayMs: Long, action: () -> Unit) = handler.postDelayed({
            if (!logcat.isClosed) action()
        }, delayMs)
    }

    companion object {
        // Not the marker tag: the reader lets that tag through, and would take these lines for markers.
        private const val TAG = "ClipboardListener"
        private const val PROBE_TIMEOUT_MS = 2000L
        private const val PROBE_ATTEMPTS = 2
        private const val CONSENT_MARKER_INTERVAL_MS = 10_000L
        // Android gives up on an unanswered request after 400 seconds.
        private const val CONSENT_MARKER_REPEATS = 45
        // Shared with PairingFragment, which records there which permissions it has asked for.
        private const val PREFS_NAME = "permission_prefs"
        private const val KEY_SUPPRESS_UNLOCK_PROMPT = "clipboard_log_access_unanswered"

        // Whether clipboard changes reach the app without the user sending them.
        fun canSyncAutomatically(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                return true
            }
            return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED
        }

        // A disconnected device loses its clipboard observer but keeps its plugin setting.
        private fun clipboardEnabledOnPairedDevice(): Boolean {
            val key = Plugin.getPluginKey(ClipboardPlugin::class.java)
            return KdeConnect.getInstance().devices.values.any { it.isPaired && it.isPluginEnabled(key) }
        }

        // A resumed activity behind the lock screen counts as TOP_SLEEPING, not FOREGROUND, and
        // Android refuses log access in that state without showing anything.
        private fun processIsTopApp(): Boolean {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            return info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }
    }
}
