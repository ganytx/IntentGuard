# 一键编译 + ADB 推送安装 + 自动拉起「净流」到真机或模拟器
$ErrorActionPreference = "Stop"
$env:ADB_LIBUSB = "1"
$gradleBin = "$env:TEMP\gradle-8.10.2\gradle-8.10.2\bin\gradle.bat"
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$env:ADB_LIBUSB = "1"

Write-Host "[1/3] Compiling debug APK..."
& $gradleBin assembleDebug --no-daemon
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "[2/3] Checking ADB devices..."
$devs = & $adb devices
Write-Host $devs
if ($devs -notmatch "\tdevice") {
    Write-Error "未检测到已连接的 Android 设备。请插上 USB 线开启 USB 调试，或在手机开发者选项开启「无线调试」后执行 adb connect <IP:端口>。"
    exit 1
}

Write-Host "[3/3] Installing & launching 净流..."
& $adb install -r "app\build\outputs\apk\debug\app-debug.apk"
& $adb shell am start -n com.intentguard.app/.MainActivity
Write-Host "Done!"
