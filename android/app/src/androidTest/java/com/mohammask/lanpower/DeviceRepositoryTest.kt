package com.mohammask.lanpower

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mohammask.lanpower.data.DeviceRepository
import com.mohammask.lanpower.model.Device
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@RunWith(AndroidJUnit4::class)
class DeviceRepositoryTest {
    private val random = SecureRandom()
    private fun bytes(size: Int) = ByteArray(size).also(random::nextBytes)
    private fun ByteArray.hex() = joinToString("") { "%02X".format(Locale.ROOT, it) }

    @Test
    fun pairingKeySignsButNeverAppearsInPreferencesAndIsRemoved() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = DeviceRepository(context)
        check(repository.devicesFlow.first().isEmpty()) { "Use a clean test installation" }
        val device = Device(bytes(16).hex(), bytes(32).hex(), "Fixture", "192.0.2.1")
        val alias = "lanpower.v2.${device.id}"
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assertFalse(keyStore.containsAlias(alias))
        val raw = bytes(32)
        try {
            repository.addDevice(device, raw)
            assertTrue(keyStore.containsAlias(alias))
            val reopened = DeviceRepository(context)
            assertTrue(reopened.devicesFlow.first() == listOf(device))
            val key = reopened.keyFor(device)
            assertTrue(key.encoded == null)
            val challenge = bytes(53)
            val expected = Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(raw, "HmacSHA256"))
                doFinal(challenge)
            }
            val signed = Mac.getInstance("HmacSHA256").run {
                init(key)
                doFinal(challenge)
            }
            assertTrue(MessageDigest.isEqual(expected, signed))

            // Preserve arbitrary bytes when checking both raw and text encodings.
            val prefs = File(context.filesDir, "datastore/lanpower_trusted_devices.preferences_pb")
                .readBytes().toString(Charsets.ISO_8859_1)
            assertTrue(device.id in prefs)
            assertFalse(raw.toString(Charsets.ISO_8859_1) in prefs)
            assertFalse(prefs.contains(raw.hex(), ignoreCase = true))
            assertFalse(Base64.encodeToString(raw, Base64.NO_WRAP or Base64.NO_PADDING) in prefs)
            assertFalse("authToken" in prefs)
            assertFalse("authRequired" in prefs)

            // A duplicate peer must not leave an orphaned Android Keystore entry.
            val duplicate = device.copy(id = bytes(16).hex())
            val duplicateAlias = "lanpower.v2.${duplicate.id}"
            assertFalse(keyStore.containsAlias(duplicateAlias))
            try {
                val failure = runCatching { repository.addDevice(duplicate, raw) }.exceptionOrNull()
                assertTrue(failure is IllegalStateException)
                assertFalse(keyStore.containsAlias(duplicateAlias))
                assertTrue(repository.devicesFlow.first() == listOf(device))
            } finally {
                if (keyStore.containsAlias(duplicateAlias)) repository.deleteDevice(duplicate)
            }
        } finally {
            raw.fill(0)
            repository.deleteDevice(device)
        }
        assertFalse(keyStore.containsAlias(alias))
        assertTrue(repository.devicesFlow.first().isEmpty())
        val missing = runCatching { repository.keyFor(device) }.exceptionOrNull()
        assertTrue(missing is IllegalStateException)
    }
}
