# LEDiva Bridge — Phase 4 setup (BLE only)

## 1. Create the project
Android Studio → **New Project → Empty Activity** (the Jetpack Compose one).
- Name: `LEDiva Bridge`
- Package name: `com.modulardiva.ledivabridge`
- Minimum SDK: **API 26**
- Build configuration language: Kotlin DSL

Let it finish syncing, and run it once on your phone so you know the empty app works.

## 2. Add the Nordic BLE library
In `app/build.gradle.kts`, inside `dependencies { ... }`, add:

```kotlin
implementation("no.nordicsemi.android:ble:2.10.2")
```

Click **Sync Now**.

## 3. Add the permissions
Open `app/src/main/AndroidManifest.xml`. Paste this **above** the `<application` line
(the file already declares `xmlns:tools` at the top):

```xml
<!-- Android 11 and older -->
<uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" android:maxSdkVersion="30" />

<!-- Android 12 and newer -->
<uses-permission
    android:name="android.permission.BLUETOOTH_SCAN"
    android:usesPermissionFlags="neverForLocation"
    tools:targetApi="s" />
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />

<uses-feature android:name="android.hardware.bluetooth_le" android:required="true" />
```

## 4. Drop in the source files
Copy the five `.kt` files into
`app/src/main/java/com/modulardiva/ledivabridge/`
and let `MainActivity.kt` **replace** the one the template made:

- `Uuids.kt` — the board's service/characteristic IDs
- `BoardRegistry.kt` — saves which boards are yours
- `LedivaBleManager.kt` — one BLE connection to one board
- `BoardController.kt` — scanning, connecting one by one, retries, log
- `MainActivity.kt` — permissions and the screen

The template's `ui/theme` folder can stay; it's just unused for now.

## 5. Test
1. Power your board(s). Make sure nRF Connect is **not** connected to them (a board accepts one connection).
2. Run the app → **Grant permission** → **Scan**. `LEDiva-D63D` should appear under *Nearby*. Tap **Add**.
3. Tap **Connect all**. The board goes Connecting → **Ready**, and the log shows `←` temperature messages every 2 s.
4. Tap **Toggle** (LED changes), **Status** (reply with `"id":"D63D"`), or type any command and tap **Send**.
5. Reset the board: it shows Disconnected, then reconnects by itself within a few seconds.
6. **Test controls** (needs firmware 0.3.0 or newer on the boards):
   - Per board: **On / Off / Toggle**, **Blink** (blinks blue 3× so you can see which board is which), **Ping** (BLE round-trip time), **Ping ×10** (pass count and min/avg/max ms), **Status**.
   - *Test all connected boards* card: the same tests on every Ready board at once, plus **Reset stats**.
   - A healthy link answers 10/10 pings, typically in a few tens of ms.
7. With 2+ boards: add them all, **Connect all**, and check that each one connects in turn and that resetting one doesn't affect the others.

On Android 11 or older, Location must also be switched on in quick settings, or scans find nothing.
