# Project Prompt: ESP32-S3 ↔ Android BLE ↔ MQTT Bridge (LEDiva, up to 5 nodes)

**Role:** You are an embedded and Android developer helping me build a working prototype. Give complete, compilable code, explain the key decisions briefly, and work in small steps I can test as I go.

## Project overview
Up to **5 ESP32-S3 boards** talk to one Android phone over **BLE (GATT)** at the same time. The phone app is a bridge: it uses the phone's internet connection (Wi-Fi or mobile data) to relay data between each ESP32 and my **Mosquitto broker**. **The ESP32s never connect to the broker or the internet themselves.** The Android app is the only MQTT client in this system.

```
LEDiva-D63D ─┐
LEDiva-C3D4 ─┤
LEDiva-E5F6 ─┼─ BLE GATT (NUS-style, one link per board) ─▶ Android app ⇄ MQTT (WSS via Cloudflare, or plain on LAN/Tailscale) ⇄ Mosquitto ⇄ Remote controller
LEDiva-....  ─┤                                             (BLE central for all 5,
LEDiva-....  ─┘                                              one MQTT client)
```

### Why 5 is realistic
- Each ESP32 is a peripheral with **one** connection (the phone), so the firmware does not change for multi-device.
- The phone is the central for all 5 links. Stock Android allows about 7 BLE connections (newer versions and some phones allow more), so 5 leaves headroom for a watch or earbuds. Plan for a phone that may manage only 5–6 in total.
- Message traffic is tiny (JSON < 200 bytes), so bandwidth is not a concern.

## MQTT broker (existing, tested)
- **Mosquitto 2.x** on my office Ubuntu server. Username/password required; anonymous access is off.
- **Internet (default for the app):** `wss://mqtt.example.com:443/mqtt` through a Cloudflare Tunnel. Secure WebSockets only (no plain TCP); TLS is terminated by Cloudflare with a publicly trusted certificate, so Android's default trust store works.
  - **Keepalive ≤ 60 s** (Cloudflare drops idle WebSockets after about 100 s). The app uses **30 s**.
- **Office LAN / Tailscale (optional):** host = server LAN IP, or its Tailscale IP on Tailscale; port 1883; plain MQTT, no TLS. Only usable when the phone is on the office LAN or connected to Tailscale.
- Credentials: a dedicated broker user for the bridge app (e.g. `lediva-bridge`). **The password is never in source code**; it is entered on the app's settings screen and stored encrypted on the phone. For development builds, defaults may come from a git-ignored `secrets.properties` (the Android equivalent of `secrets.h`).
- If Mosquitto ACLs are enabled, the bridge user needs `readwrite lediva/#`.

