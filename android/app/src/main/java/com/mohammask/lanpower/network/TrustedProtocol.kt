package com.mohammask.lanpower.network

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

class Pairing(val id: String, val key: ByteArray, val hostname: String, val mac: String)

private const val HEX = "0123456789ABCDEF"

internal fun ByteArray.hex(): String = buildString(size * 2) {
    for (b in this@hex) {
        append(HEX[(b.toInt() ushr 4) and 15])
        append(HEX[b.toInt() and 15])
    }
}

internal object TrustedProtocol {
    private val random = SecureRandom()
    private val cipherSuites = setOf(
        "TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384",
        "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
    )
    private val actions = listOf("status", "sleep", "hibernate", "reboot", "poweroff")

    private fun sign(key: SecretKey, message: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(key); doFinal(message) }

    fun commandFrame(challenge: ByteArray, id: String, key: SecretKey, action: String): ByteArray {
        val op = actions.indexOf(action)
        require(op >= 0 && id.matches(Regex("[0-9A-F]{32}")) && challenge.size == 36)
        val body = byteArrayOf(op.toByte()) + id.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        return body + sign(key, challenge + body)
    }

    fun discovery(key: SecretKey): ByteArray {
        val body = "LP2D".toByteArray() + ByteArray(16).also(random::nextBytes)
        return body + sign(key, body)
    }

    fun validReply(key: SecretKey, request: ByteArray, reply: ByteArray): Boolean {
        if (request.size != 52 || reply.size != 52) return false
        val body = "LP2R".toByteArray() + request.copyOfRange(4, 20)
        return MessageDigest.isEqual(body + sign(key, body), reply)
    }

    private class PeerTrust(private val expected: String?) : X509TrustManager {
        var seen: String? = null
            private set
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val leaf = chain.firstOrNull() ?: throw CertificateException("缺少电脑证书")
            leaf.checkValidity()
            seen = MessageDigest.getInstance("SHA-256").digest(leaf.encoded).hex()
            // An initial probe deliberately aborts the handshake. Only a later connection
            // with the complete, user-confirmed certificate digest can transmit data.
            if (expected == null || expected != seen) throw CertificateException("电脑指纹未确认或已变更")
        }
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            throw CertificateException("不接受客户端证书")
        }
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }

    private fun <T> connect(ip: String, port: Int, trust: PeerTrust, block: (SSLSocket) -> T): T {
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf(trust), null)
        return Socket().use { raw ->
            raw.soTimeout = 3500
            raw.connect(InetSocketAddress(ip, port), 1800)
            (context.socketFactory.createSocket(raw, ip, port, true) as SSLSocket).use { tls ->
                tls.soTimeout = 3500
                tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
                tls.enabledCipherSuites = tls.supportedCipherSuites.filter { it in cipherSuites }.toTypedArray()
                tls.startHandshake()
                check(tls.session.cipherSuite in cipherSuites)
                block(tls)
            }
        }
    }

    fun probe(ip: String, port: Int): String {
        val trust = PeerTrust(null)
        try {
            connect(ip, port, trust) { error("探测连接不得传输数据") }
        } catch (e: IOException) {
            return trust.seen ?: throw e
        }
    }

    private fun <T> exchange(ip: String, port: Int, fingerprint: String,
        block: (ByteArray, DataInputStream, OutputStream) -> T): T {
        require(fingerprint.matches(Regex("[A-F0-9]{64}")))
        val trust = PeerTrust(fingerprint)
        try {
            return connect(ip, port, trust) { tls ->
                check(trust.seen == fingerprint) { "电脑指纹不匹配，已停止连接。" }
                val input = DataInputStream(tls.inputStream)
                val challenge = ByteArray(36).also(input::readFully)
                check(challenge.copyOf(4).contentEquals("LP2C".toByteArray())) { "电脑端版本不兼容。" }
                block(challenge, input, tls.outputStream)
            }
        } catch (e: IOException) {
            if (trust.seen != null && trust.seen != fingerprint) error("电脑指纹已变更，已停止连接。")
            throw e
        }
    }

    fun pair(ip: String, port: Int, fingerprint: String, pin: String): Pairing {
        require(pin.matches(Regex("[0-9]{6,12}"))) { "请输入 6 至 12 位数字 PIN。" }
        return exchange(ip, port, fingerprint) { _, input, output ->
            val frame = ByteArray(13)
            frame[0] = 0x50
            pin.forEachIndexed { i, c -> frame[i + 1] = c.code.toByte() }
            try { output.write(frame); output.flush() } finally { frame.fill(0) }
            check(input.readUnsignedByte() == 1) { "PIN 不正确或配对已关闭，请检查电脑端。" }
            val id = ByteArray(16).also(input::readFully).hex()
            val key = ByteArray(32)
            try {
                input.readFully(key)
                val macBytes = ByteArray(6).also(input::readFully)
                val mac = if (macBytes.all { it == 0.toByte() }) "" else macBytes.hex().chunked(2).joinToString(":")
                val host = ByteArray(input.readUnsignedByte()).also(input::readFully).decodeToString()
                Pairing(id, key, host.ifBlank { ip }, mac)
            } catch (e: Exception) {
                key.fill(0)
                throw e
            }
        }
    }

    fun command(ip: String, port: Int, fingerprint: String, id: String, key: SecretKey, action: String) {
        exchange(ip, port, fingerprint) { challenge, input, output ->
            output.write(commandFrame(challenge, id, key, action))
            output.flush()
            when (input.readUnsignedByte()) {
                1 -> Unit
                2 -> error("电脑正在执行另一条指令。")
                else -> error("电脑未授权此手机，可能已撤销信任。")
            }
        }
    }
}
