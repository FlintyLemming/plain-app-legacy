package com.ismartcoding.plain.services.screenmirror

import android.graphics.Point

internal interface MirrorInputConnection {
    suspend fun dispatch(controls: String, size: Point)
    fun reset()
    fun close()
}

internal enum class MirrorControlBackend {
    ROOT, SHIZUKU, ACCESSIBILITY;

    companion object {
        fun select(
            rootEnabled: Boolean,
            shizukuGranted: () -> Boolean,
            accessibilityEnabled: () -> Boolean,
        ): MirrorControlBackend? = when {
            rootEnabled -> ROOT
            shizukuGranted() -> SHIZUKU
            accessibilityEnabled() -> ACCESSIBILITY
            else -> null
        }
    }
}