## ESP32-S3 firmware requirements
- Framework: Arduino IDE with the ESP32 core by Espressif **3.3.x** (do not use 4.0.0 yet: NimBLE-Arduino had init failures with it as of late Nov 2026). Later: PlatformIO or arduino-cli for reproducible release binaries.
- BLE library: **NimBLE-Arduino 2.x**; JSON: **ArduinoJson 7.x**; ring: **Adafruit NeoPixel ≥ 1.12.3**
- Sketch: `firmware/LEDiva_Node.ino` + `firmware/Ring.h` + `firmware/Ring.cpp` (v0.4.0; Phases 1, 2 and 2b combined plus test commands and the NeoPixel ring; v0.2.1 verified advertising + connect as `LEDiva-D63D`)
- **Device name: `LEDiva-XXXX`**, where `XXXX` is the last 2 bytes of the board's Bluetooth MAC in hex. This is the device **ID** used everywhere (app, MQTT topics). Same firmware on every board; no per-board edits.
- Advert packet = flags + 128-bit service UUID; **name goes in the scan response** (they don't fit together in one 31-byte packet). Set explicitly with `setAdvertisementData` / `setScanResponseData`.
- GATT service using the Nordic UART Service UUID layout. This is only a UUID convention; it runs on the ESP32-S3's own radio, and no Nordic hardware is involved. Consider switching to custom LEDiva UUIDs in Phase 7.
  - Service: `6E400001-B5A3-F393-E0A9-E50E24DCCA9E`
  - RX (Write / Write-NR, phone → ESP32): `6E400002-B5A3-F393-E0A9-E50E24DCCA9E`
  - TX (Notify, ESP32 → phone): `6E400003-B5A3-F393-E0A9-E50E24DCCA9E`
- Request an MTU of 247
- Restart advertising automatically after a disconnect
- Command handler from Phase 2 (RX JSON → action → ack on TX), with incoming commands queued (FreeRTOS queue); `status` reply includes `"id"` and `"fw"`
- Test commands (v0.3.0): `{"cmd":"ping","n":N}` → `{"t":"pong","n":N,"up":s}` (answered immediately, for round-trip timing); `{"cmd":"blink","v":3}` → blinks the LED blue v times (1–20) without blocking, then restores the normal LED state
- Print debug output to Serial at 115200 baud
- **NeoPixel ring** (v0.4.0): 16 pixels on **GPIO 7**, brightness 50/255. `{"cmd":"ring","op":"on|off|toggle|blink"}`; blink takes `n` (0 = forever) and `ms`. `status` adds `ring` and `rblk`. See `firmware/SETUP_Ring.md`

## Android app requirements
- Kotlin, Android Studio, min SDK 26, target latest SDK
- BLE: Nordic Android BLE Library (works with any BLE device) — **one `BleManager` instance per board** (each has its own operation queue)
- MQTT: HiveMQ MQTT Client (MQTT 5) — **one MQTT connection** shared by all boards
  - **Default transport: WSS** to `mqtt.example.com`, port 443, path `mqtt`, via `.sslWithDefaultConfig()` + `.webSocketConfig().serverPath("mqtt")`. Needs the extra `com.hivemq:hivemq-mqtt-client-websocket` dependency.
  - **Alternative transport: plain TCP** (LAN/Tailscale, port 1883) chosen in settings
  - **Keepalive 30 s**; automatic reconnect with backoff; clean start off with a session expiry so QoS 1 commands queued during short drops are delivered
  - **Client ID:** `lediva-bridge-<phoneId>`, where `<phoneId>` is a short random ID generated on first launch and stored (unique per install)
  - **Last Will:** `lediva/bridge/<phoneId>/status` = `offline`, retained, QoS 1. After connecting, publish `online` (retained) to the same topic. On a clean shutdown, publish `offline` before disconnecting.
- Permissions: `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`, `INTERNET`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `POST_NOTIFICATIONS`, plus `ACCESS_FINE_LOCATION` for Android 11 and older
- **Device registry:** the user picks which `LEDiva-*` boards belong to this phone (saved list of IDs/MAC addresses). The app only connects to boards in the list, so it never grabs a neighbour's board.
- **Connect one board at a time** (wait for connect → MTU → discovery → notifications enabled before starting the next). Android's stack is unreliable with parallel connection attempts.
- Per-board reconnect with backoff; a dropped board must not affect the others
- **Bridge logic** (see topics below):
  - TX notification from board `<id>` → publish to `lediva/<id>/up`
  - Message on `lediva/<id>/down` → write to that board's RX (board ID matched case-insensitively; every incoming command and the reason for any that aren't forwarded are shown in the app log)
  - Message on `lediva/all/down` → write to every connected board
  - Publish board link state to `lediva/<id>/status` (retained, `online`/`offline`) whenever a BLE link comes up or drops
  - On connect, the log reports whether the broker accepted each subscription (a refusal usually means the ACL)
- Runs in a foreground service (type `connectedDevice`)
- UI: list of boards with per-board BLE status, MQTT status, a message log, and a test-send field per board
- **In-app test controls**
  - Per board: LED On / Off / Toggle, Blink (identify), Status, **Ping** (BLE round-trip ms), **Ping ×10** (ok count + min/avg/max ms); shows LED state, last ping, ok/sent counts
  - "Test all connected boards": Ping all, Ping ×10 all, Blink all, All on, All off, Status all, Reset stats
  - *(Phase 4, written)* BLE tests: app → BLE → board → BLE → app
  - *(Phase 5)* MQTT tests, per board and for all boards:
    - **Broker echo:** app publishes to `lediva/bridge/<phoneId>/echo` and times its own copy coming back (phone ⇄ broker only)
    - **Full-path ping:** app publishes `{"cmd":"ping","n":N}` to `lediva/<id>/down` on the broker; it comes back through the app's own `lediva/+/down` subscription, goes over BLE, and the pong is published to `lediva/<id>/up`, which the app also watches during the test. Times the whole route: phone → broker → phone → board → phone → broker → phone
    - Requires **No Local = false** on these subscriptions (the default), or the broker won't send the app its own messages
    - Results shown next to the BLE result, so a failure points at the link that broke (BLE vs. phone↔broker)
    - A remote MQTT client (e.g. MQTT Explorer) can run the same full-path ping by publishing to `lediva/<id>/down` and watching `lediva/<id>/up`
