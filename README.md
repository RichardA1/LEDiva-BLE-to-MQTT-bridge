# LEDiva

Up to five ESP32 LED boards ("LEDivas") controlled from anywhere through MQTT, with an
Android phone as the bridge. The boards talk only Bluetooth LE; the phone app relays
messages between each board and an MQTT broker using the phone's Wi-Fi or mobile data.

```
LEDiva-A1B2 ─┐
LEDiva-C3D4 ─┼─ BLE (one link per board) ─▶ Android app ⇄ MQTT (WSS or TCP) ⇄ broker ⇄ your controller
LEDiva-E5F6 ─┘
```

## Repository layout

| Folder | What's in it |
|---|---|
| [`android/`](android) | **LEDiva Bridge** Android app (Kotlin, Jetpack Compose) |
| [`firmware/LEDiva_Node/`](firmware/LEDiva_Node) | ESP32 firmware (Arduino sketch) |
| [`docs/`](docs) | Project spec and step-by-step setup notes |

## Firmware (ESP32-S3)

- Arduino IDE with **esp32 by Espressif 3.3.x** (not 4.0.x yet)
- Libraries: **NimBLE-Arduino 2.x**, **ArduinoJson 7.x**, **Adafruit NeoPixel ≥ 1.12.3**
- Open `firmware/LEDiva_Node/LEDiva_Node.ino`, choose **ESP32S3 Dev Module**, set
  **USB CDC On Boot: Enabled**, and upload.
- Each board names itself `LEDiva-XXXX` from its Bluetooth address. That ID is used in the
  app and in the MQTT topics. All boards run the same firmware.

Wiring and commands for the 16-pixel ring: [`docs/SETUP_Ring.md`](docs/SETUP_Ring.md).

## Android app

- Open the `android/` folder in Android Studio and run it on a phone (min. Android 8.0).
- In the app: **Settings** → enter your broker (secure WebSockets or plain MQTT), username and
  password. The password is stored encrypted on the phone; there are no credentials in this repo.
- **Scan** → **Add** your boards → **Connect boards** → MQTT **Connect**.
- A foreground service keeps the bridge running with the screen off. Allow the app to run
  without battery restrictions when asked.

Setup notes: [`docs/SETUP_Phase4_Android_BLE.md`](docs/SETUP_Phase4_Android_BLE.md),
[`docs/SETUP_Phase5_MQTT.md`](docs/SETUP_Phase5_MQTT.md),
[`docs/SETUP_Phase6_Background.md`](docs/SETUP_Phase6_Background.md).

## MQTT topics

| Topic | Direction | Payload |
|---|---|---|
| `lediva/<id>/down` | controller → board | JSON command, e.g. `{"cmd":"led","v":1}` |
| `lediva/all/down` | controller → all boards | JSON command |
| `lediva/<id>/up` | board → controller | acks, status, sensor data |
| `lediva/<id>/status` | app → controller | retained `online` / `offline` (BLE link) |
| `lediva/bridge/<phoneId>/status` | app → controller | retained `online` / `offline` (Last Will) |

Send commands to `…/down`; `…/up` only carries messages from the boards.

## Commands (JSON, under 200 bytes)

| Command | Effect |
|---|---|
| `{"cmd":"led","v":1}` / `{"cmd":"led","v":0}` | onboard LED on / off |
| `{"cmd":"toggle"}` | toggle the onboard LED |
| `{"cmd":"blink","v":3}` | identify: blink the LED 3 times |
| `{"cmd":"ring","op":"on"}` / `"off"` / `"toggle"` | NeoPixel ring |
| `{"cmd":"ring","op":"blink","n":5,"ms":250}` | blink the ring (`n` 0 = forever) |
| `{"cmd":"interval","v":5000}` | temperature report every 5 s |
| `{"cmd":"status"}` | report ID, firmware, LED, ring, interval, uptime |
| `{"cmd":"ping","n":7}` | connection test → `{"t":"pong","n":7,...}` |

The full design, including the roadmap, is in [`docs/PROJECT_SPEC.md`](docs/PROJECT_SPEC.md).
