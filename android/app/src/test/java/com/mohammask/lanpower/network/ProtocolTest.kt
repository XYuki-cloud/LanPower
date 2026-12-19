package com.mohammask.lanpower.network

import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class ProtocolTest {
    private val sampleKey = SecretKeySpec(ByteArray(32) { it.toByte() }, "HmacSHA256")

    @Test fun bindsCommandToConnectionDeviceAndAction() {
        val challenge = "LP2C".toByteArray() + ByteArray(32)
        val id = "00".repeat(16)
        fun frame(op: String = "status", device: String = id) =
            TrustedProtocol.commandFrame(challenge, device, sampleKey, op)
        val original = frame()
        assertEquals(49, original.size)
        assertFalse(original.drop(17) == frame(op = "hibernate").drop(17))
        assertFalse(original.drop(17) == frame(device = "11".repeat(16)).drop(17))
        challenge[24]++
        assertFalse(original.contentEquals(frame()))
        assertThrows(IllegalArgumentException::class.java) { frame("other") }
    }

    @Test fun discoveryMustNotAcceptReflections() {
        val query = TrustedProtocol.discovery(sampleKey)
        assertFalse(TrustedProtocol.validReply(sampleKey, query, query))
        assertFalse(TrustedProtocol.validReply(sampleKey, query, ByteArray(53)))
        assertFalse(TrustedProtocol.validReply(sampleKey, query, TrustedProtocol.discovery(sampleKey)))
    }

    @Test fun loopbackToWindowsMockAgent() {
        // Build windows/Tests first. The fixture listens ONLY on loopback at a random
        // port, creates a disposable identity and records opcodes in memory.
        val exe = File("../../windows/Tests/bin/Debug/net8.0-windows/LanPower.Tests.exe").canonicalFile
        assumeTrue("Build windows/Tests for loopback", exe.isFile)
        val agent = ProcessBuilder(exe.path, "--interop").redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val input = agent.inputStream.bufferedReader()
            val output = agent.outputStream.bufferedWriter()
            fun send(text: String) { output.write(text); output.newLine(); output.flush() }
            val (portText, fingerprint, pin) = input.readLine().split(' ')
            val port = portText.toInt()
            val ip = "127.0.0.1"
            val api = TrustedProtocol
            assertEquals(fingerprint, api.probe(ip, port))
            assertThrows(IllegalStateException::class.java) { api.pair(ip, port, "0".repeat(64), pin) }
            assertThrows(IllegalStateException::class.java) { api.pair(ip, port, fingerprint, "000000") }
            val paired = api.pair(ip, port, fingerprint, pin)
            val key = SecretKeySpec(paired.key, "HmacSHA256")
            paired.key.fill(0)
            assertThrows(IllegalStateException::class.java) { api.pair(ip, port, fingerprint, pin) }
            assertThrows(IllegalStateException::class.java) {
                api.command(ip, port, fingerprint, paired.id, sampleKey, "sleep")
            }
            val request = api.discovery(key)
            DatagramSocket().use { socket ->
                socket.soTimeout = 4000
                socket.send(DatagramPacket(request, request.size, InetAddress.getByName(ip), port))
                val reply = DatagramPacket(ByteArray(52), 52)
                socket.receive(reply)
                assertTrue(api.validReply(key, request, reply.data))
                assertFalse(api.validReply(key, api.discovery(key), reply.data))
                assertFalse(api.validReply(sampleKey, request, reply.data))
            }
            for (op in listOf("status", "sleep", "hibernate", "reboot", "poweroff")) {
                api.command(ip, port, fingerprint, paired.id, key, op)
                if (op != "status") Thread.sleep(350)
            }
            send("revoke")
            assertEquals("done:1,2,3,4", input.readLine())
            assertThrows(IllegalStateException::class.java) {
                api.command(ip, port, fingerprint, paired.id, key, "poweroff")
            }
            send("quit")
            assertTrue(agent.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, agent.exitValue())
        } finally {
            agent.outputStream.close()
            if (!agent.waitFor(5, TimeUnit.SECONDS)) agent.destroyForcibly()
        }
    }
}
