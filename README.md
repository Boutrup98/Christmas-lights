# Christmas Lights

A small Android app for Bluetooth Christmas lights that normally use the "Lights App"
(controllers named `LED-4-02-00000000`, `LED-4-01-…` and similar).

Features: on/off, brightness, all 7 effects (pick several to cycle), three daily timers,
sets the controller's clock on connect, remembers your lights and reconnects automatically.

The Bluetooth commands follow the open-source Home Assistant integration
https://github.com/WouterJN/homeassistant-ble-christmas-lights.

## Build option A: GitHub (no computer software needed)

1. Create a new empty repository on github.com.
2. Upload all files from this folder (keep the folder structure, including `.github`).
3. Open the **Actions** tab. The "Build APK" job starts by itself (or press *Run workflow*).
4. When it finishes (about 5 minutes), open the run and download **christmas-lights-apk**.
5. Unzip it on your phone and open the `.apk`. Allow "install unknown apps" when asked.

## Build option B: Android Studio

1. Open this folder in Android Studio.
2. Plug in your phone with USB debugging on and press Run, or use
   *Build → Build APK(s)*.

## Using it

- Close the Lights App first. The controller only accepts one Bluetooth connection.
- Tap **Find lights**, then tap your `LED-…` device.
- Requires Android 8.0 or newer.
