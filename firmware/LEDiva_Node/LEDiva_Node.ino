/*
 * LEDiva_Node.ino  —  ESP32-S3 BLE node for the LEDiva BLE project
 * ---------------------------------------------------------------
 *   - BLE peripheral (GATT server) using Nordic UART Service UUIDs
 *   - Unique name per board: "LEDiva-XXXX" (last 2 bytes of the BT MAC)
 *   - JSON commands on RX  ->  action  ->  ack/status on TX
 *   - Periodic temperature report on TX
 *   - 16-pixel NeoPixel ring on GPIO 7 (see Ring.h / Ring.cpp)
 *
 * Board:     ESP32S3 Dev Module (Arduino core by Espressif, 3.3.x)
 * Libraries: NimBLE-Arduino 2.x, ArduinoJson 7.x, Adafruit NeoPixel >= 1.12.3
 * Serial:    115200 baud
 * Files:     LEDiva_Node.ino, Ring.h, Ring.cpp  (all in the LEDiva_Node folder)
 *
 * Commands (write as text to RX):
 *   Onboard LED
 *   {"cmd":"led","v":1}          LED on  (v:0 = off)
 *   {"cmd":"toggle"}             switch LED
 *   {"cmd":"blink","v":3}        identify: blink blue 3 times (1..20)
 *   Ring  (details in Ring.h)
 *   {"cmd":"ring","op":"on"}     / "off" / "toggle"
 *   {"cmd":"ring","op":"blink","n":5,"ms":250}   n 0 = forever
 *   System
 *   {"cmd":"interval","v":5000}  temp report every 5 s (500..60000 ms)
 *   {"cmd":"status"}             report id, fw, led, ring, interval, uptime
 *   {"cmd":"ping","n":7}         connection test -> {"t":"pong","n":7,"up":...}
 */

#include <NimBLEDevice.h>
#include <ArduinoJson.h>
#include <esp_mac.h>
#include "Ring.h"

// ===================== CONFIG — edit to match your board =====================
// Most ESP32-S3-DevKitC-1 boards have an addressable RGB LED, not a plain LED.
//   USE_RGB_LED 1 -> onboard RGB LED on LED_PIN (48 on most DevKitC-1, 38 on some)
//   USE_RGB_LED 0 -> plain LED + 220-330 ohm resistor from LED_PIN to GND
#define USE_RGB_LED   1
#define LED_PIN       48
// Ring pin / pixel count / brightness are in Ring.h

#define DEFAULT_INTERVAL_MS 2000
#define FW_VERSION          "0.4.0"
// ============================================================================

#define SVC_UUID "6E400001-B5A3-F393-E0A9-E50E24DCCA9E"
#define RX_UUID  "6E400002-B5A3-F393-E0A9-E50E24DCCA9E"
#define TX_UUID  "6E400003-B5A3-F393-E0A9-E50E24DCCA9E"

#define MAX_MSG 200   // bytes, per the project's message format

// ---------- state ----------
static char devId[5];      // e.g. "A1B2"
static char devName[16];   // e.g. "LEDiva-A1B2"

static NimBLECharacteristic* txChar = nullptr;
static volatile bool connected = false;

static bool     ledState     = false;
static uint32_t sendInterval = DEFAULT_INTERVAL_MS;
static uint32_t lastSend     = 0;

// Commands are passed from the BLE task to loop() through a FreeRTOS queue,
// so several commands arriving quickly are all handled (none get dropped).
struct RxMsg { uint16_t len; char data[MAX_MSG + 1]; };
static QueueHandle_t rxQueue;

// ---------- helpers ----------
void sendJson(JsonDocument& doc) {
  if (!connected) return;
  char buf[MAX_MSG + 1];
  size_t n = serializeJson(doc, buf, sizeof(buf));
  if (n == 0 || n >= sizeof(buf)) { Serial.println("TX: message too long, dropped"); return; }
  txChar->setValue((uint8_t*)buf, n);
  txChar->notify();
  Serial.printf("TX: %s\n", buf);
}

void sendError(const char* msg) {
  JsonDocument doc;
  doc["t"]   = "err";
  doc["msg"] = msg;
  sendJson(doc);
}

