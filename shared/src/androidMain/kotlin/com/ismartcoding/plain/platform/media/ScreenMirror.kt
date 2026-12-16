package com.ismartcoding.plain.platform.media

import android.graphics.Point
import com.ismartcoding.plain.appContext
import com.ismartcoding.plain.lib.JsonHelper
import com.ismartcoding.plain.platform.system.ShizukuHelper
import com.ismartcoding.plain.services.PlainAccessibilityService
import com.ismartcoding.plain.services.ScreenMirrorService
import com.ismartcoding.plain.models.ScreenMirrorVideoCodec
import com.ismartcoding.plain.services.StreamTouchInjector
import com.ismartcoding.plain.services.TouchInjectThread
import com.ismartcoding.plain.services.screenmirror.MirrorControlBackend
import com.ismartcoding.plain.services.screenmirror.RootScreenMirrorControl
import kotlinx.serialization.json.JsonObject

fun isScreenMirrorRunning(): Boolean =
    ScreenMirrorService.instance?.isRunning() == true

suspend fun getScreenMirrorVideoCodec(): ScreenMirrorVideoCodec? =
    ScreenMirrorService.instance?.let { svc ->
        svc.getPipeline()?.awaitVideoCodec()
    }

fun isScreenMirrorControlEnabled(): Boolean =
    MirrorControlBackend.select(
        rootEnabled = RootScreenMirrorControl.isEnabled(),
        shizukuGranted = ShizukuHelper::isGranted,
        accessibilityEnabled = PlainAccessibilityService::isEnabled,
    ) != null

fun stopScreenMirror() {
    ScreenMirrorService.instance?.stop()
    ScreenMirrorService.instance = null
}

suspend fun dispatchScreenMirrorControls(params: JsonObject) {
    val mirror = ScreenMirrorService.instance?.takeIf { it.isRunning() } ?: return
    val size = PlainAccessibilityService.getScreenSize(appContext)
    val backend = MirrorControlBackend.select(
        rootEnabled = RootScreenMirrorControl.isEnabled(),
        shizukuGranted = ShizukuHelper::isGranted,
        accessibilityEnabled = PlainAccessibilityService::isEnabled,
    )
    if (backend == MirrorControlBackend.ROOT) {
        if (RootScreenMirrorControl.dispatch(params.toString(), size)) return
        // Root daemon died mid-session; fall back to Shizuku or Accessibility for this batch.
        dispatchFallbackControls(mirror, params, size)
        return
    }
    dispatchFallbackControls(mirror, params, size, backend)
}

private suspend fun dispatchFallbackControls(
    mirror: ScreenMirrorService,
    params: JsonObject,
    size: Point,
    backend: MirrorControlBackend? = MirrorControlBackend.select(
        rootEnabled = false,
        shizukuGranted = ShizukuHelper::isGranted,
        accessibilityEnabled = PlainAccessibilityService::isEnabled,
    ),
) {
    when (backend) {
        MirrorControlBackend.SHIZUKU -> mirror.shizukuInput.dispatch(params.toString(), size)
        MirrorControlBackend.ACCESSIBILITY -> {
            val service = PlainAccessibilityService.instance ?: return
            val inputs = JsonHelper.jsonDecodeFromElement<ScreenMirrorControlsFacts>(params).inputs
            for (input in inputs) service.dispatchControl(input, size.x, size.y)
        }
        else -> Unit
    }
}

fun requestScreenMirrorKeyFrame() {
    ScreenMirrorService.instance?.getPipeline()?.requestKeyFrame()
}

fun resetScreenMirrorTouchStream() {
    RootScreenMirrorControl.reset()
    ScreenMirrorService.instance?.shizukuInput?.reset()
    TouchInjectThread.handler.post {
        StreamTouchInjector.reset()
    }
}
