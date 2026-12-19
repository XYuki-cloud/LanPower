package com.mohammask.lanpower.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.mohammask.lanpower.model.Device
import com.mohammask.lanpower.model.NetworkValidation
import com.mohammask.lanpower.ui.theme.MonoFontFamily
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun AddEditDeviceDialog(
    initialDevice: Device?,
    onProbe: suspend (ip: String) -> String,
    onPair: suspend (ip: String, fingerprint: String, pin: String) -> Unit,
    onEdit: suspend (device: Device) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(initialDevice?.name.orEmpty()) }
    var mac by remember { mutableStateOf(initialDevice?.mac.orEmpty()) }
    var ip by remember { mutableStateOf(initialDevice?.ip.orEmpty()) }
    // Verification and PIN live only in this dialog, bound to the address and certificate.
    var fingerprint by remember(ip) { mutableStateOf<String?>(null) }
    var confirmed by remember(ip, fingerprint) { mutableStateOf(false) }
    var pin by remember(ip, fingerprint, confirmed) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val digest = fingerprint
    val valid = !busy && NetworkValidation.isValidIpv4(ip) && when {
        initialDevice != null -> name.isNotBlank() && (mac.isBlank() || NetworkValidation.isValidMac(mac))
        digest == null -> true
        else -> confirmed && pin.length in 6..12
    }

    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (initialDevice == null) "配对电脑" else "编辑电脑") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (initialDevice == null) {
                    Text("在电脑端的“添加手机”区域设好 PIN，点击“开启配对”，然后在 2 分钟内完成配对。")
                } else {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.take(64) },
                        label = { Text("电脑名称") },
                        enabled = !busy,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = ip,
                    onValueChange = { input ->
                        if (!busy && input != ip) {
                            ip = input.trim()
                            fingerprint = null
                            confirmed = false
                            pin = ""
                            errorMessage = null
                        }
                    },
                    label = { Text("电脑地址（IPv4）") },
                    placeholder = { Text("192.168.1.10") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    enabled = !busy,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("pc_ip"),
                )
                if (initialDevice != null) {
                    Text("修改地址时会用原配对密钥验证电脑。", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = mac,
                        onValueChange = { mac = it.trim() },
                        label = { Text("MAC 地址（仅唤醒时需要）") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        enabled = !busy,
                        isError = mac.isNotBlank() && !NetworkValidation.isValidMac(mac),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Fingerprint(initialDevice.fingerprint)
                } else if (digest != null) {
                    Fingerprint(digest)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = confirmed,
                                enabled = !busy,
                                role = Role.Checkbox,
                                onValueChange = { confirmed = it },
                            )
                            .testTag("confirm_fingerprint"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = confirmed, onCheckedChange = null, enabled = !busy)
                        Text("已核对，和电脑上的 5 组字符完全一致", modifier = Modifier.padding(8.dp))
                    }
                    if (confirmed) {
                        val focus = remember { FocusRequester() }
                        OutlinedTextField(
                            value = pin,
                            onValueChange = { input ->
                                if (input.length <= 12 && input.all { it in '0'..'9' }) pin = input
                            },
                            label = { Text("配对 PIN（6–12 位数字）") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            visualTransformation = PasswordVisualTransformation(),
                            enabled = !busy,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("pair_pin"),
                        )
                        LaunchedEffect(Unit) { focus.requestFocus() }
                    }
                }
                errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } },
        confirmButton = {
            Button(
                modifier = Modifier.testTag("submit_device"),
                enabled = valid,
                onClick = {
                    if (busy) return@Button
                    val address = ip
                    busy = true
                    errorMessage = null
                    scope.launch {
                        try {
                            when {
                                initialDevice != null -> {
                                    onEdit(initialDevice.copy(
                                        name = name.trim(),
                                        ip = address,
                                        mac = NetworkValidation.normalizeMac(mac),
                                    ))
                                    onDismiss()
                                }
                                digest == null -> {
                                    val result = onProbe(address)
                                    if (ip == address) fingerprint = result
                                }
                                confirmed && ip == address && fingerprint == digest -> {
                                    onPair(address, digest, pin)
                                    onDismiss()
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            errorMessage = e.message ?: "连接失败，请检查网络和电脑端配对状态。"
                        } finally {
                            busy = false
                            pin = ""
                        }
                    }
                },
            ) {
                Text(when {
                    busy -> "请稍候…"
                    initialDevice != null -> "保存"
                    digest == null -> "获取指纹"
                    else -> "配对"
                })
            }
        },
    )
}

@Composable
private fun Fingerprint(digest: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text("证书指纹", style = MaterialTheme.typography.labelMedium)
            Text(
                digest.take(20).chunked(4).joinToString(" "),
                fontFamily = MonoFontFamily,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}