// ---------- onboard LED ----------
// Drives the LED hardware only (blink uses this without changing ledState).
// Green = normal on; blue = identify blink.
void ledWrite(bool on, bool identify) {
#if USE_RGB_LED
  uint8_t g = (on && !identify) ? 40 : 0;
  uint8_t b = (on && identify)  ? 60 : 0;
  // Same function, renamed in ESP32 core 3.x.
  #if defined(ESP_ARDUINO_VERSION_MAJOR) && ESP_ARDUINO_VERSION_MAJOR >= 3
    rgbLedWrite(LED_PIN, 0, g, b);
  #else
    neopixelWrite(LED_PIN, 0, g, b);
  #endif
#else
  digitalWrite(LED_PIN, on ? HIGH : LOW);
#endif
}

// Identify blink (non-blocking, runs from loop())
static uint8_t  blinkSteps = 0;     // remaining on/off half-cycles
static uint32_t blinkNext  = 0;

void stopBlink() {
  if (blinkSteps) { blinkSteps = 0; ledWrite(ledState, false); }
}

void setLed(bool on) {
  stopBlink();
  ledState = on;
  ledWrite(on, false);
}

void startBlink(uint8_t times) {
  blinkSteps = times * 2;
  blinkNext  = millis();
}

void serviceBlink() {
  if (!blinkSteps || (int32_t)(millis() - blinkNext) < 0) return;
  blinkSteps--;
  bool on = (blinkSteps % 2) == 1;      // on, off, on, off ...
  ledWrite(on, true);
  blinkNext = millis() + 200;
  if (!blinkSteps) ledWrite(ledState, false);  // restore the normal LED state
}

// ---------- command handler (runs in loop(), not in the BLE callback) ----------
void handleCommand(const char* raw, size_t len) {
  Serial.printf("RX: %.*s\n", (int)len, raw);

  JsonDocument in;
  if (deserializeJson(in, raw, len)) { sendError("bad json"); return; }

  const char* cmd = in["cmd"];
  if (!cmd) { sendError("missing cmd"); return; }

  JsonDocument out;
  out["t"]   = "ack";
  out["cmd"] = cmd;

  if (strcmp(cmd, "ping") == 0) {
    // Connection test: answer immediately, echo the sequence number "n"
    out.clear();
    out["t"]  = "pong";
    out["n"]  = in["n"] | 0;
    out["up"] = millis() / 1000;
  }
  else if (strcmp(cmd, "ring") == 0) {
    const char* err = nullptr;
    if (!ringHandle(in, out, err)) { sendError(err); return; }
  }
  else if (strcmp(cmd, "blink") == 0) {
    // Identify this board: blink blue v times (default 3, max 20)
    int v = in["v"] | 3;
    if (v < 1 || v > 20) { sendError("blink 1-20"); return; }
    startBlink(v);
    out["v"] = v;
  }
  else if (strcmp(cmd, "led") == 0) {
    if (!in["v"].is<int>()) { sendError("led needs v 0/1"); return; }
    setLed(in["v"].as<int>() != 0);
    out["v"] = ledState ? 1 : 0;
  }
  else if (strcmp(cmd, "toggle") == 0) {
    setLed(!ledState);
    out["v"] = ledState ? 1 : 0;
  }
  else if (strcmp(cmd, "interval") == 0) {
    uint32_t v = in["v"] | 0;
    if (v < 500 || v > 60000) { sendError("interval 500-60000"); return; }
    sendInterval = v;
    out["v"] = v;
  }
  else if (strcmp(cmd, "status") == 0) {
    out.clear();
    out["t"]   = "status";
    out["id"]  = devId;
    out["fw"]  = FW_VERSION;
    out["led"] = ledState ? 1 : 0;
    ringReport(out);
    out["int"] = sendInterval;
    out["up"]  = millis() / 1000;
  }
  else { sendError("unknown cmd"); return; }

  sendJson(out);
}

