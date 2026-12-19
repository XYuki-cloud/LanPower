# 配对版测试说明

## Windows 和 JVM

在仓库根目录运行以下命令。Windows 测试将测试证书和密钥写在临时目录，结束后清除。临时 Wi-Fi 许可测试只修改未启动监听器的测试进程内存。

```powershell
dotnet run --project windows/Tests
Set-Location android
.\gradlew.bat app:testDebugUnitTest app:assembleDebug app:assembleDebugAndroidTest
Set-Location ..
```

检查 `android/app/build/test-results/testDebugUnitTest` 中的 ProtocolTest 报告。没有构建 Windows 测试 EXE 时，跨端测试会跳过。需要重测 Windows 改动时，可为 Gradle 测试加 `--rerun-tasks --no-build-cache`。

## 隔离 Android 模拟器

只用空白模拟器，避免接触已有配对数据。用指定模拟器序列号安装上一步的调试 APK 和测试 APK。不要向日常使用的设备部署测试 APK。

```powershell
$serial = Read-Host "Test emulator serial"
if ($serial -notmatch '^emulator-[0-9]+$') { throw 'Emulator required' }
adb -s $serial install -r -t android/app/build/outputs/apk/debug/app-debug.apk
adb -s $serial install -r -t android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

在另一终端中运行 `windows\Tests\bin\Debug\net8.0-windows\LanPower.Tests.exe --emulator`。它输出临时回环端口和证书指纹，等待 45 秒。把输出整行粘贴给以下命令。

```powershell
$fixturePort, $fingerprint = (Read-Host "Mock port and fingerprint").Split(' ')
if ($fixturePort -notmatch '^[0-9]+$' -or $fingerprint -notmatch '^[A-F0-9]{64}$') { throw 'Invalid fixture' }
adb -s $serial reverse --no-rebind tcp:18888 "tcp:$fixturePort"
if ($LASTEXITCODE -ne 0) { throw 'Forwarding failed' }
try {
    adb -s $serial shell am instrument -w -e fixturePort 18888 -e fixtureFingerprint $fingerprint com.mohammask.lanpower.trusted.test/androidx.test.runner.AndroidJUnitRunner
} finally {
    adb -s $serial reverse --remove tcp:18888
}
```

在模拟服务的终端输入 `quit`。模拟服务固定使用测试数据，监听回环地址，无法调用系统电源操作。正式程序不会读取测试参数或接受测试用的默认 PIN。

## 本分支的验证范围

- Windows 测试覆盖子网筛选、默认关闭、超时、错误次数、取消、并发配对、独立密钥、指令篡改、旧请求、撤销以及重启后的持久性。
- Kotlin/JVM 连接 Windows 模拟服务，验证证书不符、PIN 错误、未知密钥、四个动作、带认证的 UDP 查找、旧回复和撤销。
- Android 15（API 35）模拟器通过配对、状态查询、Keystore 签名、删除密钥、数据落盘和失败回滚测试。另使用已签名的发布 APK 在模拟器里完成配对、查看在线状态、确认休眠，模拟端记录到对应操作。
- 未在真实手机和路由器之间切换 Wi-Fi，未触发实际睡眠、休眠、重启、关机或网络唤醒。模拟服务无法验证这些硬件动作。
