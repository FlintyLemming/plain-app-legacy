package com.ismartcoding.plain.services.screenmirror

import android.graphics.Point
import com.ismartcoding.plain.appContext
import com.ismartcoding.plain.lib.logcat.LogCat
import com.ismartcoding.plain.platform.system.RootHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal object RootScreenMirrorControl {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val status = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = status.asStateFlow()

    private var connection: RootMirrorConnection? = null
    private var generation = 0

    fun isEnabled(): Boolean = status.value

    private enum class OpenOutcome { ACCEPTED, SUPERSEDED, DEAD }

    // The root input daemon is started only here, from the phone UI. Network requests never launch su.
    suspend fun setEnabled(value: Boolean) {
        if (!value) {
            val old = revoke() ?: return
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { old.close() }
            }
            return
        }
        val activation = synchronized(this) {
            if (status.value && connection?.isAlive() == true) return
            ++generation
        }
        check(RootHelper.isGranted()) { "Root access is not granted" }
        val suPath = RootHelper.su ?: error("Root binary is unavailable")
        val apkClasspath = buildApkClasspath(
            appContext.applicationInfo.sourceDir,
            appContext.applicationInfo.splitSourceDirs,
        )
        val created = try {
            withContext(Dispatchers.IO) {
                RootMirrorConnection.open(suPath, apkClasspath)
            }
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (error: Exception) {
            RootHelper.clearGranted()
            throw error
        }

        val previous: RootMirrorConnection?
        val outcome = synchronized(this) {
            when {
                activation != generation -> {
                    previous = null
                    OpenOutcome.SUPERSEDED
                }
                !created.isAlive() -> {
                    previous = null
                    OpenOutcome.DEAD
                }
                else -> {
                    previous = connection
                    connection = created
                    status.value = true
                    OpenOutcome.ACCEPTED
                }
            }
        }
        when (outcome) {
            OpenOutcome.ACCEPTED -> {
                created.setOnExit { disconnected(created) }
                if (previous != null) {
                    scope.launch { runCatching { previous.close() } }
                }
            }
            OpenOutcome.SUPERSEDED -> {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { created.close() }
                }
            }
            OpenOutcome.DEAD -> {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { created.close() }
                }
                RootHelper.clearGranted()
                throw IllegalStateException("Root mirror daemon exited immediately after startup")
            }
        }
    }

    suspend fun dispatch(controls: String, size: Point): Boolean {
        val active = synchronized(this) { connection?.takeIf { status.value } } ?: return false
        if (!active.isAlive()) {
            disconnected(active)
            return false
        }
        return try {
            active.dispatch(controls, size)
            true
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (error: IOException) {
            LogCat.w("Root mirror daemon disconnected: ${error.message}")
            disconnected(active)
            false
        } catch (error: IllegalStateException) {
            if (!active.isAlive()) {
                LogCat.w("Root mirror daemon stopped during dispatch: ${error.message}")
                disconnected(active)
                false
            } else {
                throw error
            }
        }
    }

    fun reset() {
        val active = synchronized(this) { connection?.takeIf { status.value } } ?: return
        scope.launch {
            try {
                active.resetAsync()
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (error: Exception) {
                LogCat.w("Root mirror touch reset failed: ${error.message}")
                if (!active.isAlive()) {
                    disconnected(active)
                }
            }
        }
    }

    @Synchronized
    internal fun revoke(): RootMirrorConnection? {
        ++generation
        status.value = false
        return connection.also {
            it?.beginClose()
            connection = null
        }
    }

    private fun disconnected(target: RootMirrorConnection) {
        val old = synchronized(this) {
            if (connection === target) revoke() else null
        } ?: return
        scope.launch {
            runCatching { old.close() }
        }
    }
}
