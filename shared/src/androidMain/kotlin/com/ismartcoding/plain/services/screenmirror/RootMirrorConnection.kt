package com.ismartcoding.plain.services.screenmirror

import android.graphics.Point
import com.ismartcoding.plain.lib.logcat.LogCat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal const val ROOT_MIRROR_MAX_BANNER_LINES = 64
internal const val ROOT_MIRROR_READY_TIMEOUT_MS = 10_000L
internal const val ROOT_MIRROR_CLOSE_TIMEOUT_MS = 500L

internal fun buildApkClasspath(sourceDir: String?, splitSourceDirs: Array<String>?): String {
    val entries = buildList {
        sourceDir?.takeIf { it.isNotEmpty() }?.let(::add)
        splitSourceDirs?.forEach { if (it.isNotEmpty()) add(it) }
    }.distinct()
    require(entries.isNotEmpty()) { "APK classpath is unavailable" }
    return entries.joinToString(File.pathSeparator)
}

internal fun shellSingleQuote(value: String): String =
    "'" + value.replace("'", "'\\''") + "'"

internal fun buildDaemonShellCommand(apkClasspath: String, nonce: String): String {
    require(RootMirrorDaemon.isValidNonce(nonce)) { "Invalid root mirror daemon nonce" }
    return "export CLASSPATH=${shellSingleQuote(apkClasspath)}; exec /system/bin/app_process /system/bin " +
        "--nice-name=plain_root_mirror ${RootMirrorDaemon::class.java.name} $nonce"
}

internal fun awaitDaemonReady(
    reader: BufferedReader,
    nonce: String,
    maxBannerLines: Int = ROOT_MIRROR_MAX_BANNER_LINES,
) {
    require(RootMirrorDaemon.isValidNonce(nonce)) { "Invalid root mirror daemon nonce" }
    val expected = "${RootMirrorDaemon.READY_PREFIX}$nonce"
    var skipped = 0
    while (true) {
        val line = reader.readLine()
            ?: throw IllegalStateException("Root mirror daemon exited before ready")
        if (line.trimEnd('\r') == expected) return
        skipped++
        if (skipped > maxBannerLines) {
            throw IllegalStateException("Root mirror daemon did not become ready")
        }
    }
}

