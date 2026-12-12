/*
 * SPDX-FileCopyrightText: 2021 Ilmaz Gumerov <ilmaz1309@gmail.com>
 * SPDX-FileCopyrightText: 2026 romanornr
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.clipboard

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect_tp.BuildConfig
import java.io.Closeable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// One logcat child process that reads ClipboardService errors from now on. It reads on a worker thread
// and reports each event on the main thread.
internal class LogcatProcess(
    private val onEvent: (Event) -> Unit,
    private val canStart: () -> Boolean,
    private val startProcess: (List<String>) -> Process = { ProcessBuilder(it).redirectErrorStream(true).start() },
    private val runInBackground: (Runnable) -> Unit = ThreadHelper::runOnNewThread,
) : Closeable {
    sealed interface Event {
        data object NotStarted : Event
        data object Started : Event
        data object ConsentMarker : Event
        data object ClipboardDenied : Event
        data class Ended(val failure: Exception?) : Event
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var process: Process? = null
    private var closed = false

    // True once logcat has stopped or been closed, which can be before its last event reaches the main thread.
    val isClosed get() = synchronized(this) { closed }

    fun start() = runInBackground { read() }

    // Safe to repeat and to call from any thread. A process that is still starting is destroyed once it exists.
    override fun close() {
        val running = synchronized(this) {
            closed = true
            process.also { process = null }
        }
        running?.destroy()
    }

    private fun read() {
        var last: Event? = null
        try {
            // The app may have left the foreground since this was queued.
            if (!canStart()) {
                last = Event.NotStarted
                return
            }
            val started = startProcess(command())
            val adopted = synchronized(this) {
                if (!closed) process = started
                !closed
            }
            if (!adopted) {
                started.destroy()
                return
            }
            report(Event.Started)
            started.inputStream.bufferedReader().forEachLine { line ->
                when {
                    line.contains(CONSENT_MARKER_TAG) -> report(Event.ConsentMarker)
                    // The comma excludes packages with a suffix such as .debug.
                    line.contains("Denying clipboard access to ${BuildConfig.APPLICATION_ID},") -> report(Event.ClipboardDenied)
                }
            }
            last = Event.Ended(null)
        } catch (e: Exception) {
            // Closing the process also breaks a read in progress. Its owner has stopped listening by then.
            last = Event.Ended(e)
        } finally {
            // Closed before the last event is posted, so the owner can tell the process is over before it arrives.
            close()
            last?.let(::report)
        }
    }

    private fun report(event: Event) {
        mainHandler.post { onEvent(event) }
    }

    companion object {
        private const val CONSENT_MARKER_TAG = "ClipboardLogReader"

        // Delivered to the reader once logd lets it read, which a declined reader still is for the app's own lines.
        fun writeConsentMarker() {
            Log.i(CONSENT_MARKER_TAG, "Clipboard log reader waiting for log access")
        }

        private fun command(): List<String> = buildList {
            val timeStamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val logcatFilter = if (Build.VERSION.SDK_INT > Build.VERSION_CODES.VANILLA_ICE_CREAM) { "E ClipboardService" } else { "ClipboardService:E" }
            addAll(listOf("logcat", "-T", timeStamp, logcatFilter))
            if (needsLogConsent()) {
                add("$CONSENT_MARKER_TAG:I")
            }
            add("*:S")
        }
    }
}
