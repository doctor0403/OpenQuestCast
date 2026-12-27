# OpenQuestCast

**Free, 100% open-source Meta Quest 3 screen & audio casting app** for **AirPlay 2 TVs (Roku TV, Apple TV, LG, Samsung, Vizio, Sony)**, **Chromecast**, **DLNA**, and **any web browser (WebRTC)** — with **zero paywalls, zero subscriptions, zero accounts, and zero FairPlay DRM binaries**.

> 📖 **Want the full technical story?** Read [HOW_I_BUILT_OPENQUESTCAST.md](HOW_I_BUILT_OPENQUESTCAST.md) for the complete deep-dive on how I built this from scratch and cracked AirPlay 2 screen mirroring + lossless audio on a real Roku TV.

---

## Features

- **AirPlay 2 Screen Mirroring + Lossless Audio (`port 7000`):**
  - Pure open-source HomeKit Pairing (HAP): automatic PIN-less transient pairing (`X-Apple-HKP: 4`) with 4-digit TV PIN fallback (`X-Apple-HKP: 3`).
  - Hardware-accelerated H.264 video (`type 110`) encrypted with **ChaCha20-Poly1305** (`DataStream-Salt<streamConnectionID>`) + 128-byte header AAD + real UDP **NTP `TimingServer`** (`0xD2` → `0xD3`).
  - Live Quest 3 game/media/system audio (`type 96`) via `AudioPlaybackCaptureConfiguration`, packed as lossless 44.1 kHz 16-bit stereo **verbatim ALAC (`ct=2`)** over ChaCha20-Poly1305 UDP RTP without changing your TV volume.
- **Chromecast (`_googlecast._tcp.`):** Cast to Chromecast, Google TV, and Android TV devices.
- **WebRTC Browser Receiver (`http://<quest-ip>:8080`):** Cast directly to any Mac, Windows, Linux, iPad, or phone browser over local Wi-Fi.
- **DLNA / UPnP & Roku Support:** Auto-discovers TVs via mDNS (`NsdManager`) and SSDP, plus **`+ IP` Manual Connect** for any TV IP/port on segmented networks.
- **VR-First Jetpack Compose UI:** Compact single-row top bar with quality selector (`720p 30fps`, `1080p 30fps`, `1080p 60fps`), protocol filters, and a huge multi-column device grid where clicking anywhere on a TV card casts immediately.
- **Android 14+ / Horizon OS Ready:** Uses `MediaProjectionConfig.createConfigForDefaultDisplay()` and a `mediaProjection` foreground service so casting stays alive in the background while you play VR games.

---

## Build & Sideload on Meta Quest 3

### Prerequisites
- JDK 17 (or Android Studio's bundled JBR)
- Android SDK (`compileSdk = 34`, `minSdk = 29`)
- Meta Quest 3 with Developer Mode enabled & `adb`

### 1. Build the APK
```bash
./gradlew assembleDebug
```
*(On macOS with Android Studio installed, prefix with `JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"` if `java` isn't on your default `PATH`.)*

### 2. Install & Launch on Quest 3
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant com.openquestcast.app android.permission.RECORD_AUDIO
adb shell am start -n com.openquestcast.app/.MainActivity
```

### 3. Cast to Your TV
1. Make sure your Quest 3 and TV are on the same Wi-Fi network.
2. Open **OpenQuestCast** on your Quest.
3. Click your TV in the device grid (or tap **`+ IP`** to enter its IP directly) and approve the screen capture prompt.

---

## Project Structure

```text
├── README.md                          # Overview & quickstart
├── HOW_I_BUILT_OPENQUESTCAST.md       # Full deep-dive & AirPlay 2 wire specification
├── LICENSE                            # MIT License
├── build.gradle.kts / settings.gradle.kts / gradle.properties
├── gradlew / gradlew.bat / gradle/    # Gradle wrapper
└── app/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        └── java/com/openquestcast/app/
            ├── MainActivity.kt
            ├── ScreenCaptureService.kt
            ├── ui/                    # CastTheme.kt, CastScreen.kt
            └── casting/               # AirPlay 2 (video+audio), Chromecast, Roku/DLNA, WebRTC, Discovery, Bplist
```

---

## License

Released under the [MIT License](LICENSE). Free and open source forever.
