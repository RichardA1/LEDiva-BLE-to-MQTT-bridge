# LEDiva Bridge — Phase 5 setup (MQTT + dark mode)

Builds on the Phase 4 project. Firmware: keep 0.3.0 or newer on the boards (needed for ping/blink).

## 1. Gradle: add the MQTT client
In `app/build.gradle.kts`:

Inside `dependencies { ... }` add:

```kotlin
implementation("com.hivemq:hivemq-mqtt-client:1.4.2")
implementation(platform("com.hivemq:hivemq-mqtt-client-websocket:1.4.2"))
```

Inside `android { ... }` add (the MQTT library's networking parts ship duplicate files that otherwise break the build):

```kotlin
packaging {
    resources {
        excludes += setOf(
            "META-INF/INDEX.LIST",
            "META-INF/io.netty.versions.properties",
        )
    }
}
```

Click **Sync Now**.

Only if you later turn on `isMinifyEnabled = true` for release builds, add this line to `app/proguard-rules.pro`:

```
-keepclassmembernames class io.netty.** { *; }
```

## 2. Manifest: internet permission
In `AndroidManifest.xml`, next to the Bluetooth permissions:

```xml
<uses-permission android:name="android.permission.INTERNET" />
```

## 3. Source files
In `app/src/main/java/com/modulardiva/ledivabridge/`:

- **Add:** `Theme.kt`, `SettingsStore.kt`, `MqttBridge.kt`, `SettingsScreen.kt`
- **Replace:** `BoardController.kt`, `MainActivity.kt`
- Unchanged: `Uuids.kt`, `BoardRegistry.kt`, `LedivaBleManager.kt`

Then **Build → Rebuild Project**.

## 4. Broker user
Use a dedicated Mosquitto user for the app (e.g. `lediva-bridge`). If ACLs are on, it needs:

```
user lediva-bridge
topic readwrite lediva/#
```

## 5. Test
1. Open the app → **Settings**.
   - Appearance: Follow phone / Light / Dark (applies immediately).
   - Broker: *Internet: secure WebSockets*, host `mqtt.example.com`, port `443`, path `mqtt`, your username and password → **Save**.
2. On the main screen, MQTT card → **Connect**. It should show **● Connected**.
3. In MQTT Explorer (subscribed to `lediva/#`) you should see:
   - `lediva/bridge/<phoneId>/status` = `online` (retained)
   - after **Connect boards**: `lediva/D63D/status` = `online` (retained)
   - `lediva/D63D/up` with the temperature messages from the board
4. From MQTT Explorer, publish `{"cmd":"toggle"}` to `lediva/D63D/down` → the LED toggles and the ack appears on `lediva/D63D/up`. The app log shows it as `→ [mqtt] …`.
   Publish to `lediva/all/down` to reach every connected board.
5. In-app tests:
   - MQTT card **Echo ×10**: phone ⇄ broker only.
   - Board card **BLE ×10**: phone ⇄ board only.
   - Board card **MQTT ×10**: phone → broker → phone → board → phone → broker → phone.
   If MQTT fails while Echo and BLE pass, the bridge logic is at fault; if Echo fails, it's the phone↔broker link.
6. Last Will: with MQTT connected, force-stop the app (Settings → Apps → LEDiva Bridge → Force stop) or switch on airplane mode. Within about 45 s (1.5 × the 30 s keepalive) the broker sets `lediva/bridge/<phoneId>/status` to `offline`.

The MQTT connection lives while the app is open. Keeping it (and the BLE links) running with the screen off is Phase 6 (foreground service).