internal class RootMirrorConnection internal constructor(
    private val reader: BufferedReader,
    private val writer: BufferedWriter,
    private val isProcessAlive: () -> Boolean,
    private val waitForExit: (Long) -> Boolean,
    private val destroyProcess: () -> Unit,
    private val closeRawStreams: () -> Unit = {},
) : MirrorInputConnection {
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closing = AtomicBoolean(false)
    private val onExitListener = AtomicReference<(() -> Unit)?>(null)
    private val exitNotified = AtomicBoolean(false)

    @Volatile
    private var closed = false

    @Volatile
    private var exited = false

    fun isAlive(): Boolean = !closed && !exited && isProcessAlive()

    internal fun markExited() {
        exited = true
        notifyExitIfNeeded()
    }

    internal fun setOnExit(listener: () -> Unit) {
        onExitListener.set(listener)
        if (exited) {
            notifyExitIfNeeded()
        }
    }

    private fun notifyExitIfNeeded() {
        val listener = onExitListener.get() ?: return
        if (exitNotified.compareAndSet(false, true)) {
            listener()
        }
    }

    override suspend fun dispatch(controls: String, size: Point) {
        dispatch(controls, size.x, size.y)
    }

    internal suspend fun dispatch(controls: String, width: Int, height: Int) {
        val command = RootMirrorDaemon.formatDispatchCommand(width, height, controls)
        transact(command)
    }

    internal suspend fun resetAsync() {
        transact(RootMirrorDaemon.CMD_RESET)
    }

    override fun reset() {
        if (closed) return
        scope.launch {
            runCatching { resetAsync() }
        }
    }

    fun beginClose() {
        closed = true
    }

    override fun close() {
        closed = true
        if (!closing.compareAndSet(false, true)) return
        scope.cancel()
        val locked = mutex.tryLock()
        try {
            if (locked) {
                runCatching {
                    writer.write(RootMirrorDaemon.CMD_QUIT)
                    writer.write("\n")
                    writer.flush()
                }
                runCatching { writer.close() }
            } else {
                // transact() holds writer/reader locks; close raw streams without acquiring them.
                runCatching { closeRawStreams() }
            }
        } finally {
            if (locked) mutex.unlock()
        }
        val exitedCleanly = runCatching { waitForExit(ROOT_MIRROR_CLOSE_TIMEOUT_MS) }.getOrDefault(false)
        if (!exitedCleanly || isProcessAlive()) {
            runCatching { destroyProcess() }
        }
        runCatching { closeRawStreams() }
        if (locked) {
            runCatching { reader.close() }
        }
    }

    private suspend fun transact(line: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (closed || !isProcessAlive()) {
                closed = true
                throw IOException("Root mirror daemon is closed")
            }
            val reply = try {
                writer.write(line)
                writer.write("\n")
                writer.flush()
                reader.readLine()
            } catch (error: IOException) {
                closed = true
                throw error
            }
            if (reply == null) {
                closed = true
                throw IOException("Root mirror daemon closed unexpectedly")
            }
            val trimmed = reply.trimEnd('\r')
            when {
                trimmed == RootMirrorDaemon.RESPONSE_OK -> Unit
                trimmed.startsWith(RootMirrorDaemon.RESPONSE_ERR_PREFIX) -> {
                    throw IllegalStateException(trimmed.removePrefix(RootMirrorDaemon.RESPONSE_ERR_PREFIX))
                }
                else -> {
                    closed = true
                    throw IOException("Unexpected root mirror daemon reply: $trimmed")
                }
            }
        }
    }

    companion object {
        private const val MAX_CAPTURED_STDERR_LINES = 8

        suspend fun open(
            suPath: String,
            apkClasspath: String,
        ): RootMirrorConnection = withContext(Dispatchers.IO) {
            val nonce = UUID.randomUUID().toString()
            val command = buildDaemonShellCommand(apkClasspath, nonce)
            val process = ProcessBuilder(suPath, "-c", command).start()
            val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
            val connectionRef = AtomicReference<RootMirrorConnection?>(null)
            val stderrExited = AtomicBoolean(false)
            val stderrTail = mutableListOf<String>()

            val stderrThread = Thread({
                try {
                    BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use { err ->
                        while (true) {
                            val line = err.readLine() ?: break
                            synchronized(stderrTail) {
                                if (stderrTail.size >= MAX_CAPTURED_STDERR_LINES) {
                                    stderrTail.removeAt(0)
                                }
                                stderrTail.add(line)
                            }
                            LogCat.w("RootMirrorDaemon: $line")
                        }
                    }
                } catch (_: IOException) {
                    // Process exited and closed stderr.
                } finally {
                    stderrExited.set(true)
                    connectionRef.get()?.markExited()
                }
            }, "plain-root-mirror-stderr").apply {
                isDaemon = true
                start()
            }

            try {
                val readyFuture = CompletableFuture.runAsync {
                    awaitDaemonReady(reader, nonce)
                }
                try {
                    runInterruptible {
                        readyFuture.get(ROOT_MIRROR_READY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    }
                } catch (timeout: TimeoutException) {
                    readyFuture.cancel(true)
                    throw IllegalStateException(
                        withStderrDetail("Root mirror daemon timed out during startup", stderrTail),
                        timeout,
                    )
                } catch (execution: ExecutionException) {
                    val cause = execution.cause ?: execution
                    throw IllegalStateException(
                        withStderrDetail(cause.message ?: "Root mirror daemon failed to start", stderrTail),
                        cause,
                    )
                }
                if (!process.isAlive) {
                    throw IllegalStateException(
                        withStderrDetail("Root mirror daemon exited immediately after startup", stderrTail),
                    )
                }
                val connection = RootMirrorConnection(
                    reader = reader,
                    writer = writer,
                    isProcessAlive = { process.isAlive },
                    waitForExit = { timeoutMs -> process.waitFor(timeoutMs, TimeUnit.MILLISECONDS) },
                    destroyProcess = {
                        process.destroyForcibly()
                        runCatching { process.outputStream.close() }
                        runCatching { process.inputStream.close() }
                        runCatching { process.errorStream.close() }
                    },
                    closeRawStreams = {
                        runCatching { process.outputStream.close() }
                        runCatching { process.inputStream.close() }
                        runCatching { process.errorStream.close() }
                    },
                )
                connectionRef.set(connection)
                if (stderrExited.get()) {
                    connection.markExited()
                }
                connection
            } catch (error: Throwable) {
                // Kill the process and close raw streams first so readyFuture's blocked
                // BufferedReader.readLine() unblocks without deadlocking on BufferedReader.lock.
                if (process.isAlive) {
                    runCatching { process.destroyForcibly() }
                }
                runCatching { process.outputStream.close() }
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                stderrThread.interrupt()
                throw error
            }
        }

        private fun withStderrDetail(message: String, stderrTail: List<String>): String {
            val detail = synchronized(stderrTail) {
                stderrTail.joinToString(" | ").trim()
            }
            return if (detail.isEmpty()) message else "$message ($detail)"
        }
    }
}
