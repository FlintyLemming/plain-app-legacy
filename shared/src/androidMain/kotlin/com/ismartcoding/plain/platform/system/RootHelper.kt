package com.ismartcoding.plain.platform.system

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

internal object RootHelper {
    private val FALLBACK_SU_DIRS = listOf(
        "/sbin",
        "/system/bin",
        "/system/xbin",
        "/debug_ramdisk",
        "/su/bin",
    )

    private val root = MutableStateFlow(false)
    val granted: StateFlow<Boolean> = root.asStateFlow()

    val su: String?
        get() = findSu()

    internal fun findSu(
        pathEnv: String? = System.getenv("PATH"),
        fallbackDirs: List<String> = FALLBACK_SU_DIRS,
        canExecuteFile: (File) -> Boolean = { it.isAbsolute && !it.isDirectory && it.canExecute() },
    ): String? {
        val dirs = (pathEnv?.split(File.pathSeparatorChar).orEmpty().filter { it.isNotEmpty() } + fallbackDirs)
            .distinct()
        return dirs.firstNotNullOfOrNull { dir ->
            File(dir, "su").takeIf(canExecuteFile)?.path
        }
    }

    fun isGranted(): Boolean = root.value

    suspend fun checkRoot(): Boolean = withContext(Dispatchers.IO) {
        val path = su ?: run {
            root.value = false
            return@withContext false
        }
        val child = try {
            ProcessBuilder(path, "-c", "/system/bin/id -u").redirectErrorStream(true).start()
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (_: Exception) {
            root.value = false
            return@withContext false
        }
        try {
            runCatching { child.outputStream.close() }
            val finished = runInterruptible { child.waitFor(30, TimeUnit.SECONDS) }
            val isRoot = finished &&
                child.exitValue() == 0 &&
                child.inputStream.bufferedReader().use { it.readText().trim() } == "0"
            root.value = isRoot
            isRoot
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (_: Exception) {
            root.value = false
            false
        } finally {
            if (child.isAlive) child.destroyForcibly()
        }
    }

    fun clearGranted() {
        root.value = false
    }
}
