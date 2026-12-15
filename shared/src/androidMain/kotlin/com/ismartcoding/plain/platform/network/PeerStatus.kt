package com.ismartcoding.plain.platform.network

import com.ismartcoding.plain.platform.isTPlus
import com.ismartcoding.plain.platform.network.aware.WifiAwareTransport
import com.ismartcoding.plain.platform.permissions.isGranted

fun startAwareIfNeeded(): Boolean {
    if (!isTPlus()) return false
    val permission = wifiAwarePermission() ?: return false
    if (!permission.isGranted()) return false
    WifiAwareTransport.start()
    return true
}

fun subscribeAwareForPeer(peer: AwarePeer, config: AwareConfig) {
    if (!isTPlus()) return
    WifiAwareTransport.subscribe(peer, config)
}

fun unsubscribeAwareForPeer(id: String) {
    if (!isTPlus()) return
    WifiAwareTransport.unsubscribe(id)
}

fun stopAware() {
    if (!isTPlus()) return
    WifiAwareTransport.stop()
}
