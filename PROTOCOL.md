# OmniSync Wire Protocol (v1)

## Transport Layers
1. **LAN / Hotspot**:
   - **Discovery**: UDP broadcast on port `45120` (and mDNS/NSD `_omnisync._tcp.local.`)
   - **Data Channel**: TCP on port `45121`
2. **Wi-Fi Direct (`WifiP2pManager`)**:
   - Forms Wi-Fi P2P group; connects over the same TCP port `45121` to the Group Owner IP (`192.168.49.1`).
3. **Bluetooth Classic RFCOMM (SPP)**:
   - Service UUID: `8a4e3f20-6b1c-4d9a-9e2f-7c3b5a1d0e99`
   - Service Name: `OmniSync`
4. **Bluetooth HID Fallback (Input-Only)**:
   - Standard USB/BT HID Report Descriptor (Report ID 1: Keyboard, Report ID 2: Relative Mouse + Wheel) via `BluetoothHidDevice`.

---

## Framing Format (TCP & RFCOMM)
Every message is length-prefixed for zero-copy, stream-safe framing:
```
[4 bytes: big-endian uint32 payload length][N bytes: UTF-8 JSON payload]
```
Maximum payload size: `4 MB` (4,194,304 bytes) to prevent OOM on malformed frames.

---

## Message Types

### 1. Handshake (`hello`)
```json
{
  "type": "hello",
  "device_id": "uuid-string",
  "device_name": "Jeeva-PC",
  "platform": "windows",
  "protocol": 1
}
```

### 2. Heartbeat (`ping` / `pong`)
Sent only when idle for >25s to detect dead sockets without polling:
```json
{"type": "ping", "ts": 1733913000}
{"type": "pong", "ts": 1733913000}
```

### 3. Auto Clipboard Sync (`clip`)
```json
{
  "type": "clip",
  "hash": "sha256-hex-of-text",
  "text": "copied content",
  "origin": "device_id",
  "ts": 1733913000123
}
```
**Loop Prevention**: Receiver computes `sha256(text)`. If `hash == last_received_hash` or `origin == self_device_id`, it ignores the update. When applying to local clipboard, it records `last_received_hash = hash` so the local clipboard listener does not echo it back.

### 4. Mouse Move (`mouse_move`)
Relative delta (coalesced per frame on sender):
```json
{"type": "mouse_move", "dx": 12, "dy": -5}
```

### 5. Mouse Button (`mouse_btn`)
```json
{"type": "mouse_btn", "button": "left|right|middle", "action": "down|up|click"}
```

### 6. Mouse Scroll (`mouse_scroll`)
```json
{"type": "mouse_scroll", "dx": 0, "dy": -3}
```

### 7. Keyboard Text / Key (`key_text`, `key_event`)
```json
{"type": "key_text", "text": "hello"}
{"type": "key_event", "key": "enter|backspace|tab|esc|up|down|left|right|ctrl|alt|shift|win", "action": "down|up|tap"}
```
