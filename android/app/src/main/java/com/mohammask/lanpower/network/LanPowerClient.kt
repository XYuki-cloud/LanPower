package com.mohammask.lanpower.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.mohammask.lanpower.model.DEFAULT_AGENT_PORT
import com.mohammask.lanpower.model.NetworkValidation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import javax.crypto.SecretKey

class LanPowerClient {
    private fun checkAddress(ip: String) {
        require(NetworkValidation.isValidIpv4(ip) && ip == ip.trim() &&
            InetAddress.getByName(ip).isSiteLocalAddress) { "请使用电脑的局域网 IPv4 地址。" }
    }

    private suspend fun <T> request(ip: String, block: () -> T) = withContext(Dispatchers.IO) {
        checkAddress(ip)
        try {
            block()
        } catch (e: IOException) {
            throw IOException("未收到确认，请检查电脑端、网络和防火墙。", e)
        }
    }

    suspend fun probe(ip: String): String = request(ip) {
        TrustedProtocol.probe(ip, DEFAULT_AGENT_PORT)
    }

    suspend fun pair(ip: String, fingerprint: String, pin: String): Pairing = request(ip) {
        TrustedProtocol.pair(ip, DEFAULT_AGENT_PORT, fingerprint, pin)
    }

    suspend fun command(ip: String, fingerprint: String, id: String, key: SecretKey, action: String) =
        request(ip) { TrustedProtocol.command(ip, DEFAULT_AGENT_PORT, fingerprint, id, key, action) }

    suspend fun discover(context: Context, key: SecretKey): String? = withContext(Dispatchers.IO) {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return@withContext null
        val network = manager.activeNetwork ?: return@withContext null
        val caps = manager.getNetworkCapabilities(network) ?: return@withContext null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@withContext null
        val link = manager.getLinkProperties(network)?.linkAddresses?.firstOrNull {
            it.address is Inet4Address && it.address.isSiteLocalAddress && it.prefixLength in 8..30
        } ?: return@withContext null
        val local = link.address.hostAddress ?: return@withContext null
        val broadcast = NetworkValidation.computeBroadcastIp(local, link.prefixLength)
        val query = TrustedProtocol.discovery(key)
        try {
            DatagramSocket().use { socket ->
                network.bindSocket(socket)
                socket.broadcast = true
                socket.send(DatagramPacket(query, query.size, InetAddress.getByName(broadcast), DEFAULT_AGENT_PORT))
                val deadline = System.nanoTime() + 1_200_000_000L
                val buffer = ByteArray(53)
                while (true) {
                    val remaining = (deadline - System.nanoTime()) / 1_000_000L
                    if (remaining <= 0) break
                    socket.soTimeout = remaining.toInt()
                    val reply = DatagramPacket(buffer, buffer.size)
                    socket.receive(reply)
                    if (reply.port != DEFAULT_AGENT_PORT || reply.length != 52 ||
                        !reply.address.isSiteLocalAddress || reply.address !is Inet4Address) continue
                    val ip = reply.address.hostAddress ?: continue
                    if (NetworkValidation.computeBroadcastIp(ip, link.prefixLength) == broadcast &&
                        TrustedProtocol.validReply(key, query, buffer.copyOf(52))) return@withContext ip
                }
            }
        } catch (_: SocketTimeoutException) {
            return@withContext null
        } catch (_: IOException) {
            return@withContext null
        }
        null
    }

    suspend fun sendWakeOnLan(mac: String, broadcastIp: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            require(broadcastIp == "255.255.255.255")
            val bytes = buildMagicPacket(mac)
            DatagramSocket().use { socket ->
                socket.broadcast = true
                repeat(3) {
                    socket.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(broadcastIp), 9))
                    if (it < 2) delay(100)
                }
            }
            Result.success(Unit)
        } catch (e: IOException) {
            Result.failure(IOException("无法发送唤醒包。", e))
        }
    }

    fun buildMagicPacket(mac: String): ByteArray {
        val normalized = NetworkValidation.normalizeMac(mac)
        require(NetworkValidation.isValidMac(normalized)) { "MAC 地址无效。" }
        val bytes = normalized.split(':').map { it.toInt(16).toByte() }
        return ByteArray(102) { if (it < 6) 0xFF.toByte() else bytes[it % 6] }
    }
}
