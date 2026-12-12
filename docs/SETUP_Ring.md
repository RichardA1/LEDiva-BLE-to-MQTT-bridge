# Firmware F1: NeoPixel ring (on / off / toggle / blink)

Firmware **0.4.0**. This is the first step of the firmware streamlining section. The ring code lives in its own files, so `LEDiva_Node.ino` stays focused on BLE and command routing.

## Files (all in one sketch folder named `LEDiva_Node`)
| File | What it holds |
|---|---|
| `LEDiva_Node.ino` | BLE, command queue, command router, status, temperature |
| `Ring.h` | Ring settings (pin, pixel count, brightness) and the ring's functions |
| `Ring.cpp` | Ring state and the non-blocking blink timer |

The Arduino IDE shows `Ring.h` and `Ring.cpp` as extra tabs when they are in the same folder as the `.ino`.

## New library
In *Manage Libraries*, install **Adafruit NeoPixel** (version 1.12.3 or newer; older versions don't work with ESP32 core 3.x).

## Wiring (16-pixel ring)
| Ring pad | Connect to |
|---|---|
| DIN / IN | **GPIO 7**, ideally through a 330–470 Ω resistor |
| 5V / VCC | **5V** pin (USB power) |
| GND | **GND**. It must share ground with the ESP32 |

- A 100–1000 µF capacitor across the ring's 5V and GND helps against flicker and power spikes.
- The ESP32 sends 3.3 V data to a 5 V ring. This usually works. If you see random colours or flicker, add a level shifter (e.g. 74AHCT125).
- Power: with `RING_BRIGHTNESS` at 50 (of 255), all 16 pixels white draw about 200 mA, which is safe on USB. At full brightness the ring can draw nearly 1 A, so it would need its own 5 V supply.

## Commands
| Send on RX | What happens | Ack on TX |
|---|---|---|
| `{"cmd":"ring","op":"on"}` | Ring on (white) | `{"t":"ack","cmd":"ring","op":"on","on":1,"blk":0}` |
| `{"cmd":"ring","op":"off"}` | Ring off | `{"t":"ack","cmd":"ring","op":"off","on":0,"blk":0}` |
| `{"cmd":"ring","op":"toggle"}` | On ↔ off. If it's blinking, it turns off | `...,"on":1/0,"blk":0}` |
| `{"cmd":"ring","op":"blink"}` | Blink forever, 500 ms on / 500 ms off | `...,"n":0,"ms":500,"on":1,"blk":1}` |
| `{"cmd":"ring","op":"blink","n":5,"ms":250}` | Blink 5 times, 250 ms on / 250 ms off, then go back to the previous on/off state | `...,"n":5,"ms":250,...}` |

- `n` = number of blinks, `0` = forever (0–1000). `ms` = on time and off time each (50–5000).
- `on`, `off` and `toggle` stop any blink.
- `status` now also returns `"ring":0/1` (lit or blinking) and `"rblk":0/1` (blinking).
- Errors: `ring needs op`, `ring op: on/off/toggle/blink`, `ring blink n 0-1000`, `ring blink ms 50-5000`.
- The onboard LED commands (`led`, `toggle`, `blink`) are unchanged, so the app's existing buttons still work.

## Over MQTT
The app forwards any JSON on `lediva/<id>/down` to the board, so the ring already works from MQTT Explorer with no app changes:
- Topic `lediva/D63D/down`, payload `{"cmd":"ring","op":"blink","n":3}`
- Topic `lediva/all/down`, payload `{"cmd":"ring","op":"off"}` turns off every ring

## Tests
1. Flash the board. At boot the ring wipes blue once, then goes dark. If it stays dark, check DIN is on GPIO 7, the shared GND, and the 5 V supply.
2. In the app's test-send field (or nRF Connect, TEXT format), send each command above and check the ack.
3. Send `{"cmd":"ring","op":"on"}`, then `{"cmd":"ring","op":"blink","n":3}`. It should blink 3 times and stay **on**.
4. Send `{"cmd":"ring","op":"blink"}`, then `{"cmd":"ring","op":"toggle"}`. It should stop blinking and turn off.
5. Send `{"cmd":"status"}` and check the `ring` and `rblk` fields.
6. Send `{"cmd":"ring","op":"blink","ms":10}` → `{"t":"err","msg":"ring blink ms 50-5000"}`.

## Next steps (planned)
- Colour (`"c":"#RRGGBB"`) and brightness commands
- Per-pixel control and effects (spin, breathe, rainbow)
- Ring buttons in the Android app
