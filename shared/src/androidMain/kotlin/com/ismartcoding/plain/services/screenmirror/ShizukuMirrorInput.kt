package com.ismartcoding.plain.services.screenmirror

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import androidx.annotation.Keep
import kotlin.system.exitProcess

@Keep
class ShizukuMirrorInput : Binder() {
    private val injector = MirrorInputInjector()

    @Synchronized
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            IBinder.FIRST_CALL_TRANSACTION -> {
                val controls = requireNotNull(data.readString())
                val width = data.readInt()
                val height = data.readInt()
                injector.dispatchBatch(controls, width, height)
            }
            IBinder.FIRST_CALL_TRANSACTION + 1 -> injector.reset()
            16777115 -> try { injector.reset() } finally { exitProcess(0) }
            else -> return super.onTransact(code, data, reply, flags)
        }
        reply?.writeNoException()
        return true
    }
}
