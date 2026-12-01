package com.jtn.frigateviewer.tunnel

import com.wireguard.config.Config
import com.wireguard.config.Peer
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException

/** Resolve on the underlying network each setup, retaining every peer and its cryptographic and routing settings. */
internal suspend fun resolvePeers(config: Config, preferIpv6: Boolean, lookup: suspend (String) -> Array<InetAddress>): Config {
    val peers = config.peers.map { peer ->
        val endpoint = peer.endpoint.get()
        val addresses = lookup(endpoint.host.removeSurrounding("[", "]"))
        val address = addresses.firstOrNull { (it is java.net.Inet6Address) == preferIpv6 }
            ?: addresses.firstOrNull() ?: throw UnknownHostException("Empty VPN endpoint lookup")
        val host = if (address is Inet4Address) address.hostAddress else "[${address.hostAddress}]"
        Peer.Builder().apply {
            setPublicKey(peer.publicKey)
            addAllowedIps(peer.allowedIps)
            peer.preSharedKey.ifPresent(::setPreSharedKey)
            peer.persistentKeepalive.ifPresent(::setPersistentKeepalive)
            parseEndpoint("$host:${endpoint.port}")
        }.build()
    }
    return Config.Builder().setInterface(config.`interface`).addPeers(peers).build()
}
