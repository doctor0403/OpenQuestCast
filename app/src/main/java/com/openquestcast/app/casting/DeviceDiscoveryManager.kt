package com.openquestcast.app.casting

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class DeviceDiscoveryManager(private val context: Context) {

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private val running = AtomicBoolean(false)

    private val _targets = MutableStateFlow<List<CastTarget>>(listOf(localWebRtcTarget()))
    val targets: StateFlow<List<CastTarget>> = _targets.asStateFlow()

    private val listeners = mutableListOf<NsdManager.DiscoveryListener>()

    private fun localWebRtcTarget() = CastTarget(
        id = "webrtc-local",
        name = "Computer / Browser (WebRTC)",
        host = getLocalIpAddress() ?: "0.0.0.0",
        port = 8080,
        protocol = CastProtocol.WEBRTC
    )

    fun getLocalIpAddress(): String? {
        return try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is java.net.Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun startDiscovery() {
        if (running.getAndSet(true)) return
        runCatching {
            multicastLock = wifiManager.createMulticastLock("openquestcast_mdns_ssdp").apply {
                setReferenceCounted(true)
                acquire()
            }
        }
        discoverService("_googlecast._tcp.", CastProtocol.CHROMECAST)
        discoverService("_airplay._tcp.", CastProtocol.AIRPLAY)
        discoverSsdpLoop()
    }

    fun refresh() {
        _targets.value = listOf(localWebRtcTarget())
        stopDiscovery()
        startDiscovery()
    }

    fun stopDiscovery() {
        running.set(false)
        listeners.forEach {
            runCatching { nsdManager.stopServiceDiscovery(it) }
        }
        listeners.clear()
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }

    private fun addOrUpdateTarget(target: CastTarget) {
        synchronized(this) {
            val current = _targets.value.toMutableList()
            val idx = current.indexOfFirst { it.id == target.id }
            if (idx >= 0) {
                current[idx] = target
            } else {
                current.add(target)
            }
            _targets.value = current
        }
    }

    private fun discoverSsdpLoop() {
        Thread {
            val searchTargets = listOf(
                "roku:ecp",
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "ssdp:all"
            )
            while (running.get()) {
                try {
                    val socket = DatagramSocket()
                    socket.soTimeout = 2500
                    val group = InetAddress.getByName("239.255.255.250")
                    for (st in searchTargets) {
                        val query = buildString {
                            append("M-SEARCH * HTTP/1.1\r\n")
                            append("HOST: 239.255.255.250:1900\r\n")
                            append("MAN: \"ssdp:discover\"\r\n")
                            append("MX: 2\r\n")
                            append("ST: $st\r\n")
                            append("\r\n")
                        }.toByteArray()
                        socket.send(DatagramPacket(query, query.size, group, 1900))
                    }

                    val buf = ByteArray(4096)
                    val end = System.currentTimeMillis() + 3000
                    while (running.get() && System.currentTimeMillis() < end) {
                        val packet = DatagramPacket(buf, buf.size)
                        try {
                            socket.receive(packet)
                            val resp = String(packet.data, 0, packet.length)
                            val host = packet.address.hostAddress ?: continue
                            val location = resp.lines()
                                .firstOrNull { it.startsWith("LOCATION:", true) }
                                ?.substringAfter(":")?.trim()
                            val stHeader = resp.lines()
                                .firstOrNull { it.startsWith("ST:", true) }
                                ?.substringAfter(":")?.trim() ?: ""
                            val serverHeader = resp.lines()
                                .firstOrNull { it.startsWith("SERVER:", true) }
                                ?.substringAfter(":")?.trim() ?: ""

                            val isRoku = stHeader.contains("roku", true) ||
                                serverHeader.contains("roku", true) ||
                                (location?.contains(":8060") == true)
                            val isMediaRenderer = stHeader.contains("MediaRenderer", true) ||
                                stHeader.contains("AVTransport", true)

                            if (isRoku) {
                                val port = Regex(":(\\d+)").find(location ?: "")
                                    ?.groupValues?.get(1)?.toIntOrNull() ?: 8060
                                val friendlyName = fetchFriendlyName(location) ?: "Roku ($host)"
                                addOrUpdateTarget(
                                    CastTarget(
                                        id = "ROKU-$host",
                                        name = friendlyName,
                                        host = host,
                                        port = port,
                                        protocol = CastProtocol.ROKU,
                                        controlUrl = location
                                    )
                                )
                            } else if (isMediaRenderer && location != null) {
                                val port = Regex(":(\\d+)").find(location)
                                    ?.groupValues?.get(1)?.toIntOrNull() ?: 80
                                val friendlyName = fetchFriendlyName(location) ?: "Smart TV ($host)"
                                addOrUpdateTarget(
                                    CastTarget(
                                        id = "DLNA-$host",
                                        name = friendlyName,
                                        host = host,
                                        port = port,
                                        protocol = CastProtocol.DLNA,
                                        controlUrl = location
                                    )
                                )
                            }
                        } catch (_: Exception) {
                            break
                        }
                    }
                    socket.close()
                } catch (_: Exception) {
                }
                try {
                    Thread.sleep(5000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }.start()
    }

    private fun fetchFriendlyName(locationUrl: String?): String? {
        if (locationUrl.isNullOrBlank()) return null
        return try {
            val conn = URL(locationUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 1500
            conn.readTimeout = 1500
            val xml = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            Regex("<friendlyName>([^<]+)</friendlyName>", RegexOption.IGNORE_CASE)
                .find(xml)?.groupValues?.get(1)?.trim()
                ?: Regex("<modelName>([^<]+)</modelName>", RegexOption.IGNORE_CASE)
                    .find(xml)?.groupValues?.get(1)?.trim()
        } catch (_: Exception) {
            null
        }
    }

    private fun discoverService(serviceType: String, protocol: CastProtocol) {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val host = info.host?.hostAddress ?: return
                        addOrUpdateTarget(
                            CastTarget(
                                id = "${protocol.name}-${info.serviceName}-$host",
                                name = info.serviceName,
                                host = host,
                                port = info.port,
                                protocol = protocol
                            )
                        )
                    }
                })
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                _targets.value = _targets.value.filterNot {
                    it.protocol == protocol && it.name == serviceInfo.serviceName
                }
            }
        }
        listeners.add(listener)
        nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
    }
}
