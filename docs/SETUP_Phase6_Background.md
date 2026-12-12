# LEDiva Bridge — Phase 6 setup (runs in the background)

Builds on Phase 5. No new libraries and no firmware changes.

## 1. Manifest
In `app/src/main/AndroidManifest.xml`:

**a) Add these permissions** next to the others (above `<application`):

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.WAKE_LOCK" />
<uses-permission android:name="android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" />
```

**b) Register the service** inside `<application …>`, next to the `<activity>` block
(not inside it):

```xml
<service
    android:name=".BridgeService"
    android:exported="false"
    android:foregroundServiceType="connectedDevice" />
```

## 2. Source files
In `app/src/main/java/com/modulardiva/ledivabridge/`:

- **Add:** `BridgeService.kt`
- **Replace:** `BoardController.kt`, `MainActivity.kt`, `SettingsStore.kt`

Then **Build → Rebuild Project**.

## 3. How it behaves
- The background service starts when you tap **Connect boards** or MQTT **Connect**, and stops
  when both are off. While it runs there's an ongoing notification, e.g.
  *"2/2 boards connected · MQTT connected"*, with a **Stop** button (turns everything off).
  Tap the notification to open the app.
- It holds a *partial wake lock* (keeps the CPU awake, screen can still turn off) so MQTT
  keepalives continue. Expect somewhat higher battery use while the bridge runs — best on a
  phone that stays plugged in.
- Swiping the app away from Recents does **not** stop the bridge; use **Stop** in the
  notification (or Disconnect boards + MQTT Disconnect in the app).
- If Android kills the app anyway, it restarts the service and the bridge resumes by itself.
  Opening the app also resumes whatever was switched on before.

## 4. First run
1. Open the app. Grant Bluetooth and **Notifications** when asked.
2. A card asks to let LEDiva Bridge run **without battery restrictions** → **Allow**.
   Without this, Android's battery saving (Doze) can pause the network after the screen has
   been off a while, and the broker would mark the bridge offline.
3. Connect boards and MQTT as before. The notification appears.

Some phones (Samsung, Xiaomi, OnePlus and others) have extra battery managers of their own.
If the bridge still stops in the background, set the app's battery setting to
**Unrestricted** (Settings → Apps → LEDiva Bridge → Battery), and on Samsung remove it from
**Sleeping apps / Deep sleeping apps**.

## 5. Test
1. Connect boards and MQTT, then turn the screen off and leave it for **15 minutes or more**.
2. From MQTT Explorer, publish `{"cmd":"toggle"}` to `lediva/D63D/down`. The LED should
   toggle and the ack should appear on `lediva/D63D/up`. `lediva/bridge/<phoneId>/status`
   should still be `online`.
3. Swipe the app away from Recents and repeat step 2. It should still work.
4. Power-cycle a board while the screen is off. It should reconnect by itself within a few
   seconds, and `lediva/D63D/status` should go `offline` → `online`.
5. Tap **Stop** in the notification: the notification disappears, the boards disconnect and
   `lediva/bridge/<phoneId>/status` becomes `offline`.
