package com.mohammask.lanpower

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mohammask.lanpower.data.DeviceRepository
import com.mohammask.lanpower.model.Device
import com.mohammask.lanpower.network.TrustedProtocol
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LoopbackTest {
    @Test fun pairAndSignOnAndroid() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixturePort"))
        val port = args.getString("fixturePort")!!.toInt()
        val fingerprint = args.getString("fixtureFingerprint")!!
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = DeviceRepository(context)
        check(repository.devicesFlow.first().isEmpty())
        val api = TrustedProtocol
        val host = "127.0.0.1"
        assertEquals(fingerprint, api.probe(host, port))
        check(runCatching { api.pair(host, port, "0".repeat(64), "000000") }.isFailure)
        // The Windows test process only records opcodes. No OS power calls.
        val pair = api.pair(host, port, fingerprint, "00172953")
        val device = Device(pair.id, fingerprint, "Test", host)
        try {
            repository.addDevice(device, pair.key)
            pair.key.fill(0)
            val key = repository.keyFor(device)
            api.command(host, port, fingerprint, device.id, key, "status")
            assertTrue(TrustedProtocol.discovery(key).size == 52)
        } finally {
            pair.key.fill(0)
            repository.deleteDevice(device)
        }
    }
}
