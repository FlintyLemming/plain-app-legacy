package com.ismartcoding.plain.tests

import com.ismartcoding.plain.services.screenmirror.ROOT_MIRROR_MAX_BANNER_LINES
import com.ismartcoding.plain.services.screenmirror.RootMirrorConnection
import com.ismartcoding.plain.services.screenmirror.RootMirrorDaemon
import com.ismartcoding.plain.services.screenmirror.RootMirrorDispatchCommand
import com.ismartcoding.plain.services.screenmirror.RootMirrorProtocolHandler
import com.ismartcoding.plain.services.screenmirror.awaitDaemonReady
import com.ismartcoding.plain.services.screenmirror.buildApkClasspath
import com.ismartcoding.plain.services.screenmirror.buildDaemonShellCommand
import com.ismartcoding.plain.services.screenmirror.shellSingleQuote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.PrintStream
import java.io.StringReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RootMirrorProtocolTest {
    @Test
    fun formatAndParseDispatchCommandPreservesSpacesAndSanitizesNewlines() {
        val formatted = RootMirrorDaemon.formatDispatchCommand(
            1080,
            2400,
            "{\n  \"inputs\": [\r\n    {\"action\": \"TAP\", \"x\": 0.5, \"y\": 0.5}\n  ]\n}",
        )
        assertFalse(formatted.contains('\n'))
        assertFalse(formatted.contains('\r'))
        val parsed = RootMirrorDaemon.parseDispatchCommand(formatted)
        assertEquals(
            RootMirrorDispatchCommand(
                1080,
                2400,
                "{   \"inputs\": [      {\"action\": \"TAP\", \"x\": 0.5, \"y\": 0.5}   ] }",
            ),
            parsed,
        )
    }

    @Test
    fun parseDispatchCommandRejectsMalformedLines() {
        val invalid = listOf(
            "X 1080 2400 {}",
            "D 1080",
            "D 1080 2400",
            "D 0 2400 {}",
            "D 1080 -1 {}",
            "D abc 2400 {}",
            "D 1080 2400 ",
        )
        for (line in invalid) {
            try {
                RootMirrorDaemon.parseDispatchCommand(line)
                fail("Expected rejection for: $line")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun buildApkClasspathAndShellCommandQuoteSafely() {
        val classpath = buildApkClasspath(
            "/data/app/plain/base.apk",
            arrayOf("/data/app/plain/split_arm64.apk", "/data/app/plain/base.apk", ""),
        )
        assertEquals(
            "/data/app/plain/base.apk${File.pathSeparator}/data/app/plain/split_arm64.apk",
            classpath,
        )
        assertEquals("'a'\\''b'", shellSingleQuote("a'b"))

        val command = buildDaemonShellCommand("/data/app/o'ne/base.apk", "nonce-123_ABC")
        assertTrue(command.startsWith("export CLASSPATH='/data/app/o'\\''ne/base.apk'; exec /system/bin/app_process /system/bin "))
        assertTrue(command.contains("--nice-name=plain_root_mirror"))
        assertTrue(command.endsWith("${RootMirrorDaemon::class.java.name} nonce-123_ABC"))
    }

    @Test
    fun buildDaemonShellCommandRejectsUnsafeNonce() {
        for (bad in listOf("", "a b", "abc;id", "../foo", "a\nb")) {
            try {
                buildDaemonShellCommand("/data/app/base.apk", bad)
                fail("Expected nonce rejection for: $bad")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun awaitDaemonReadySkipsSuBannerLinesUpToLimit() {
        val banner = (1..ROOT_MIRROR_MAX_BANNER_LINES).joinToString("\n") { "su warning $it" }
        val stream = "$banner\nREADY ok-nonce-1\r\n"
        awaitDaemonReady(BufferedReader(StringReader(stream)), "ok-nonce-1")
    }

    @Test
    fun awaitDaemonReadyFailsOnExcessBannerOrEarlyEof() {
        val tooMany = (1..(ROOT_MIRROR_MAX_BANNER_LINES + 1)).joinToString("\n") { "noise $it" } + "\nREADY n1\n"
        try {
            awaitDaemonReady(BufferedReader(StringReader(tooMany)), "n1")
            fail("Expected failure when banner exceeds limit")
        } catch (_: IllegalStateException) {
            // expected
        }

        try {
            awaitDaemonReady(BufferedReader(StringReader("READY wrong-nonce\n")), "expected-nonce")
            fail("Expected failure on EOF before matching READY")
        } catch (_: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun protocolLoopHandlesDispatchResetErrorUnknownAndQuit() {
        val dispatched = mutableListOf<RootMirrorDispatchCommand>()
        var resets = 0
        val input = listOf(
            "",
            "D 1080 2400 {\"inputs\":[{\"action\":\"TAP\"}]}",
            "D 720 1280 {\"fail\":true}",
            "R",
            "BOGUS",
            "Q",
            "D 1080 2400 {\"ignored\":true}",
        ).joinToString("\n") + "\n"

        val outBytes = ByteArrayOutputStream()
        val out = PrintStream(outBytes, true, Charsets.UTF_8.name())
        RootMirrorDaemon.runProtocolLoop(
            reader = BufferedReader(StringReader(input)),
            output = out,
            handler = object : RootMirrorProtocolHandler {
                override fun dispatch(width: Int, height: Int, controlsJson: String) {
                    if (controlsJson.contains("fail")) {
                        throw IllegalStateException("Android rejected\nthe input")
                    }
                    dispatched.add(RootMirrorDispatchCommand(width, height, controlsJson))
                }

                override fun reset() {
                    resets++
                }
            },
        )

        val replies = outBytes.toString(Charsets.UTF_8.name()).trimEnd('\n').split('\n')
        assertEquals(
            listOf(
                "OK",
                "ERR Android rejected the input",
                "OK",
                "ERR Unknown command",
                "OK",
            ),
            replies,
        )
        assertEquals(listOf(RootMirrorDispatchCommand(1080, 2400, "{\"inputs\":[{\"action\":\"TAP\"}]}")), dispatched)
        assertEquals(2, resets) // once for R, once for Q (not duplicated in finally)
    }

    @Test
    fun protocolLoopAutoResetsOnUnexpectedEof() {
        val resets = AtomicInteger(0)
        val outBytes = ByteArrayOutputStream()
        val out = PrintStream(outBytes, true, Charsets.UTF_8.name())
        RootMirrorDaemon.runProtocolLoop(
            reader = BufferedReader(StringReader("D 100 200 {\"inputs\":[]}\n")),
            output = out,
            handler = object : RootMirrorProtocolHandler {
                override fun dispatch(width: Int, height: Int, controlsJson: String) = Unit
                override fun reset() {
                    resets.incrementAndGet()
                }
            },
        )
        assertEquals("OK\n", outBytes.toString(Charsets.UTF_8.name()))
        assertEquals(1, resets.get())
    }

    @Test
    fun connectionRoundTripsWithProtocolLoopAndHandlesErrorsAndClose() = runBlocking {
        val clientToDaemonOut = PipedOutputStream()
        val clientToDaemonIn = PipedInputStream(clientToDaemonOut)
        val daemonToClientOut = PipedOutputStream()
        val daemonToClientIn = PipedInputStream(daemonToClientOut)

        val alive = AtomicBoolean(true)
        val exited = CountDownLatch(1)
        val dispatched = mutableListOf<RootMirrorDispatchCommand>()
        val resets = AtomicInteger(0)

        val daemonThread = Thread {
            try {
                RootMirrorDaemon.runProtocolLoop(
                    reader = BufferedReader(InputStreamReader(clientToDaemonIn, Charsets.UTF_8)),
                    output = PrintStream(daemonToClientOut, true, Charsets.UTF_8.name()),
                    handler = object : RootMirrorProtocolHandler {
                        override fun dispatch(width: Int, height: Int, controlsJson: String) {
                            if (controlsJson.contains("reject")) {
                                throw IllegalStateException("Android rejected event")
                            }
                            dispatched.add(RootMirrorDispatchCommand(width, height, controlsJson))
                        }

                        override fun reset() {
                            resets.incrementAndGet()
                        }
                    },
                )
            } finally {
                alive.set(false)
                runCatching { daemonToClientOut.close() }
                exited.countDown()
            }
        }.apply {
            isDaemon = true
            start()
        }

        val connection = RootMirrorConnection(
            reader = BufferedReader(InputStreamReader(daemonToClientIn, Charsets.UTF_8)),
            writer = BufferedWriter(OutputStreamWriter(clientToDaemonOut, Charsets.UTF_8)),
            isProcessAlive = { alive.get() },
            waitForExit = { timeoutMs -> exited.await(timeoutMs, TimeUnit.MILLISECONDS) },
            destroyProcess = {
                alive.set(false)
                runCatching { clientToDaemonOut.close() }
                runCatching { daemonToClientOut.close() }
            },
        )

        connection.dispatch("{\"inputs\":[{\"action\":\"TAP\"}]}\n", 1080, 2400)
        assertTrue(connection.isAlive())

        // Application-level rejection keeps the daemon connection alive.
        try {
            connection.dispatch("{\"reject\":true}", 1080, 2400)
            fail("Expected IllegalStateException on daemon ERR")
        } catch (error: IllegalStateException) {
            assertEquals("Android rejected event", error.message)
        }
        assertTrue(connection.isAlive())

        connection.resetAsync()
        connection.dispatch("{\"inputs\":[{\"action\":\"HOME\"}]}", 1080, 2400)

        connection.close()
        daemonThread.join(2_000)
        assertFalse(connection.isAlive())
        assertEquals(2, dispatched.size)
        assertEquals(2, resets.get()) // resetAsync + Q

        try {
            connection.dispatch("{\"inputs\":[]}", 1080, 2400)
            fail("Expected IOException after close")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun connectionReportsIoExceptionWhenDaemonDiesUnexpectedly() = runBlocking {
        val clientToDaemonOut = PipedOutputStream()
        val clientToDaemonIn = PipedInputStream(clientToDaemonOut)
        val daemonToClientOut = PipedOutputStream()
        val daemonToClientIn = PipedInputStream(daemonToClientOut)
        val alive = AtomicBoolean(true)

        // Immediately close daemon stdout to simulate a mid-session crash.
        daemonToClientOut.close()
        clientToDaemonIn.close()

        val connection = RootMirrorConnection(
            reader = BufferedReader(InputStreamReader(daemonToClientIn, Charsets.UTF_8)),
            writer = BufferedWriter(OutputStreamWriter(clientToDaemonOut, Charsets.UTF_8)),
            isProcessAlive = { alive.get() },
            waitForExit = { true },
            destroyProcess = { alive.set(false) },
        )

        try {
            connection.dispatch("{\"inputs\":[]}", 1080, 2400)
            fail("Expected IOException on dead daemon pipe")
        } catch (_: IOException) {
            // expected
        }
        assertFalse(connection.isAlive())
    }

    @Test
    fun closeDoesNotDeadlockWhileDispatchIsBlockedWaitingForReply() = runBlocking {
        val clientToDaemonOut = PipedOutputStream()
        val clientToDaemonIn = PipedInputStream(clientToDaemonOut)
        val daemonToClientOut = PipedOutputStream()
        val daemonToClientIn = PipedInputStream(daemonToClientOut)

        val alive = AtomicBoolean(true)
        val destroyed = AtomicBoolean(false)
        val commandReceived = CountDownLatch(1)
        val releaseDaemon = CountDownLatch(1)

        val hungDaemon = Thread {
            try {
                BufferedReader(InputStreamReader(clientToDaemonIn, Charsets.UTF_8)).readLine()
                commandReceived.countDown()
                // Hold the pipe open without replying until destroyed.
                releaseDaemon.await(5, TimeUnit.SECONDS)
            } catch (_: Exception) {
                // expected on teardown
            } finally {
                alive.set(false)
                runCatching { daemonToClientOut.close() }
                runCatching { clientToDaemonIn.close() }
            }
        }.apply {
            isDaemon = true
            start()
        }

        val connection = RootMirrorConnection(
            reader = BufferedReader(InputStreamReader(daemonToClientIn, Charsets.UTF_8)),
            writer = BufferedWriter(OutputStreamWriter(clientToDaemonOut, Charsets.UTF_8)),
            isProcessAlive = { alive.get() },
            waitForExit = { false },
            destroyProcess = {
                destroyed.set(true)
                alive.set(false)
                releaseDaemon.countDown()
                runCatching { daemonToClientOut.close() }
                runCatching { clientToDaemonOut.close() }
            },
            closeRawStreams = {
                runCatching { clientToDaemonOut.close() }
            },
        )

        val pendingDispatch = async(Dispatchers.IO) {
            try {
                connection.dispatch("{\"inputs\":[{\"action\":\"LONG_PRESS\"}]}", 1080, 2400)
                false
            } catch (_: IOException) {
                true
            }
        }

        assertTrue("Daemon did not receive dispatch command", commandReceived.await(2, TimeUnit.SECONDS))
        // Allow dispatch() to enter reader.readLine() and acquire BufferedReader.lock.
        Thread.sleep(50)

        val closeFinished = CountDownLatch(1)
        Thread {
            connection.close()
            closeFinished.countDown()
        }.start()

        assertTrue("close() deadlocked while dispatch() was blocked in readLine()", closeFinished.await(2, TimeUnit.SECONDS))
        assertTrue("destroyProcess() must be called when daemon does not exit", destroyed.get())
        assertTrue("Blocked dispatch() must fail with IOException on close()", pendingDispatch.await())
        assertFalse(connection.isAlive())
        hungDaemon.join(2_000)
    }
}
