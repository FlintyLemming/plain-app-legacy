package com.ismartcoding.plain.tests

import com.ismartcoding.plain.platform.system.RootHelper
import com.ismartcoding.plain.services.screenmirror.MirrorControlBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class ScreenControlAccessTest {
    private val unexpected: () -> Boolean = { error("Queried lower-priority backend unexpectedly") }

    @Test
    fun enabledRootTakesPriorityWithoutQueryingShizukuOrAccessibility() {
        assertEquals(
            MirrorControlBackend.ROOT,
            MirrorControlBackend.select(
                rootEnabled = true,
                shizukuGranted = unexpected,
                accessibilityEnabled = unexpected,
            ),
        )
    }

    @Test
    fun withoutRootAuthorizedShizukuTakesPriorityOverAccessibility() {
        assertEquals(
            MirrorControlBackend.SHIZUKU,
            MirrorControlBackend.select(
                rootEnabled = false,
                shizukuGranted = { true },
                accessibilityEnabled = unexpected,
            ),
        )
    }

    @Test
    fun withoutRootOrShizukuAccessibilityRemainsAvailable() {
        assertEquals(
            MirrorControlBackend.ACCESSIBILITY,
            MirrorControlBackend.select(
                rootEnabled = false,
                shizukuGranted = { false },
                accessibilityEnabled = { true },
            ),
        )
    }

    @Test
    fun withoutAnyEnabledBackendControlIsUnavailable() {
        assertNull(
            MirrorControlBackend.select(
                rootEnabled = false,
                shizukuGranted = { false },
                accessibilityEnabled = { false },
            ),
        )
    }

    @Test
    fun findSuPrefersPathBeforeFallbackDirectories() {
        val existing = setOf("/custom/bin/su", "/system/bin/su")
        val path = RootHelper.findSu(
            pathEnv = "/no/su${File.pathSeparator}/custom/bin",
            fallbackDirs = listOf("/sbin", "/system/bin"),
            canExecuteFile = { it.isAbsolute && it.path in existing },
        )
        assertEquals("/custom/bin/su", path)
    }

    @Test
    fun findSuFallsBackToStandardDirectoriesWhenMissingFromPath() {
        val existing = setOf("/debug_ramdisk/su")
        val path = RootHelper.findSu(
            pathEnv = "/usr/bin",
            fallbackDirs = listOf("/sbin", "/system/bin", "/debug_ramdisk"),
            canExecuteFile = { it.isAbsolute && it.path in existing },
        )
        assertEquals("/debug_ramdisk/su", path)
    }

    @Test
    fun findSuIgnoresRelativePathEntriesAndReturnsNullWhenAbsent() {
        val path = RootHelper.findSu(
            pathEnv = ".${File.pathSeparator}relative/bin${File.pathSeparator}",
            fallbackDirs = listOf("/sbin"),
            canExecuteFile = { it.isAbsolute && it.path.endsWith("/su") && it.path != "/sbin/su" },
        )
        assertNull(path)
    }
}
