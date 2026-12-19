package com.mohammask.lanpower.data

import android.content.Context
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.mohammask.lanpower.model.Device
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

private val Context.lanPowerDataStore by preferencesDataStore(name = "lanpower_trusted_devices")

class DeviceRepository(context: Context) {
    private val data = context.lanPowerDataStore
    private val devicesKey = stringPreferencesKey("paired_devices")
    private val store by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
    private val Device.alias get() = "lanpower.v2.$id"

    val devicesFlow: Flow<List<Device>> = data.data.map { deserialize(it[devicesKey]) }

    suspend fun keyFor(device: Device): SecretKey = withContext(Dispatchers.IO) {
        store.getKey(device.alias, null) as? SecretKey
            ?: error("手机上的密钥已丢失，请先在电脑上撤销信任，再删除此记录并重新配对。")
    }

    suspend fun addDevice(device: Device, key: ByteArray) {
        // Finish both writes even if the UI disappears after the PC consumes the PIN.
        withContext(Dispatchers.IO + NonCancellable) {
            require(key.size == 32)
            check(!store.containsAlias(device.alias))
            val keySpec = SecretKeySpec(key, KeyProperties.KEY_ALGORITHM_HMAC_SHA256)
            val protection = KeyProtection.Builder(KeyProperties.PURPOSE_SIGN).build()
            store.setEntry(device.alias, KeyStore.SecretKeyEntry(keySpec), protection)
            try {
                data.edit { prefs ->
                    val devices = deserialize(prefs[devicesKey])
                    check(devices.none { it.id == device.id || it.fingerprint == device.fingerprint })
                    prefs[devicesKey] = serialize(devices + device)
                }
            } catch (e: Exception) {
                store.deleteEntry(device.alias)
                throw e
            }
        }
    }

    suspend fun updateDevice(device: Device) {
        data.edit { prefs ->
            val devices = deserialize(prefs[devicesKey])
            prefs[devicesKey] = serialize(devices.map { current ->
                if (current.id == device.id && current.fingerprint == device.fingerprint) device else current
            })
        }
    }

    suspend fun deleteDevice(device: Device) {
        withContext(Dispatchers.IO + NonCancellable) {
            if (store.containsAlias(device.alias)) store.deleteEntry(device.alias)
            data.edit { prefs ->
                prefs[devicesKey] = serialize(deserialize(prefs[devicesKey]).filterNot { it.id == device.id })
            }
        }
    }

    private fun serialize(devices: List<Device>): String = JSONArray().apply {
        for (device in devices) {
            put(JSONObject().apply {
                put("id", device.id)
                put("fingerprint", device.fingerprint)
                put("name", device.name)
                put("ip", device.ip)
                put("mac", device.mac)
            })
        }
    }.toString()

    private fun deserialize(raw: String?): List<Device> {
        if (raw == null) return emptyList()
        val array = JSONArray(raw)
        return List(array.length()) { i ->
            val obj = array.getJSONObject(i)
            Device(
                id = obj.getString("id"),
                fingerprint = obj.getString("fingerprint"),
                name = obj.getString("name"),
                ip = obj.getString("ip"),
                mac = obj.getString("mac"),
            )
        }
    }
}
