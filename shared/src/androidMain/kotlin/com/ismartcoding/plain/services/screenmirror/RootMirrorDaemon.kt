package com.ismartcoding.plain.services.screenmirror

import android.os.Looper
import android.os.Process
import androidx.annotation.Keep
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.PrintStream
import kotlin.system.exitProcess

internal data class RootMirrorDispatchCommand(
    val width: Int,
    val height: Int,
    val controlsJson: String,
)

internal interface RootMirrorProtocolHandler {
    fun dispatch(width: Int, height: Int, controlsJson: String)
    fun reset()
}

@Keep
object RootMirrorDaemon {
    internal const val READY_PREFIX = "READY "
    internal const val CMD_DISPATCH_PREFIX = "D "
    internal const val CMD_RESET = "R"
    internal const val CMD_QUIT = "Q"
    internal const val RESPONSE_OK = "OK"
    internal const val RESPONSE_ERR_PREFIX = "ERR "

    @Keep
    @JvmStatic
    fun main(args: Array<String>) {
        try {
            check(Process.myUid() == 0) { "Root mirror daemon requires uid 0" }
            val nonce = args.firstOrNull()?.takeIf(::isValidNonce)
                ?: error("Missing or invalid root mirror daemon nonce")

            // Capture raw stdout before redirecting System.out so stray framework prints
            // can never corrupt the line protocol.
            val protocolOut = PrintStream(
                BufferedOutputStream(FileOutputStream(FileDescriptor.out)),
                true,
                Charsets.UTF_8.name(),
            )
            System.setOut(System.err)

            runCatching {
                if (Looper.getMainLooper() == null) {
                    @Suppress("DEPRECATION")
                    Looper.prepareMainLooper()
                }
            }

            val injector = MirrorInputInjector()
            writeLine(protocolOut, "$READY_PREFIX$nonce")

            val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
            runProtocolLoop(
                reader = reader,
                output = protocolOut,
                handler = object : RootMirrorProtocolHandler {
                    override fun dispatch(width: Int, height: Int, controlsJson: String) {
                        injector.dispatchBatch(controlsJson, width, height)
                    }

                    override fun reset() {
                        injector.reset()
                    }
                },
            )
            exitProcess(0)
        } catch (error: Throwable) {
            error.printStackTrace(System.err)
            System.err.flush()
            exitProcess(1)
        }
    }

    internal fun isValidNonce(nonce: String): Boolean =
        nonce.length in 1..128 &&
            nonce.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }

    internal fun sanitizeSingleLine(text: String): String =
        text.replace('\r', ' ').replace('\n', ' ').trim()

    internal fun formatDispatchCommand(width: Int, height: Int, controlsJson: String): String {
        require(width > 0 && height > 0) { "Invalid screen size: ${width}x${height}" }
        val singleLine = sanitizeSingleLine(controlsJson)
        require(singleLine.isNotEmpty()) { "Empty controls payload" }
        return "$CMD_DISPATCH_PREFIX$width $height $singleLine"
    }

    internal fun parseDispatchCommand(line: String): RootMirrorDispatchCommand {
        require(line.startsWith(CMD_DISPATCH_PREFIX)) { "Invalid dispatch command" }
        val afterWidth = line.indexOf(' ', startIndex = CMD_DISPATCH_PREFIX.length)
        require(afterWidth > CMD_DISPATCH_PREFIX.length) { "Missing screen height" }
        val afterHeight = line.indexOf(' ', startIndex = afterWidth + 1)
        require(afterHeight > afterWidth + 1) { "Missing controls payload" }
        val width = line.substring(CMD_DISPATCH_PREFIX.length, afterWidth).toIntOrNull()
            ?.takeIf { it > 0 } ?: throw IllegalArgumentException("Invalid screen width")
        val height = line.substring(afterWidth + 1, afterHeight).toIntOrNull()
            ?.takeIf { it > 0 } ?: throw IllegalArgumentException("Invalid screen height")
        val json = line.substring(afterHeight + 1)
        require(json.isNotEmpty()) { "Empty controls payload" }
        return RootMirrorDispatchCommand(width, height, json)
    }

    internal fun runProtocolLoop(
        reader: BufferedReader,
        output: PrintStream,
        handler: RootMirrorProtocolHandler,
    ) {
        var didResetForShutdown = false
        try {
            while (true) {
                val rawLine = reader.readLine() ?: break
                val line = rawLine.trimEnd('\r')
                if (line.isEmpty()) continue
                when {
                    line == CMD_RESET -> {
                        try {
                            handler.reset()
                            writeLine(output, RESPONSE_OK)
                        } catch (error: Throwable) {
                            writeError(output, error)
                        }
                    }
                    line == CMD_QUIT -> {
                        try {
                            handler.reset()
                            didResetForShutdown = true
                            writeLine(output, RESPONSE_OK)
                        } catch (error: Throwable) {
                            didResetForShutdown = true
                            writeError(output, error)
                        }
                        return
                    }
                    line.startsWith(CMD_DISPATCH_PREFIX) -> {
                        try {
                            val command = parseDispatchCommand(line)
                            handler.dispatch(command.width, command.height, command.controlsJson)
                            writeLine(output, RESPONSE_OK)
                        } catch (error: Throwable) {
                            writeError(output, error)
                        }
                    }
                    else -> writeLine(output, "${RESPONSE_ERR_PREFIX}Unknown command")
                }
            }
        } finally {
            if (!didResetForShutdown) {
                runCatching { handler.reset() }
            }
        }
    }

    private fun writeError(output: PrintStream, error: Throwable) {
        val message = sanitizeSingleLine(error.message ?: error.javaClass.simpleName)
            .ifEmpty { error.javaClass.simpleName }
        writeLine(output, "$RESPONSE_ERR_PREFIX$message")
    }

    private fun writeLine(output: PrintStream, line: String) {
        output.print(line)
        output.print('\n')
        output.flush()
    }
}