// ---------- BLE callbacks ----------
class ServerCB : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer*, NimBLEConnInfo& info) override {
    connected = true;
    Serial.printf("Phone connected: %s\n", info.getAddress().toString().c_str());
  }
  void onDisconnect(NimBLEServer*, NimBLEConnInfo&, int reason) override {
    connected = false;
    Serial.printf("Phone disconnected (reason %d), advertising...\n", reason);
    NimBLEDevice::startAdvertising();
  }
  void onMTUChange(uint16_t mtu, NimBLEConnInfo&) override {
    Serial.printf("MTU now %u\n", mtu);
  }
};

class RxCB : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo&) override {
    // Keep this short: copy the bytes and hand them to loop().
    NimBLEAttValue val = c->getValue();
    RxMsg m;
    m.len = val.length() > MAX_MSG ? MAX_MSG : val.length();
    memcpy(m.data, val.data(), m.len);
    m.data[m.len] = '\0';
    if (xQueueSend(rxQueue, &m, 0) != pdTRUE) {
      Serial.println("RX queue full, command dropped");
    }
  }
};

// ---------- setup / loop ----------
void setup() {
  Serial.begin(115200);
  // With native USB, the port re-appears after reset; wait up to 3 s so early prints aren't lost
  uint32_t t0 = millis();
  while (!Serial && millis() - t0 < 3000) delay(10);
  delay(200);

#if !USE_RGB_LED
  pinMode(LED_PIN, OUTPUT);
#endif
  setLed(false);
  ringBegin();

  rxQueue = xQueueCreate(8, sizeof(RxMsg));

  // Unique name from the Bluetooth MAC address
  uint8_t mac[6];
  esp_read_mac(mac, ESP_MAC_BT);
  snprintf(devId, sizeof(devId), "%02X%02X", mac[4], mac[5]);
  snprintf(devName, sizeof(devName), "LEDiva-%s", devId);

  NimBLEDevice::init(devName);
  NimBLEDevice::setMTU(247);

  NimBLEServer* server = NimBLEDevice::createServer();
  server->setCallbacks(new ServerCB());

  NimBLEService* svc = server->createService(SVC_UUID);
  txChar = svc->createCharacteristic(TX_UUID, NIMBLE_PROPERTY::NOTIFY);
  NimBLECharacteristic* rxChar =
      svc->createCharacteristic(RX_UUID, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR);
  rxChar->setCallbacks(new RxCB());
  svc->start();

  // An advert packet holds only 31 bytes. Flags (3) + the 128-bit service UUID (18)
  // leave no room for "LEDiva-XXXX" (13), so the name goes in the scan response,
  // a second 31-byte packet the phone asks for while scanning.
  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();

  NimBLEAdvertisementData advData;
  advData.setFlags(BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP);
  advData.addServiceUUID(NimBLEUUID(SVC_UUID));
  adv->setAdvertisementData(advData);

  NimBLEAdvertisementData scanData;
  scanData.setName(devName);
  adv->setScanResponseData(scanData);

  bool advOk = adv->start();

  Serial.printf("\n%s  fw %s  (ESP32 core %d.%d.%d)\n", devName, FW_VERSION,
                ESP_ARDUINO_VERSION_MAJOR, ESP_ARDUINO_VERSION_MINOR, ESP_ARDUINO_VERSION_PATCH);
  Serial.printf("BT address: %s\n", NimBLEDevice::getAddress().toString().c_str());
  Serial.println(advOk ? "Advertising started" : "ERROR: advertising failed to start");

  // Two quick blinks = setup finished (handy when the Serial Monitor shows nothing)
  for (int i = 0; i < 2; i++) { setLed(true); delay(150); setLed(false); delay(150); }
}

void loop() {
  RxMsg m;
  while (xQueueReceive(rxQueue, &m, 0) == pdTRUE) {
    handleCommand(m.data, m.len);
  }
  serviceBlink();
  ringService();

  if (connected && millis() - lastSend >= sendInterval) {
    lastSend = millis();
    JsonDocument doc;
    doc["t"] = "temp";
    doc["v"] = round(temperatureRead() * 10) / 10.0;   // chip's internal sensor, not room temp
    sendJson(doc);
  }

  delay(10);
}