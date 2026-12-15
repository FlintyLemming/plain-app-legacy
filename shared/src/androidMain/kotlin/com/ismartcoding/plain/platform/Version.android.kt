package com.ismartcoding.plain.platform

import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast

@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.P)
fun isPPlus(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P // android 9
@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.Q)
fun isQPlus(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q // android 10
@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.R)
fun isRPlus(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R // android 11
@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.S)
fun isSPlus(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S // android 12
@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.TIRAMISU)
fun isTPlus(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU // android 13
@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
fun isUPlus(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
