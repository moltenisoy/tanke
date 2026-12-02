package com.tanke.app

import android.content.Context
import android.os.SystemClock
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class TankePeer(val id: String, val name: String, val address: String, val port: Int)

class DiscoveryService(
    context: Context,
    private val selfId: String,
    private val selfName: String,
    private val onPeer: (TankePeer) -> Unit,
    private val onPeerExpired: (String) -> Unit,
    private val onStatus: (String) -> Unit
) {
    companion object {
        const val DISCOVERY_PORT = 39876
        private const val REQUEST = "TANKE_DISCOVER_V1"
        private const val RESPONSE = "TANKE_DEVICE_V1"
    }

    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val generation = AtomicLong(0)
    private val peerGuard = Any()
    private val peers = mutableMapOf<String, TankePeer>()
    private val lastSeen = mutableMapOf<String, Long>()
    @Volatile private var receiver: DatagramSocket? = null
    private val lockGuard = Any()
    private val lifecycleGuard = Any()
    private var multicastLock: WifiManager.MulticastLock? = null

    fun start() {
        val session = synchronized(lifecycleGuard) {
            if (running.get()) return
            // Permitir reinicio tras stop().
            stopped.set(false)
            val next = generation.incrementAndGet()
            running.set(true)
            next
        }
        acquireMulticastLock()

        Thread({ receiveLoop(session) }, "tanke-discovery-receiver").apply { isDaemon = true; start() }
        Thread({ broadcastLoop(session) }, "tanke-discovery-broadcast").apply { isDaemon = true; start() }
    }

    fun stop() {
        synchronized(lifecycleGuard) {
            if (!stopped.compareAndSet(false, true)) return
            running.set(false)
            generation.incrementAndGet()
        }
        val activeReceiver = synchronized(lockGuard) {
            receiver.also { receiver = null }
        }
        try { activeReceiver?.close() } catch (_: Exception) { }
        releaseMulticastLock()
    }

    fun restart() {
        stop()
        start()
    }

    fun currentPeers(): List<TankePeer> = synchronized(peerGuard) {
        peers.values.sortedBy { it.name.lowercase() }
    }

    fun searchNow() {
        if (!running.get()) {
            synchronized(peerGuard) {
                peers.clear()
                lastSeen.clear()
            }
            start()
            return
        }
        synchronized(peerGuard) {
            peers.clear()
            lastSeen.clear()
        }
        if (running.get()) {
            val session = generation.get()
            Thread({ sendDiscovery(session) }, "tanke-discovery-search").apply { isDaemon = true; start() }
        }
    }

    private fun receiveLoop(session: Long) {
        if (!isActive(session)) return
        var boundSocket: DatagramSocket? = null
        try {
            DatagramSocket(null).use { socket ->
                boundSocket = socket
                socket.reuseAddress = true
                socket.broadcast = true
                socket.bind(InetSocketAddress(DISCOVERY_PORT))
                socket.soTimeout = 1200
                synchronized(lockGuard) {
                    if (!isActive(session)) return
                    receiver = socket
                }
                val data = ByteArray(1024)
                while (isActive(session)) {
                    try {
                        val packet = DatagramPacket(data, data.size)
                        packet.length = data.size
                        socket.receive(packet)
                        val message = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8)
                        when {
                            message == REQUEST -> sendResponse(socket, packet.address, packet.port)
                            message.startsWith("$RESPONSE|") -> parseResponse(message, packet.address)
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        // The timeout lets stop() be noticed without a second socket thread.
                    } catch (e: Exception) {
                        if (isActive(session)) onStatus("Problema con el descubrimiento: ${e.message ?: "red"}")
                    }
                }
            }
        } catch (e: Exception) {
            if (isActive(session)) {
                running.set(false)
                onStatus("No se pudo abrir el puerto UDP $DISCOVERY_PORT: ${e.message ?: "ocupado"}")
            }
        } finally {
            synchronized(lockGuard) {
                if (receiver === boundSocket) receiver = null
            }
            releaseMulticastLockIfIdle(session)
        }
    }

    private fun broadcastLoop(session: Long) {
        while (isActive(session)) {
            expirePeers()
            sendDiscovery(session)
            try { Thread.sleep(2000) } catch (_: InterruptedException) { return }
        }
    }

    private fun sendDiscovery(session: Long) {
        if (!isActive(session)) return
        val request = REQUEST.toByteArray(StandardCharsets.UTF_8)
        try {
            val socket = receiver
            if (socket != null && !socket.isClosed) {
                val targets = linkedSetOf<InetAddress>()
                targets += InetAddress.getByName("255.255.255.255")
                try {
                    val interfaces = NetworkInterface.getNetworkInterfaces()
                    while (interfaces.hasMoreElements()) {
                        val network = interfaces.nextElement()
                        if (!network.isUp || network.isLoopback) continue
                        for (address in network.interfaceAddresses) {
                            val broadcast = address.broadcast
                            if (address.address is Inet4Address && broadcast != null) targets += broadcast
                        }
                    }
                } catch (_: Exception) { }
                for (target in targets) {
                    try {
                        val packet = DatagramPacket(request, request.size, target, DISCOVERY_PORT)
                        socket.send(packet)
                    } catch (_: Exception) { }
                }
            }
        } catch (e: Exception) {
            if (isActive(session)) onStatus("No se pudo buscar dispositivos: ${e.message ?: "red"}")
        }
    }

    private fun sendResponse(socket: DatagramSocket, address: InetAddress, port: Int) {
        val name = selfName.replace('|', ' ').replace('\r', ' ').replace('\n', ' ')
        val id = selfId.replace('|', '_')
        val response = "$RESPONSE|$id|$name|${LanTransferServer.HTTP_PORT}".toByteArray(StandardCharsets.UTF_8)
        try { socket.send(DatagramPacket(response, response.size, address, port)) } catch (_: Exception) { }
    }

    private fun parseResponse(message: String, address: InetAddress) {
        val parts = message.split('|', limit = 4)
        if (parts.size != 4) return
        val id = parts[1].trim()
        val name = parts[2].filterNot { Character.isISOControl(it) }.trim().take(80).ifBlank { "Dispositivo Android" }
        val port = parts[3].trim().toIntOrNull() ?: return
        if (id.isBlank() || id.length > 64 || id.any { !(it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_') } ||
            id == selfId || port != LanTransferServer.HTTP_PORT) return
        val peer = TankePeer(id, name, address.hostAddress ?: return, port)
        synchronized(peerGuard) {
            lastSeen[id] = SystemClock.elapsedRealtime()
            val previous = peers.put(id, peer)
            if (previous != peer) {
                try { onPeer(peer) } catch (_: Exception) { }
            }
        }
    }

    private fun expirePeers() {
        val cutoff = SystemClock.elapsedRealtime() - 8_000
        synchronized(peerGuard) {
            val expiredIds = lastSeen.filterValues { it < cutoff }.keys.toList()
            for (id in expiredIds) {
                val seenAt = lastSeen[id] ?: continue
                if (seenAt < cutoff) {
                    lastSeen.remove(id)
                    peers.remove(id)
                    try { onPeerExpired(id) } catch (_: Exception) { }
                }
            }
        }
    }

    private fun acquireMulticastLock() {
        try {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val candidate = wifi.createMulticastLock("TankeDiscovery")
            synchronized(lockGuard) {
                if (!running.get() || stopped.get() || multicastLock?.isHeld == true) return
                candidate.setReferenceCounted(false)
                candidate.acquire()
                multicastLock = candidate
            }
        } catch (_: Exception) { }
    }

    private fun releaseMulticastLock() {
        synchronized(lockGuard) {
            try { multicastLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) { }
            multicastLock = null
        }
    }

    private fun releaseMulticastLockIfIdle(session: Long) {
        synchronized(lockGuard) {
            if (generation.get() == session && !running.get()) {
                try { multicastLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) { }
                multicastLock = null
            }
        }
    }

    private fun isActive(session: Long): Boolean = synchronized(lifecycleGuard) {
        running.get() && generation.get() == session
    }
}
