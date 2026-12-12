#include "Ring.h"
#include <Adafruit_NeoPixel.h>

static Adafruit_NeoPixel strip(RING_COUNT, RING_PIN, NEO_GRB + NEO_KHZ800);

// Colour for "on". Fixed white for now; colour/brightness commands come next.
static uint8_t colR = 255, colG = 255, colB = 255;

static bool     baseOn    = false;  // on/off state outside of a blink
static int32_t  blinkLeft = 0;      // steps left; -1 = forever, 0 = not blinking
static uint16_t blinkMs   = 500;
static uint32_t blinkNext = 0;
static bool     blinkLit  = false;

static void paint(bool lit) {
  if (lit) strip.fill(strip.Color(colR, colG, colB));
  else     strip.clear();
  strip.show();                     // ~0.5 ms for 16 pixels
}

static bool blinking() { return blinkLeft != 0; }

static void setOn(bool on) {
  blinkLeft = 0;
  baseOn = on;
  paint(on);
}

static void startBlink(uint16_t n, uint16_t ms) {
  blinkMs   = ms;
  blinkLeft = n ? (int32_t)n * 2 : -1;   // each blink = an "on" step and an "off" step
  blinkLit  = true;
  paint(true);
  blinkNext = millis() + ms;
}

void ringBegin() {
  strip.begin();
  strip.setBrightness(RING_BRIGHTNESS);
  // Quick wipe at boot so you can see the wiring works (~320 ms)
  for (int i = 0; i < RING_COUNT; i++) {
    strip.setPixelColor(i, strip.Color(0, 0, 255));
    strip.show();
    delay(20);
  }
  paint(false);
}

void ringService() {
  if (!blinkLeft || (int32_t)(millis() - blinkNext) < 0) return;
  blinkNext = millis() + blinkMs;
  if (blinkLeft > 0 && --blinkLeft == 0) {   // counted blink finished
    paint(baseOn);
    return;
  }
  blinkLit = !blinkLit;
  paint(blinkLit);
}

bool ringHandle(JsonDocument& in, JsonDocument& out, const char*& err) {
  const char* op = in["op"];
  if (!op) { err = "ring needs op"; return false; }

  if      (strcmp(op, "on")  == 0) setOn(true);
  else if (strcmp(op, "off") == 0) setOn(false);
  else if (strcmp(op, "toggle") == 0) setOn(!(baseOn || blinking()));
  else if (strcmp(op, "blink") == 0) {
    int n  = in["n"]  | 0;
    int ms = in["ms"] | 500;
    if (n < 0 || n > 1000)    { err = "ring blink n 0-1000";   return false; }
    if (ms < 50 || ms > 5000) { err = "ring blink ms 50-5000"; return false; }
    startBlink(n, ms);
    out["n"]  = n;
    out["ms"] = ms;
  }
  else { err = "ring op: on/off/toggle/blink"; return false; }

  out["op"]  = op;
  out["on"]  = (baseOn || blinking()) ? 1 : 0;
  out["blk"] = blinking() ? 1 : 0;
  return true;
}

void ringReport(JsonDocument& out) {
  out["ring"] = (baseOn || blinking()) ? 1 : 0;
  out["rblk"] = blinking() ? 1 : 0;
}
