package org.kde.kdeconnect.plugins.clipboard

import android.app.Application
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.kde.kdeconnect.plugins.clipboard.LogcatProcess.Event.ClipboardDenied
import org.kde.kdeconnect.plugins.clipboard.LogcatProcess.Event.ConsentMarker
import org.kde.kdeconnect.plugins.clipboard.LogcatProcess.Event.Ended
import org.kde.kdeconnect.plugins.clipboard.LogcatProcess.Event.NotStarted
import org.kde.kdeconnect.plugins.clipboard.LogcatProcess.Event.Started
import org.kde.kdeconnect_tp.BuildConfig
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [33])
class LogcatProcessTest {
    private val events = mutableListOf<LogcatProcess.Event>()
    private var command = emptyList<String>()
    private var destroyed = 0
    private lateinit var logcat: LogcatProcess

    private fun process(output: InputStream): Process = mockk {
        every { inputStream } returns output
        every { destroy() } answers { destroyed++ }
    }

    // Runs the worker on the calling thread, then delivers what it reported.
    private fun run(canStart: () -> Boolean = { true }, startProcess: (List<String>) -> Process) {
        logcat = LogcatProcess(events::add, canStart, { command = it; startProcess(it) }, { it.run() })
        logcat.start()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun linesBecomeEventsAndTheProcessIsDestroyedAtTheEnd() {
        val reason = "application is not in focus nor is it a system service for user 0"
        val output = "E ClipboardService: Denying clipboard access to ${BuildConfig.APPLICATION_ID}.debug, $reason\n" +
            "E ClipboardService: Denying clipboard access to com.example.${BuildConfig.APPLICATION_ID}, $reason\n" +
            "E ClipboardService: Failed to notify ${BuildConfig.APPLICATION_ID}, listener unavailable\n" +
            "I ClipboardLogReader: Clipboard log reader waiting for log access\n" +
            "E ClipboardService: Denying clipboard access to ${BuildConfig.APPLICATION_ID}, $reason\n"
        run { process(output.byteInputStream()) }
        assertEquals(listOf(Started, ConsentMarker, ClipboardDenied, Ended(null)), events)
        assertEquals(1, destroyed)
        // The marker only arrives if the filter lets the app's own tag through.
        assertTrue(command.contains("ClipboardLogReader:I"))
    }

    @Test
    fun failedReadIsReported() {
        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("logcat exited")
        }
        run { process(broken) }
        assertEquals(Started, events.first())
        assertTrue((events.last() as Ended).failure is IOException)
    }

    @Test
    fun queuedStartChecksTheForegroundAgain() {
        run(canStart = { false }) { throw AssertionError("logcat must not start") }
        assertEquals(listOf(NotStarted), events)
    }

    @Test
    fun failedForegroundCheckIsReported() {
        run(canStart = { throw IllegalStateException("system server died") }) { throw AssertionError("logcat must not start") }
        assertTrue((events.single() as Ended).failure is IllegalStateException)
    }

    @Test
    fun processThatStartsAfterCloseIsDestroyed() {
        run {
            logcat.close()
            process("".byteInputStream())
        }
        assertEquals(emptyList<LogcatProcess.Event>(), events)
        assertEquals(1, destroyed)
    }

    @Test
    fun closingARunningProcessDestroysItOnce() {
        val reading = object : InputStream() {
            override fun read(): Int {
                logcat.close()
                logcat.close()
                throw InterruptedIOException("read interrupted by close()")
            }
        }
        run { process(reading) }
        assertEquals(1, destroyed)
    }
}
