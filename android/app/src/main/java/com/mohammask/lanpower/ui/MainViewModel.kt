package com.mohammask.lanpower.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mohammask.lanpower.data.DeviceRepository
import com.mohammask.lanpower.model.Device
import com.mohammask.lanpower.model.DeviceStatus
import com.mohammask.lanpower.model.NetworkValidation
import com.mohammask.lanpower.model.PowerAction
import com.mohammask.lanpower.network.LanPowerClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import javax.crypto.SecretKey

data class MainUiState(
    val devices: List<Device> = emptyList(),
    val statuses: Map<String, DeviceStatus> = emptyMap(),
    val isInitialLoading: Boolean = true,
    val isRefreshing: Boolean = false,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = DeviceRepository(application.applicationContext)
    private val client = LanPowerClient()
    private val _uiState = MutableStateFlow(MainUiState())
    val uiState = _uiState.asStateFlow()
    private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val snackbarEvents = _snackbarEvents.asSharedFlow()
    private var pairing = false

    init {
        viewModelScope.launch {
            repository.devicesFlow.catch {
                _uiState.update { it.copy(isInitialLoading = false) }
                _snackbarEvents.emit("无法读取已配对的电脑，请重新打开应用。")
            }.collect { devices ->
                val oldIds = _uiState.value.devices.map { it.id }.toSet()
                _uiState.update { state ->
                    state.copy(
                        devices = devices,
                        statuses = state.statuses.filterKeys { id -> devices.any { it.id == id } },
                        isInitialLoading = false,
                    )
                }
                devices.filterNot { it.id in oldIds }.forEach { refresh(it, silent = true) }
            }
        }
    }

    suspend fun probe(ip: String): String {
        require(NetworkValidation.isValidIpv4(ip))
        val digest = client.probe(ip)
        check(digest.matches(Regex("[0-9A-F]{64}"))) { "电脑证书指纹格式错误。" }
        check(_uiState.value.devices.none { it.fingerprint == digest }) {
            "已保存这台电脑。可从设备菜单修改地址，重新配对前请先撤销信任并删除原记录。"
        }
        return digest
    }

    // Finish a single PIN exchange across configuration changes. No PIN in saved state.
    suspend fun pairDevice(ip: String, fingerprint: String, pin: String) {
        check(!pairing) { "正在配对，请稍候。" }
        require(NetworkValidation.isValidIpv4(ip) && pin.matches(Regex("[0-9]{6,12}")))
        viewModelScope.async {
            pairing = true
            try {
                val result = client.pair(ip, fingerprint, pin)
                try {
                    val device = Device(
                        id = result.id,
                        fingerprint = fingerprint,
                        ip = ip,
                        name = result.hostname.trim().take(64).ifBlank { ip },
                        mac = NetworkValidation.normalizeMac(result.mac).takeIf {
                            NetworkValidation.isValidMac(it)
                        }.orEmpty(),
                    )
                    repository.addDevice(device, result.key)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    error("手机未能保存密钥，请在电脑上撤销这次信任后重新配对。")
                } finally {
                    result.key.fill(0)
                }
            } finally {
                pairing = false
            }
        }.await()
    }

    suspend fun editDevice(device: Device) {
        val current = _uiState.value.devices.first { it.id == device.id }
        check(!isBusy(current)) { "电脑状态正在更新，请稍后再试。" }
        check(current.fingerprint == device.fingerprint)
        val previous = _uiState.value.statuses[device.id] ?: DeviceStatus.Offline
        setStatus(current, DeviceStatus.Checking)
        var next = previous
        try {
            if (device.ip != current.ip) {
                statusAt(device, repository.keyFor(current), device.ip)
                next = DeviceStatus.Online
            }
            repository.updateDevice(device)
        } finally {
            setStatus(current, next)
        }
    }

    fun deleteDevice(device: Device) {
        runOnce(device, DeviceStatus.Checking) {
            repository.deleteDevice(device)
            _snackbarEvents.emit("已移除 ${device.name} 和本机配对密钥。")
            DeviceStatus.Offline
        }
    }

    fun refreshAll(silent: Boolean = false) {
        val state = _uiState.value
        if (state.isRefreshing || state.devices.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true) }
            try {
                state.devices.mapNotNull { refresh(it, silent = silent) }.joinAll()
            } finally {
                _uiState.update { it.copy(isRefreshing = false) }
            }
        }
    }

    private fun refresh(device: Device, silent: Boolean) =
        runOnce(device, DeviceStatus.Checking, silent) {
            val key = repository.keyFor(device)
            try {
                statusAt(device, key, device.ip)
            } catch (e: CancellationException) {
                throw e
            } catch (first: Exception) {
                // A discovery reply is a hint only. Authenticate TLS and the status
                // exchange at the new address before changing the saved endpoint.
                val ip = client.discover(getApplication(), key) ?: throw first
                statusAt(device, key, ip)
                if (ip != device.ip) repository.updateDevice(device.copy(ip = ip))
            }
            DeviceStatus.Online
        }

    private suspend fun statusAt(device: Device, key: SecretKey, ip: String) {
        client.command(ip, device.fingerprint, device.id, key, "status")
    }

    fun executePowerAction(device: Device, action: PowerAction) {
        runOnce(device, action.pending) {
            val key = repository.keyFor(device)
            // Never retry an action. The PC might have acted even if its reply was lost.
            client.command(device.ip, device.fingerprint, device.id, key, action.endpoint)
            _snackbarEvents.emit("${device.name} 已接收指令。")
            delay(4_000)
            checkAfterAction(device, key)
        }
    }

    fun wakeDevice(device: Device) {
        runOnce(device, DeviceStatus.Booting) {
            client.sendWakeOnLan(device.mac, "255.255.255.255").getOrThrow()
            _snackbarEvents.emit("已发送唤醒包，电脑启动后可下拉刷新。")
            delay(6_000)
            checkAfterAction(device, repository.keyFor(device))
        }
    }

    private suspend fun checkAfterAction(device: Device, key: SecretKey): DeviceStatus =
        try {
            statusAt(device, key, device.ip)
            DeviceStatus.Online
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Losing connectivity does not prove the power transition completed.
            DeviceStatus.Offline
        }

    private fun isBusy(device: Device) =
        _uiState.value.statuses[device.id]?.isTransitioning == true

    private fun runOnce(
        device: Device,
        pending: DeviceStatus,
        silent: Boolean = false,
        work: suspend () -> DeviceStatus,
    ): Job? {
        if (isBusy(device) || device !in _uiState.value.devices) return null
        setStatus(device, pending)
        return viewModelScope.launch {
            try {
                setStatus(device, work())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus(device, DeviceStatus.Offline)
                if (!silent) _snackbarEvents.emit("${device.name} · ${e.message ?: "连接失败，请检查网络。"}")
            }
        }
    }

    private fun setStatus(device: Device, status: DeviceStatus) {
        _uiState.update { state ->
            if (state.devices.none { it.id == device.id }) state
            else state.copy(statuses = state.statuses + (device.id to status))
        }
    }
}
