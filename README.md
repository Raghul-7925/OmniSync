# OmniSync

Personal cross-device **Auto-Clipboard Sync**, **High-Speed File Sharing**, **Remote Input (Trackpad / Keyboard / Numpad / Media)**, and **Driverless Bluetooth HID** suite for **Windows**, **Linux**, **Android**, and **Android TV**.

---

## Features

- **Multi-Transport Connectivity**:
  - **Local LAN / Wi-Fi Hotspot** (TCP `:45121` + UDP discovery `:45120`, auto-upgrades Bluetooth connections to faster Wi-Fi/Hotspot TCP when available).
  - **Wi-Fi Direct** (`WifiP2pManager`, with customizable group passphrase defaulting to `00000000`).
  - **Bluetooth Classic RFCOMM** (SPP) with automatic failover when Wi-Fi disconnects.
  - **Driverless Bluetooth HID** (`BluetoothHidDevice` Keyboard + Mouse + Consumer Control Media/Volume/Back/Home) for **Android TV** & PCs without installing any client app.
- **Automatic Clipboard Sync**:
  - **Windows / Linux Desktop**: Event-driven `WM_CLIPBOARDUPDATE` listener (`0%` idle CPU) with retained 50-item clipboard log & 1-click Copy.
  - **Android**: Accessibility copy-event + selection-collapse detection, `READ_LOGS` watcher, **Copy to OmniSync** floating text-selection menu (`ACTION_PROCESS_TEXT`), Quick Settings tile, and persisted 50-item clipboard history.
  - SHA-256 deduplication & origin tracking prevent echo loops.
- **High-Speed File Sharing**:
  - 256 KB chunked transfer with live progress & completion notifications.
  - **Windows Explorer**: Right-click → **Share / Send via OmniSync** and **Send to → OmniSync**.
  - **Android**: Floating Share Sheet dialog (`ShareTargetActivity`) sends directly over your current app without switching apps.
- **Remote & Android TV Support**:
  - Trackpad, QWERTY, resizable Numpad, and **Media** remote (Mute, Vol +/-, Prev/Next, D-Pad, Play/Pause, Back, Home, Remote Toggles).
  - Android TV Leanback launcher support, TV-only boot auto-start (`BootReceiver`), and D-Pad-safe navigation.

---

## Repository Structure

```text
OmniSync/
├── android/                        # Kotlin + Jetpack Compose Android & Android TV app
│   ├── app/src/main/
│   │   ├── AndroidManifest.xml
│   │   ├── java/com/omnisync/app/
│   │   │   ├── clipboard/          # AutoClipboardEngine, ClipboardStore, Accessibility & ProcessText
│   │   │   ├── hid/                # BluetoothHidController (Keyboard + Mouse + Consumer Media HID)
│   │   │   ├── protocol/           # OmniPacket framing & SHA-256 helpers
│   │   │   ├── service/            # OmniSyncService & Android TV BootReceiver
│   │   │   ├── transport/          # LAN, Hotspot, Wi-Fi Direct & BT RFCOMM TransportManager
│   │   │   └── ui/                 # MainActivity & floating ShareTargetActivity
│   │   └── res/
│   ├── build.gradle.kts
│   └── settings.gradle.kts
├── desktop/                        # Windows & Linux High-DPI CustomTkinter Desktop Agent
│   ├── agent.py
│   ├── omnisync.ico
│   ├── requirements.txt
│   ├── run_windows.bat
│   ├── setup_adb_permissions.bat
│   └── web_ui.py
├── linux/                          # Linux desktop installer & XDG .desktop launcher
│   ├── install.sh
│   └── omnisync.desktop
├── .github/workflows/release.yml   # Automated Windows, Linux & Android builds
├── PROTOCOL.md                     # Wire framing & packet specification
└── README.md
```

---

## Downloads & Installation (Releases)

Grab the prebuilt binaries from the **[Releases](../../releases)** page:

### 1. Windows (`OmniSync.exe`)
1. Download `OmniSync.exe` from Releases and run it once (accept the UAC prompt).
2. It automatically registers:
   - Silent background startup at login with Administrator privileges (`schtasks /tn OmniSync`).
   - Windows Explorer context menu (**Share / Send via OmniSync** and **Send to → OmniSync**).

### 2. Android & Android TV (`OmniSync.apk`)
1. Download `OmniSync.apk` from Releases and install it on your phone (and optionally on Android TV).
2. *(Optional, one-time ADB for background clipboard/settings permissions)*:
   ```bash
   adb shell pm grant com.omnisync.app android.permission.READ_LOGS
   adb shell pm grant com.omnisync.app android.permission.WRITE_SECURE_SETTINGS
   ```
3. For **Android TV** without installing anything on the TV: tap **Make Discoverable for TV (300s)** in **Devices → Bluetooth** and pair from **TV Settings → Remotes & Accessories → Add accessory**.

### 3. Linux (`OmniSync-Linux.tar.gz`)
```bash
tar -xzf OmniSync-Linux.tar.gz
cd OmniSync-Linux
./linux/install.sh
omnisync
```

---

## Building from Source

- **Windows `.exe`**:
  ```bat
  cd desktop
  pip install pyinstaller customtkinter pillow pyperclip
  pyinstaller --noconfirm --onefile --windowed --uac-admin --name OmniSync --icon omnisync.ico --add-data "omnisync.ico;." --collect-all customtkinter agent.py
  ```
- **Android `.apk`**:
  ```bash
  cd android
  ./gradlew assembleDebug
  ```
