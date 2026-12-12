/*
 * Ring.h  —  16-pixel NeoPixel ring for LEDiva_Node
 * --------------------------------------------------
 * Library: Adafruit NeoPixel 1.12.3 or newer (Library Manager)
 *
 * Commands (all use "cmd":"ring" plus an "op"):
 *   {"cmd":"ring","op":"on"}                  ring on (solid)
 *   {"cmd":"ring","op":"off"}                 ring off
 *   {"cmd":"ring","op":"toggle"}              on <-> off (stops a blink)
 *   {"cmd":"ring","op":"blink"}               blink forever, 500 ms on / 500 ms off
 *   {"cmd":"ring","op":"blink","n":5,"ms":250}
 *        n  = number of blinks, 0 = forever (0..1000, default 0)
 *        ms = on time and off time each (50..5000, default 500)
 *        A counted blink returns the ring to the state it was in before.
 *        on / off / toggle stop any blink.
 *
 * Ack: {"t":"ack","cmd":"ring","op":"blink","on":1,"blk":1,"n":5,"ms":250}
 *   on  = 1 if the ring is lit or blinking
 *   blk = 1 while a blink is running
 */
#pragma once
#include <Arduino.h>
#include <ArduinoJson.h>

// ===================== CONFIG =====================
#define RING_PIN         7
#define RING_COUNT       16
#define RING_BRIGHTNESS  50     // 0-255. 50 keeps 16 white pixels near 200 mA (safe on USB power)
// ==================================================

void ringBegin();                          // call once in setup()
void ringService();                        // call every loop(); runs the blink timer
bool ringHandle(JsonDocument& in, JsonDocument& out, const char*& err);  // false = error in err
void ringReport(JsonDocument& out);        // adds "ring" and "rblk" to a status reply
