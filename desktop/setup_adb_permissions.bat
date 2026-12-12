@echo off
echo === OmniSync One-Time ADB Setup ===
echo Connect your Android phone/TV via USB or Wi-Fi ADB (adb connect TV_IP:5555).
echo.
adb devices
echo.
echo Granting READ_LOGS, SYSTEM_ALERT_WINDOW, WRITE_SECURE_SETTINGS, and WRITE_SETTINGS...
adb shell pm grant com.omnisync.app android.permission.READ_LOGS
adb shell pm grant com.omnisync.app android.permission.WRITE_SECURE_SETTINGS
adb shell appops set com.omnisync.app SYSTEM_ALERT_WINDOW allow
adb shell appops set com.omnisync.app WRITE_SETTINGS allow
echo.
echo Done! Auto-clipboard and remote device toggles will now work silently in the background.
pause
