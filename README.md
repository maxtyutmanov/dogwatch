# Dogwatch

Turn an old Android phone left at home into a private remote device you can reach from a browser:

- 📹 live camera stream: MJPEG now (M1), WebRTC with audio later (M4)
- ✉️ read SMS, with new messages appearing live (M2)
- 🔔 read push notifications: *M3*

The phone runs a small agent app that serves a web UI and API. You reach it securely
from anywhere over [Tailscale](https://tailscale.com), with no cloud backend and no open ports.
See **[docs/DESIGN.md](docs/DESIGN.md)** for the full design.

**Status: Milestone 2 (SMS).** It covers pairing, the device status page, the setup screen on the phone,
the camera-after-reboot test, the **Live** tab (live picture from the phone's camera, back/front, Low/HD,
torch, rotation, snapshots) and the **Messages** tab (the phone's text messages, read-only, with contact
names if allowed and new messages appearing live). Notifications is a placeholder.

## Repository layout

| Path | What |
|------|------|
| `agent-android/core` | Pure Kotlin: HTTP/WebSocket server (Ktor), pairing and sessions, camera hub and MJPEG streaming, SMS service, audit log, models. Unit-tested on the JVM. |
| `agent-android/devserver` | Runs the server on a laptop with fake phone data, a test-pattern camera and sample SMS (a new one every 45 s; `DOGWATCH_FAKE_SMS_MS` changes that). |
| `agent-android/app` | The Android app: foreground service, setup screen, device status, Camera2 driver, SMS reader, camera probe. |
| `web` | The viewer web UI (Preact + TypeScript + Vite), bundled into the APK. |
| `docs/DESIGN.md` | Architecture and milestones. |

## Install on the home phone

1. **Get the APK.** Every push builds one in GitHub Actions: open the latest **CI** run →
   *Artifacts* → `dogwatch-agent-debug-apk`. Or build it yourself (see below).
2. **Install it from a computer** with USB debugging enabled on the phone:
   ```sh
   adb install -r app-debug.apk
   ```
   **Don't install by opening the APK on the phone.** Google Play Protect blocks apps that ask for
   SMS access (and, from M3, notification access) when they're installed from a browser, chat app
   or file manager. The dialog says *"App blocked to protect your device"*. Android 13 also blocks some
   settings for apps installed that way. Installing with `adb` avoids both.
   - **USB:** *Settings → About phone →* tap *Build number* 7 times, then turn on
     *Developer options → USB debugging*, connect the phone and accept the prompt.
   - **No cable (Android 11+):** *Developer options → Wireless debugging → Pair device with pairing code*,
     then on a computer on the same Wi-Fi: `adb pair <ip>:<pairing-port>` (enter the code),
     `adb connect <ip>:<port>`, `adb install -r app-debug.apk`.
   - If `adb install` says the package conflicts or signatures don't match, a build signed with another
     key is already installed: `adb uninstall io.github.maxtyutmanov.dogwatch` first, or set up the
     stable signing key below so that updates install in place.
3. **Install Tailscale** on the phone, sign in, and turn on *Always-on VPN*
   (Settings → Network → VPN → Tailscale ⚙).
4. **Open Dogwatch** and work through the checklist: camera, microphone, SMS, contacts (optional),
   notifications, battery *Unrestricted*, and *Pause app activity if unused* off.
5. **On your laptop or phone,** sign in to Tailscale with the same account and scan the QR code
   shown by Dogwatch. The Live view opens.

### Test the camera after a reboot (M0 spike)

Reboot the phone and, if it has a screen lock, unlock it once. Wait about 30 seconds, then open the
web UI → **Status → Camera after restart**. `Camera opened · started at boot` means the camera can
be used after a reboot without anyone touching the phone. If the Live tab says *Android blocked the
camera* after a reboot, opening Dogwatch on the phone once fixes it. Please report that case, since a
proper workaround depends on it.

## Develop

Requirements: JDK 17+, Node 22+. The Android SDK is needed only for `:app`.

```sh
# Web UI
cd web && npm ci && npm run build

# Agent core: unit tests, and a dev server with fake phone data and a test-pattern camera
cd agent-android
./gradlew :core:test
DOGWATCH_TOKEN=dev ./gradlew :devserver:run   # then open http://localhost:8080/#pair=dev

# Live-reloading UI against the dev server (or a real phone: DOGWATCH_AGENT=http://100.x.y.z:8080)
cd web && npm run dev

# Android APK (needs ANDROID_HOME or local.properties sdk.dir)
cd agent-android && ./gradlew :app:assembleDebug
```

Without an Android SDK, Gradle builds only `:core` and `:devserver`.

### Stable signing key

CI signs the APK with a fresh debug key on every run. Android refuses to install an update signed
with a different key, so you would have to uninstall the app first and lose the pairing and
permissions. To avoid that, give CI a fixed debug key once:

```sh
keytool -genkeypair -keystore debug.keystore -storepass android -alias androiddebugkey \
  -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
base64 -w0 debug.keystore   # add the output as repository secret DEBUG_KEYSTORE_BASE64
```

Keep `debug.keystore` out of the repository.