- Settings screen (not hardcoded): transport (WSS / plain TCP), host, port, WebSocket path, username, password (AES-GCM encrypted with an Android Keystore key), "connect when the app opens"
- Appearance: dark mode — Follow phone / Light / Dark, Material You colours on Android 12+
- Gradle for MQTT: `com.hivemq:hivemq-mqtt-client:1.4.2` + `platform("com.hivemq:hivemq-mqtt-client-websocket:1.4.2")`; packaging excludes `META-INF/INDEX.LIST` and `META-INF/io.netty.versions.properties` (the `packaging { }` block goes directly inside `android { }`, not inside `compileSdk { }`); `INTERNET` permission

## MQTT topic scheme
| Topic | Direction | Notes |
|---|---|---|
| `lediva/<id>/down` | server → board | Commands, e.g. `{"cmd":"led","v":1}`. QoS 1 |
| `lediva/all/down` | server → all boards | Broadcast. QoS 1 |
| `lediva/<id>/up` | board → server | Acks, sensor data, status replies, pongs |
| `lediva/<id>/status` | phone → server | Retained `online`/`offline`: is this board's BLE link up? |
| `lediva/bridge/<phoneId>/status` | phone → server | Retained `online`/`offline`; set to `offline` by the Last Will if the phone drops |
| `lediva/bridge/<phoneId>/echo` | phone → phone | Broker echo test only (Phase 5) |

The app subscribes with `lediva/+/down` (covers per-board and `all`). **Send commands to `…/down`**; `…/up` is only for messages coming from the boards.

**Reading board status:** MQTT allows only one Last Will per connection, so if the phone dies suddenly, the per-board `status` topics can't update themselves. Rule for consumers: a board counts as reachable only if its own status **and** the bridge status are both `online`. When the app reconnects, it republishes the correct state for every board in its registry.

## Message format
- UTF-8 JSON, under 200 bytes
- Fields: `t` (type), `v` (value), optional `id` and `ts`
- Commands use `cmd` (see Phase2_Command_Handler.md, plus `ping`, `blink` and `ring` above). Commands for an output with several actions use `"op"` for the action

## Development phases
Complete one phase at a time and wait for my confirmation before moving on.
1. ESP32 firmware with test data; check with nRF Connect *(done)*
2. ESP32 command handler (RX JSON → GPIO actions) *(done: on/off/toggle/blink verified from the app and over MQTT)*
2b. Unique `LEDiva-XXXX` name per board *(done: LEDiva-D63D advertises and connects)*; test 2+ boards at once
3. Broker check (broker already running): create the bridge user / ACL for `lediva/#`, then use MQTT Explorer over **WSS through Cloudflare** to act as the "app" and the "remote controller": publish to `lediva/D63D/down`, see it on `lediva/#`, and check a retained `status` + Last Will
4. Android app: scan, device registry, connect to **multiple** boards sequentially, show notifications per board, BLE test controls *(done: boards connect, send and receive; see `android/SETUP_Phase4.md`)*
5. Android app: MQTT client (WSS default, plain TCP option) and the two-way, per-board bridge (incl. `all` broadcast and status/LWT), plus MQTT test controls (broker echo, full-path ping) *(done, verified both directions: board → `lediva/<id>/up`, `lediva/<id>/down` → board; HiveMQ client 1.4.2, see `android/SETUP_Phase5.md`; also brought forward: Settings screen with encrypted password, and dark mode: Follow phone / Light / Dark)*
6. Foreground service so BLE + MQTT keep running with the screen off; per-board + MQTT reconnect handling already exists *(code written: `BridgeService` (type connectedDevice) starts when boards or MQTT are switched on and stops when both are off; ongoing notification with live status + Stop; partial wake lock for MQTT keepalives; asks for battery-optimization exemption; START_STICKY + remembered on/off state so the bridge resumes after a restart. See `android/SETUP_Phase6.md`)*
7. Hardening: BLE bonding/encryption, custom UUIDs, broker ACLs per topic, error handling, release firmware binary

## Firmware streamlining (runs alongside the phases above)
F1. NeoPixel ring on GPIO 7: on / off / toggle / blink, ring code split into `Ring.h` / `Ring.cpp` *(code written, fw 0.4.0, see `firmware/SETUP_Ring.md`; needs testing)*
F2. Ring colour and brightness *(next)*
F3. Ring effects and per-pixel control; ring buttons in the app

## My setup and preferences
- I'm new to GATT, so explain BLE concepts in simple terms when they come up
- Broker: Mosquitto 2.x, office Ubuntu server (see "MQTT broker" above)
- Board: ESP32-S3 dev board with onboard RGB LED (`LEDiva-D63D` is the first unit) *[confirm exact model]*
- Sensors/outputs: 16-pixel NeoPixel ring on GPIO 7; *[fill in anything else you'll connect]*
