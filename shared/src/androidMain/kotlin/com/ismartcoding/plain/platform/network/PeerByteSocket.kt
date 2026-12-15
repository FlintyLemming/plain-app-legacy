package com.ismartcoding.plain.platform.network

import com.ismartcoding.plain.platform.isTPlus
import com.ismartcoding.plain.platform.network.aware.WifiAwareTransport

suspend fun openAwareByteSocket(peerId: String): PeerByteSocket {
    if (!isTPlus()) error("Wi-Fi Aware requires Android 13+")
    return WifiAwareTransport.openSocket(peerId)
}
