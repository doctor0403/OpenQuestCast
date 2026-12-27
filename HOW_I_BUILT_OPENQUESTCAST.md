# How I Built OpenQuestCast: Free, Open-Source Meta Quest 3 Casting to Any TV (Including Roku AirPlay 2 — Zero Paywalls, Zero FairPlay)

> *"I got tired of paying subscriptions just to mirror my own Quest 3 headset onto my own 50-inch Roku TV in my living room. So I built **OpenQuestCast** — completely free, 100% open source, no paywalls, no accounts, no proprietary closed binaries, and it works directly with AirPlay 2 TVs, Chromecast, Roku, DLNA, and any web browser."*

---

## Table of Contents

1. [Why I Built This](#1-why-i-built-this)
2. [What OpenQuestCast Actually Does](#2-what-openquestcast-actually-does)
3. [The Full System Architecture](#3-the-full-system-architecture)
4. [Capturing the Meta Quest 3 Display Properly (Android 14+ / Horizon OS)](#4-capturing-the-meta-quest-3-display-properly-android-14--horizon-os)
5. [Discovering Every TV on the Wi-Fi Network](#5-discovering-every-tv-on-the-wi-fi-network)
6. [The Hardest Part: Cracking AirPlay 2 Screen Mirroring on a Real Roku TV](#6-the-hardest-part-cracking-airplay-2-screen-mirroring-on-a-real-roku-tv)
   - [Step 1: Interrogate the TV (`/info`) and Decode the Feature Bitmask](#step-1-interrogate-the-tv-info-and-decode-the-feature-bitmask)
   - [Step 2: Checking `/fp-setup` — Proving No FairPlay DRM Is Needed](#step-2-checking-fp-setup--proving-no-fairplay-drm-is-needed)
   - [Step 3: Building HomeKit Pairing (HAP) From Scratch](#step-3-building-homekit-pairing-hap-from-scratch)
   - [Step 4: The Infamous Black Screen Mystery](#step-4-the-infamous-black-screen-mystery)
   - [Step 5: Isolating Every Protocol Layer With a Live Test Probe](#step-5-isolating-every-protocol-layer-with-a-live-test-probe)
   - [Breakthrough #1: Real UDP NTP Clock Synchronization (`TimingServer`)](#breakthrough-1-real-udp-ntp-clock-synchronization-timingserver)
   - [Breakthrough #2: Exact RTSP Order (`RECORD` Before `SETUP #2`)](#breakthrough-2-exact-rtsp-order-record-before-setup-2)
   - [Breakthrough #3: The HAP-Encrypted Event Channel (`eventPort`)](#breakthrough-3-the-hap-encrypted-event-channel-eventport)
   - [Breakthrough #4: Paired AirPlay 2 Video Uses ChaCha20-Poly1305 (`DataStream-Salt`), NOT Zero-Key AES](#breakthrough-4-paired-airplay-2-video-uses-chacha20-poly1305-datastream-salt-not-zero-key-aes)
   - [Breakthrough #5: Strict `VideoConfig` (`opcode=1`) Header Rules & No B-Frames](#breakthrough-5-strict-videoconfig-opcode1-header-rules--no-b-frames)
   - [The Moment the Color Bars Lit Up My 50-Inch TV](#the-moment-the-color-bars-lit-up-my-50-inch-tv)
7. [Complete AirPlay 2 Screen Mirroring Wire Specification Reference](#7-complete-airplay-2-screen-mirroring-wire-specification-reference)
8. [The Other Casting Protocols Built Into OpenQuestCast](#8-the-other-casting-protocols-built-into-openquestcast)
9. [Designing a VR-First UI That Doesn't Waste Half the Screen](#9-designing-a-vr-first-ui-that-doesnt-waste-half-the-screen)
10. [Lessons Learned & Traps I Ran Into](#10-lessons-learned--traps-i-ran-into)
11. [How to Build, Sideload, and Run OpenQuestCast Yourself](#11-how-to-build-sideload-and-run-openquestcast-yourself)
12. [Open-Source Roadmap (What's Next)](#12-open-source-roadmap-whats-next)

---

## 1. Why I Built This

If you own a Meta Quest 3 and want to throw your VR view up on your living room TV so friends or family can watch what you're playing, you quickly hit a wall:

- Meta's built-in casting only supports a tiny subset of targets (the Meta mobile app, a browser signed into your Meta account, or select Chromecast devices).
- If you have a **Roku TV**, **Apple TV**, **LG/Samsung AirPlay 2 TV**, or a **DLNA Smart TV**, you're basically told to go buy a paid third-party casting app — and most of those apps lock real streaming behind paywalls, subscriptions, time limits, or closed proprietary native binaries.

I didn't want a trial timer. I didn't want a subscription. I didn't want a hacked/repackaged commercial APK with store entitlement checks or proprietary DRM blobs. I wanted a **clean, free, 100% open-source Android/Quest app** written in Kotlin and Jetpack Compose that anyone can build from source, sideload onto their Quest, and use forever on any TV in their house.

That's **OpenQuestCast** (`com.openquestcast.app`).

---

## 2. What OpenQuestCast Actually Does

OpenQuestCast runs natively on the Meta Quest 3 (Android 14 / Horizon OS) and lets you cast your headset display over local Wi-Fi with zero cloud servers and zero accounts:

| Protocol | Target Devices | Transport & Encoding |
| :--- | :--- | :--- |
| **AirPlay 2 Mirroring + Audio** | Roku TVs (Roku OS 9.4–16+), Apple TV, LG/Samsung/Vizio/Sony AirPlay 2 Smart TVs | HAP SRP-6a / Ed25519 + RTSP + UDP NTP `TimingServer` + hardware H.264 AVCC (`type 110`, ChaCha20-Poly1305 `DataStream-Salt`) + lossless 44.1kHz stereo ALAC audio (`type 96`, ChaCha20-Poly1305 `shk`) |
| **Chromecast** | Google TV, Android TV, Chromecast dongles | Local streaming + Cast protocol (`_googlecast._tcp.`) |
| **WebRTC Browser** | Any Mac, Windows PC, Linux, iPad, or phone browser | Built-in NanoHTTPD signaling server (`http://<quest-ip>:8080`) + hardware-accelerated WebRTC video |
| **DLNA / UPnP** | Legacy & generic Smart TVs | UPnP AVTransport SOAP (`SetAVTransportURI` + `Play`) + local MJPEG/HTTP server |
| **Roku Direct / Fallback** | Roku TVs & sticks | Auto-routes to AirPlay 2 mirroring on port `7000` when available, with HLS fallback (`HttpHlsServer`) |
| **Manual IP Connect** | Any TV on segmented Wi-Fi / VLANs where mDNS is blocked | Direct IP + Port + Protocol dialog (`+ IP`) |

It also lets you pick your stream quality (`720p 30fps`, `1080p 30fps`, `1080p 60fps`), filter discovered devices by protocol, and start/stop casting with a single click anywhere on a device card.

---

## 3. The Full System Architecture

Everything lives in a clean, self-contained Gradle Android project (`open-quest-cast`) using **Kotlin**, **Jetpack Compose**, **BouncyCastle** (for SRP-6a, X25519, Ed25519, HKDF-SHA512, and ChaCha20-Poly1305), **NanoHTTPD**, and **Stream WebRTC Android**:

```text
open-quest-cast/
└── app/src/main/
    ├── AndroidManifest.xml              # MediaProjection FGS, Multicast, WakeLock, RecordAudio
    └── java/com/openquestcast/app/
        ├── MainActivity.kt              # Lifecycle, MediaProjectionConfig, sender orchestration, PIN dialog
        ├── ScreenCaptureService.kt      # Foreground service (mediaProjection) keeping capture alive in VR
        ├── ui/
        │   ├── CastTheme.kt             # Dark VR/TV slate + cyan/indigo/emerald theme
        │   └── CastScreen.kt            # Compact toolbar + huge adaptive 2-column device picker grid
        └── casting/
            ├── CastProtocol.kt          # CastProtocol enum, CastTarget data class, CastSender interface
            ├── DeviceDiscoveryManager.kt# mDNS (NsdManager) + SSDP local network TV discovery
            ├── AirPlaySender.kt         # AirPlay 2 mirroring session lifecycle + /feedback keepalive
            ├── AirPlayHapClient.kt      # HAP pairing (transient & PIN), RTSP, Event channel, UDP NTP server
            ├── AirPlayMirrorStreamer.kt # MediaCodec H.264 -> AVCC -> 128B header + ChaCha20-Poly1305 TCP streamer
            ├── AirPlayAudioStreamer.kt  # AudioPlaybackCapture -> verbatim ALAC (ct=2) -> UDP RTP + ChaCha20-Poly1305 (type 96)
            ├── BplistWriter.kt          # Pure-Kotlin Apple binary plist (bplist00) encoder (incl. 64-bit ints)
            ├── BplistReader.kt          # Pure-Kotlin Apple binary plist decoder
            ├── ChromecastSender.kt      # Chromecast target sender
            ├── RokuDlnaSender.kt        # Roku (auto-AirPlay / ECP HLS) & DLNA UPnP AVTransport sender
            ├── WebRtcSender.kt          # Embedded browser receiver + WebRTC screen streaming
            ├── HttpHlsServer.kt         # Live H.264 -> 188-byte MPEG-TS sliding-window HLS server
            └── HttpMjpegServer.kt       # Live MJPEG/JPEG snapshot server for DLNA
```

### Data Flow From Quest Eyes to Your Living Room TV

```mermaid
flowchart LR
    Q["Quest 3 Display"] --> MP["MediaProjection<br/>(Default Display Config)"]
    MP --> VD["VirtualDisplay<br/>(720p / 1080p)"]
    VD --> MC["Qualcomm Hardware MediaCodec<br/>(H.264 AVC, 0 B-frames)"]
    MC --> AVCC["Annex-B -> AVCC<br/>(SPS/PPS + 4B BE NALs)"]
    AVCC --> CC["ChaCha20-Poly1305 AEAD<br/>(128B Header AAD + Nonce)"]
    CC --> TV["Roku / AirPlay 2 TV<br/>(TCP dataPort type 110)"]
    NTP["UDP NTP TimingServer<br/>(0xD2 -> 0xD3)"] <--> TV
    HAP["HAP RTSP Control + EventPort<br/>(Control-Salt / Events-Salt)"] <--> TV
```

---

## 4. Capturing the Meta Quest 3 Display Properly (Android 14+ / Horizon OS)

One of the first Android 14 / Meta Horizon OS v79+ gotchas is how `MediaProjection` works:

1. **Foreground Service Requirement (`mediaProjection`):**
   Android 14 strictly refuses to grant a `MediaProjection` token unless a foreground service with `android:foregroundServiceType="mediaProjection"` is already running. `ScreenCaptureService.kt` starts immediately in `MainActivity.onCreate()` with a persistent notification channel and binds to `MainActivity` so the projection lifecycle stays alive even when you switch into a VR game.

2. **Default Display Capture Intent (`MediaProjectionConfig`):**
   On Android 14 (API 34+), calling plain `mgr.createScreenCaptureIntent()` can trigger extra app-selection UI or partial-app capture behavior. Using `MediaProjectionConfig.createConfigForDefaultDisplay()` forces full-display VR capture directly:
   ```kotlin
   val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
       mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
   } else {
       mgr.createScreenCaptureIntent()
   }
   ```

3. **Permissions That Actually Matter on Quest:**
   - `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_MEDIA_PROJECTION` — mandatory to keep streaming in the background while you play VR games.
   - `CHANGE_WIFI_MULTICAST_STATE` — critical on Android/Quest so mDNS (`NsdManager`) and SSDP multicast packets aren't silently dropped by the Wi-Fi driver.
   - `WAKE_LOCK` — prevents the networking/encoding pipeline from throttling mid-session.
   - `RECORD_AUDIO` — enables future/optional audio capture.

4. **Static-Screen Keepalive (`KEY_REPEAT_PREVIOUS_FRAME_AFTER`):**
   Android's `VirtualDisplay` only pushes a frame to `MediaCodec`'s `Surface` when pixels change. On a static menu screen, the encoder stops emitting frames, which makes strict TV hardware decoders stall or stay black. Setting:
   ```kotlin
   setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L) // repeat every 100ms
   setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)                    // zero B-frames for low-latency TV decode
   ```
   keeps a smooth, continuous H.264 stream flowing even when the screen isn't moving.

---

## 5. Discovering Every TV on the Wi-Fi Network

`DeviceDiscoveryManager.kt` automatically discovers screens on your LAN using:
- **Android `NsdManager` (mDNS / Bonjour):** listens for `_airplay._tcp.` (Apple TV, Roku TV, LG/Samsung/Vizio/Sony AirPlay 2 TVs) and `_googlecast._tcp.` (Chromecast / Google TV / Android TV).
- **SSDP / UPnP multicast (`239.255.255.250:1900`):** discovers Roku ECP devices (`roku:ecp`) and DLNA `MediaRenderer` / `AVTransport` smart TVs.
- **Built-in WebRTC Browser Target:** always lists your Quest's local IP (`http://<quest-ip>:8080`) so you can open any browser on your Mac, PC, or phone even if you don't have a smart TV nearby.
- **Manual IP Connect (`+ IP`):** for networks with client isolation or blocked multicast, you can type your TV's IP (e.g., `192.168.1.34`), port (`7000` for AirPlay), and protocol to connect directly.

---

## 6. The Hardest Part: Cracking AirPlay 2 Screen Mirroring on a Real Roku TV

This was the real boss fight of the whole project. Anyone can write an AirPlay sender that works against a lenient software simulator, but making it actually display live video on a **real hardware 50-inch Sharp Roku TV (`LC-50LBU591U`, Roku OS `16.0.4`, Apple `AirPlay;3.6.0.126` SDK)** without touching a single FairPlay binary required real protocol reverse-engineering and methodical debugging.

Here is the exact step-by-step journey of how I cracked it.

### Step 1: Interrogate the TV (`/info`) and Decode the Feature Bitmask

The very first thing I did was query my Roku TV directly over HTTP on port `7000`:

```bash
curl -s http://192.168.1.34:7000/info | plutil -p -
```

That returned a goldmine of real facts straight from the TV:

- **Name:** `50in Sharp Roku TV` (`Sharp 7202X`)
- **AirPlay SDK:** `AirPlay;3.6.0.126` (`sourceVersion: 377.40.00`, `protocolVersion: 1.1`)
- **Supported Video Codecs (SDR):** `avc1.64002a` (H.264 High Profile Level 4.2, up to 4K60) and `hev1.01.51` (HEVC)
- **Feature Bitmask:** `255525703439583952` = `0x38bcf46007f8ad0`

Decoding the set bits of `0x38bcf46007f8ad0`:

| Bit | Meaning | Value on Roku TV |
| :--- | :--- | :--- |
| **Bit 7** | `SupportsScreen` (screen mirroring) | **1 (YES)** |
| **Bit 14** | `FPSAPv2pt5_AES_GCM` (legacy FairPlay SAP v2.5) | **0 (NO!)** |
| **Bit 38** | `SupportsCoreUtilsPairingAndEncryption` | **1 (YES)** |
| **Bit 46** | `SupportsHKPairingAndAccessControl` (HomeKit HAP) | **1 (YES)** |
| **Bit 48** | `SupportsTransientPairing` (PIN-less `3939` pairing) | **1 (YES)** |
| **Bit 51** | `SupportsUnifiedPairSetupAndMFi` | **1 (YES)** |

Look at **Bit 14 = 0** and **Bit 38 + 46 + 48 = 1**. That was the first giant clue: modern AirPlay 2 TVs don't rely on legacy FairPlay SAP v2.5 at all.

### Step 2: Checking `/fp-setup` — Proving No FairPlay DRM Is Needed

Next, after completing HAP transient pairing over port `7000`, I sent an empty `POST /fp-setup` over the encrypted HAP channel just to check the status code:

```text
Check /fp-setup over HAP -> HTTP 404 len=0
```

**`HTTP 404 Not Found`!**
That proved 100% beyond a shadow of a doubt that **there is NO FairPlay `/fp-setup` endpoint required for AirPlay 2 screen mirroring on this TV**. Everything runs on pure, open, documented cryptography (SRP-6a, HKDF-SHA-512, ChaCha20-Poly1305) — zero proprietary DRM binaries needed!

*(Quick side note: I also checked Roku's legacy ECP `Play on Roku` endpoint `POST :8060/input/15985`, and Roku OS 16 returned `404 Not Found` because Roku retired that old channel. That made fixing real AirPlay 2 screen mirroring even more important!)*

### Step 3: Building HomeKit Pairing (HAP) From Scratch

In `AirPlayHapClient.kt`, I implemented the full Apple HomeKit Accessory Protocol (HAP) stack using BouncyCastle:

1. **PIN-less Transient Pairing (`X-Apple-HKP: 4`, tried first):**
   - Sends `POST /pair-setup` M1 with `TLV_STATE=0x01`, `TLV_METHOD=0x00`, `TLV_FLAGS=0x10` (transient).
   - Runs **SRP-6a** on the RFC 5054 3072-bit group with SHA-512 and Apple's fixed transient PIN `"3939"` (`Pair-Setup:3939`).
   - Sends M3 (`A` + client proof `M1`), receives M4 (`HTTP 200`), and obtains the 64-byte SRP session key `K` (`hapSessionKey`).
   - Immediately upgrades the TCP socket to **HAP ChaCha20-Poly1305** framed encryption (`2-byte LE AAD length + ciphertext + 16-byte Poly1305 tag`, 12-byte nonce `00 00 00 00 || counter_LE64`) using:
     - `ControlWriteKey = HKDF-SHA-512(K, "Control-Salt", "Control-Write-Encryption-Key", 32)`
     - `ControlReadKey  = HKDF-SHA-512(K, "Control-Salt", "Control-Read-Encryption-Key", 32)`
2. **4-Digit TV PIN Fallback (`X-Apple-HKP: 3`):**
   - If a TV requires an on-screen code, calls `POST /pair-pin-start`, pops up a 4-digit PIN dialog on Quest, completes SRP-6a M1–M6 with Ed25519 long-term identity keys, saves the TV's public key, and runs X25519 ECDH `/pair-verify` V1–V4 to establish `hapSessionKey = sharedSecret`.

### Step 4: The Infamous Black Screen Mystery

Here's where it got genuinely baffling — and where the real engineering happened.

My first version of `AirPlayHapClient.kt` + `AirPlayMirrorStreamer.kt` did:
- HAP `transientPairSetup` -> **HTTP 200**
- `SETUP #1` (`et=1`, `timingProtocol="None"`) -> **HTTP 200** (`eventPort=40154, timingPort=0`)
- `SETUP #2` (`type=110`, `streamConnectionID=...`) -> **HTTP 200** (`dataPort=45149`)
- Connect TCP `dataPort`, `FEEDBACK` -> **HTTP 200**, `RECORD` -> **HTTP 200**
- `MediaCodec` encoded real Quest 3 720p H.264 frames (37 KB keyframes, 22–33 KB P-frames at 30fps!), converted them from Annex-B to AVCC, encrypted them with AES-128-CTR using an all-zero 16-byte key (`SHA512("AirPlayStreamKey" + streamConnId + zero16)`), and pushed 300+ frames to `dataPort`.
- The Roku TV switched over to its AirPlay mirroring view and kept returning `FEEDBACK HTTP 200` forever...

**...and displayed a pure, solid BLACK SCREEN.** Not a single frame rendered. Zero errors in `adb logcat`.

### Step 5: Isolating Every Protocol Layer With a Live Test Probe

Rebuilding an Android APK, sideloading to Quest, putting on the headset, clicking Cast, and checking the TV takes 2 minutes per guess. Instead of guessing blindly, I built a standalone Java test harness (`AirPlayStreamTest.java`) right on my Mac that:
- Encoded a known-good 720p 30fps Constrained Baseline H.264 SMPTE color-bars test stream with `ffmpeg` (`-profile:v baseline -level 3.1 -bf 0`), completely eliminating Quest `MediaProjection` / `MediaCodec` as a variable.
- Connected directly to my Roku TV (`192.168.1.34:7000`) so I could test each AirPlay 2 protocol hypothesis in 15 seconds and inspect every single packet Roku sent back.

That methodical test uncovered **five real protocol bugs** one after another:

#### Breakthrough #1: Real UDP NTP Clock Synchronization (`TimingServer`)
With `timingProtocol = "None"`, Roku returned `timingPort = 0` and had zero clock synchronization with the sender. When I spun up a real local UDP socket (`DatagramSocket(0)`), advertised `"timingProtocol": "NTP"` and `"timingPort": localTimingPort` in `SETUP #1`, and replied to Roku's 32-byte RTCP NTP queries (`0x80 0xD2 0x00 0x07`) with proper `0x80 0xD3 0x00 0x07` responses (copying Roku's transmit timestamp into bytes `8..15` and writing big-endian NTP receive/transmit timestamps at `16..23` and `24..31`), something awesome happened immediately:
- Roku fired an initial burst of **5** NTP `0xD2` packets, measured the RTT, **locked its presentation clock**, and dropped down to steady-state periodic NTP syncs every ~3 seconds!

#### Breakthrough #2: Exact RTSP Order (`RECORD` Before `SETUP #2`)
When NTP timing was enabled, calling `RECORD` *after* `SETUP #2` caused `RECORD` to hang and time out! Reordering the handshake to the real Apple AirPlay 2 sequence:
```text
SETUP #1  ->  open eventPort + NTP sync  ->  RECORD  ->  SETUP #2 (type 110)  ->  connect dataPort  ->  FEEDBACK
```
made `RECORD` return `HTTP 200` instantly every single time.

#### Breakthrough #3: The HAP-Encrypted Event Channel (`eventPort`)
Roku returns an `eventPort` in `SETUP #1`. Connecting to it and running a background daemon thread using `Events-Salt` (`Events-Read-Encryption-Key` / `Events-Write-Encryption-Key`, handling Apple's reversed client/receiver key direction) to decrypt any incoming event and reply `RTSP/1.0 200 OK` keeps the receiver's event pipeline healthy instead of stalling.

#### Breakthrough #4: Paired AirPlay 2 Video Uses ChaCha20-Poly1305 (`DataStream-Salt`), NOT Zero-Key AES
Even with NTP locked and `RECORD` in the right place, **both** of my `et=1` tests stayed black:
- `et=1` + AES-128-CTR with a 16-byte all-zero key -> **black screen**
- `et=1` + completely unencrypted raw AVCC -> **black screen**

Why? Because in AirPlay 2, `et=1` + all-zero AES-CTR is only for *unpaired/legacy* pre-HomeKit receivers! Once you have completed **HomeKit pairing (`/pair-setup` transient or `/pair-verify`)**, Apple's `AirPlay;3.6.0.126` receiver uses **paired ChaCha20-Poly1305 (`et=32`)** for the `type 110` video stream:

1. **Key Derivation (`HKDF-SHA-512`):**
   ```text
   dataStreamKey = HKDF-SHA-512(
       IKM  = hapSessionKey,
       Salt = "DataStream-Salt" + streamConnectionID (decimal ASCII),
       Info = "DataStream-Output-Encryption-Key",
       Len  = 32 bytes
   )
   ```
2. **Per-Frame AEAD Encryption (`VideoFrame`, `opcode = 0`):**
   - **Cipher:** `ChaCha20-Poly1305` (128-bit Poly1305 authentication tag)
   - **Key:** `dataStreamKey` (32 bytes)
   - **Nonce (12 bytes):** `00 00 00 00 || frameNonceCounter` (8-byte little-endian counter starting at `0`, incremented **only** on `VideoFrame` packets — never on `VideoConfig` or heartbeats!)
   - **AAD (Additional Authenticated Data):** The **entire 128-byte packet header**!
   - **Wire Body Size (header bytes `0..3`):** **`avccFrame.size + 16`** (tag-inclusive wire length, NOT plaintext length!)
   - **Wire Payload:** `[128-byte header]` followed immediately by `[ciphertext + 16-byte Poly1305 tag]`.

#### Breakthrough #5: Strict `VideoConfig` (`opcode=1`) Header Rules & No B-Frames
Strict hardware TV decoders reject `VideoConfig` (`opcode=1`, carrying `avcC` SPS/PPS) silently if specific header fields are wrong:
- `VideoConfig` is sent in **plaintext** (does NOT consume a ChaCha20 frame nonce).
- **Offset `0..3`:** `avcC.size` (LE uint32)
- **Offset `4..5`:** `1` (`VideoConfig` opcode)
- **Offset `6..7`:** **`0x0004`** (`ScreenFlag::Encrypted`, explicitly declaring to the hardware decoder that subsequent `VideoFrame` payloads are encrypted!)
- **Offset `8..15`:** **`0L` (all zeros!)** — `VideoConfig` packets must NOT carry a non-zero PTS timestamp.
- **Offsets `16..23`, `40..47`, `56..63`:** `width` and `height` as 32-bit little-endian IEEE 754 floats so the TV configures its decoder canvas properly.
- **No B-frames:** `MediaFormat.KEY_MAX_B_FRAMES = 0` ensures strict monotonic decode order.

### The Moment the Color Bars Lit Up My 50-Inch TV

I compiled `AirPlayStreamTest` with `chacha_ds` (`et=32`, `DataStream-Salt`, `ScreenFlag=0x04`, `PTS=0` on `VideoConfig`, tag-inclusive `bodySize = len + 16`, 128-byte AAD, UDP NTP `TimingServer`, `RECORD` before `SETUP #2`) and aimed it at `192.168.1.34:7000`.

Instantly, crisp SMPTE **color bars** popped up on my 50-inch Sharp Roku TV!

I ported the exact working code straight into `AirPlayHapClient.kt`, `AirPlayMirrorStreamer.kt`, `AirPlaySender.kt`, and `BplistWriter.kt`, compiled `open-quest-cast`, installed it onto my Quest 3 with `adb`, tapped **Cast** on my 50-inch Roku TV — and my live Meta Quest 3 screen appeared right on the TV!

---

## 7. Complete AirPlay 2 Screen Mirroring Wire Specification Reference

For anyone reading this repo or building their own open-source AirPlay 2 sender, here is the exact verified protocol sequence and binary layout that works on real Roku OS 16 / Apple `AirPlay;3.6.0.126` TVs.

### Handshake Sequence

```mermaid
sequenceDiagram
    participant Q as OpenQuestCast (Quest 3)
    participant TV as AirPlay 2 TV (:7000)

    Q->>TV: POST /pair-setup (M1: X-Apple-HKP: 4, Flags=0x10 transient)
    TV-->>Q: 200 OK (M2: SRP salt + server public key B)
    Q->>TV: POST /pair-setup (M3: client public key A + SRP proof M1, PIN="3939")
    TV-->>Q: 200 OK (M4: server proof M2)
    Note over Q,TV: TCP socket upgrades to HAP ChaCha20-Poly1305 (Control-Salt)

    Q->>TV: RTSP SETUP #1 (et=32, timingProtocol="NTP", timingPort=localUDP, isScreenMirroringSession=true)
    TV-->>Q: 200 OK (eventPort, timingPort)
    Q->>TV: TCP connect(eventPort) [HAP Events-Salt]
    Q-->>TV: UDP NTP 0xD2 -> TV timingPort
    TV-->>Q: UDP NTP 0xD2 queries (x5 burst)
    Q-->>TV: UDP NTP 0xD3 replies (clock locked!)

    Q->>TV: RTSP RECORD
    TV-->>Q: 200 OK

    Q->>TV: RTSP SETUP #2 (streams: [{type: 110, streamConnectionID, timestampInfo}])
    TV-->>Q: 200 OK (streams: [{type: 110, dataPort}])
    Note over Q: Derive 32B dataStreamKey = HKDF-SHA512(K, "DataStream-Salt"+connId, "DataStream-Output-Encryption-Key")

    Q->>TV: TCP connect(dataPort)
    Q->>TV: RTSP POST /feedback (every 2s)
    TV-->>Q: 200 OK
    Q->>TV: [dataPort] 128B VideoConfig (opcode=1, flags=0x0004, PTS=0) + plaintext avcC
    loop Every H.264 Frame (30fps)
        Q->>TV: [dataPort] 128B VideoFrame (opcode=0, size=len+16, flags=0x0004, PTS=NTP) + ChaCha20-Poly1305(avccFrame, AAD=128B header)
    end
```

### HKDF-SHA-512 Key Derivation Table

All channel keys derive from `hapSessionKey` (the 64-byte SRP `K` from transient pairing, or the 32-byte X25519 `sharedSecret` from PIN `/pair-verify`):

| Channel | Salt | Info | Output |
| :--- | :--- | :--- | :--- |
| **RTSP Control (Write)** | `"Control-Salt"` | `"Control-Write-Encryption-Key"` | 32 bytes |
| **RTSP Control (Read)** | `"Control-Salt"` | `"Control-Read-Encryption-Key"` | 32 bytes |
| **Events Channel (Read)** | `"Events-Salt"` | `"Events-Read-Encryption-Key"` | 32 bytes |
| **Events Channel (Write)** | `"Events-Salt"` | `"Events-Write-Encryption-Key"` | 32 bytes |
| **Video Stream `type 110`** | `"DataStream-Salt" + streamConnectionID` | `"DataStream-Output-Encryption-Key"` | 32 bytes |

### 128-Byte Mirroring Packet Header (Little-Endian)

| Offset | Size | Type | `VideoConfig` (`opcode = 1`) | `VideoFrame` (`opcode = 0`) |
| :--- | :--- | :--- | :--- | :--- |
| `0..3` | 4 B | `uint32 LE` | `avcC.size` | `avccFrame.size + 16` *(tag-inclusive!)* |
| `4..5` | 2 B | `uint16 LE` | `1` (Config) | `0` (Video Frame) |
| `6..7` | 2 B | `uint16 LE` | `0x0004` (`ScreenFlag::Encrypted`) | `0x0004` (`ScreenFlag::Encrypted`) |
| `8..15` | 8 B | `uint64 LE` | `0L` *(must be zero!)* | 64-bit NTP timestamp `(secs << 32) \| frac` |
| `16..19` | 4 B | `float32 LE` | `width` | `0` |
| `20..23` | 4 B | `float32 LE` | `height` | `0` |
| `40..43` | 4 B | `float32 LE` | `width` (source) | `0` |
| `44..47` | 4 B | `float32 LE` | `height` (source) | `0` |
| `56..59` | 4 B | `float32 LE` | `width` (display) | `0` |
| `60..63` | 4 B | `float32 LE` | `height` (display) | `0` |
| `64..127` | 64 B | reserved | `0` | `0` |

- **Nonce for `VideoFrame`:** 12 bytes = `00 00 00 00` + `frameNonceCounter` (`uint64 LE`, starting at `0`, incremented by `1` per `VideoFrame`).
- **AAD for `VideoFrame`:** All 128 bytes of the header above.
- **Note on `BplistWriter.kt`:** Make sure 64-bit integers (`> 0xFFFFFFFFL`) are encoded with binary plist tag `0x13` (8 bytes), not truncated to 4 bytes (`0x12`), so large `streamConnectionID` values never mismatch between `SETUP #2` and `DataStream-Salt`.

---

## 8. The Other Casting Protocols Built Into OpenQuestCast

Beyond AirPlay 2, OpenQuestCast is designed to work with whatever screen is in the room:

- **WebRTC Browser Casting (`WebRtcSender.kt`):** Runs an embedded HTTP + WebSocket signaling server on port `8080`. Open `http://<quest-ip>:8080` in Chrome, Safari, Firefox, or Edge on any Mac, PC, tablet, or TV browser for ultra-low-latency direct streaming.
- **Chromecast (`ChromecastSender.kt`):** Discovers `_googlecast._tcp.` devices on port `8009` and casts directly over the local network.
- **Roku Smart Routing (`RokuDlnaSender.kt`):** Automatically checks whether a discovered Roku TV exposes AirPlay 2 on port `7000` and routes it straight through the high-performance AirPlay 2 ChaCha20-Poly1305 mirroring pipeline (falling back to `HttpHlsServer` on port `8082` for older Roku models).
- **DLNA / UPnP (`RokuDlnaSender.kt` + `HttpMjpegServer.kt`):** Resolves the TV's `AVTransport:1` `controlURL` from its UPnP device description XML and sends standard SOAP `SetAVTransportURI` + `Play` commands pointing to the Quest's live HTTP stream on port `8081`.

---

## 9. Designing a VR-First UI That Doesn't Waste Half the Screen

When you run a normal Android app inside a Meta Quest 3 2D panel window, the viewport is **wide and relatively short vertically** compared to a vertical smartphone screen.

My first UI stacked a tall header, a full-width status card, a quality chip row, and a protocol filter row on top of each other — which ate over half the window and shoved the actual device list into a tiny scrollable box at the bottom.

I redesigned `CastScreen.kt` specifically for VR headsets:
1. **Single-Row Top Toolbar:** App title, compact inline live-status pill (`IP • X found` or green `LIVE` indicator + red **Stop Casting** button), a compact **Quality dropdown** (`720p 30fps`, `1080p 30fps`, `1080p 60fps`), **`+ IP`**, and **Refresh** — all on one tight horizontal bar.
2. **One Slim Filter Strip:** Compact protocol filter chips (`All`, `AirPlay`, `Chromecast`, `Roku`, `DLNA`, `Browser`).
3. **Hero Adaptive Device Grid (~80%+ of the screen):** A large, bordered `LazyVerticalGrid(GridCells.Adaptive(minSize = 300.dp))` that displays TVs in a wide multi-column grid on Quest so you see your devices immediately without hunting. Clicking **anywhere on a device card** starts or stops casting, making controller/hand-tracking clicks effortless.

---

## 10. Lessons Learned & Traps I Ran Into

1. **Always check what APK you actually installed!** At one point an older third-party APK had been sitting at `app/build/outputs/apk/debug/app-debug.apk` with a matching path, making it look like the wrong app had a paywall until a `./gradlew clean assembleDebug` wiped and rebuilt `com.openquestcast.app` cleanly from scratch.
2. **Black screen with HTTP 200 everywhere is almost always a silent decoder/crypto mismatch.** Hardware H.264 decoders on TVs rarely close the TCP socket when decryption fails — they just drop invalid NALUs silently and show black. Testing with a standalone `ffmpeg` color-bars probe on my Mac cut debugging time from hours to minutes.
3. **Don't assume `et=1` means unencrypted, and don't assume paired AirPlay 2 uses AES-CTR.** On modern HAP-paired AirPlay 2 TVs (where `/fp-setup` is `404`), `type 110` video uses `et=32` + `DataStream-Salt<streamConnectionID>` + `ChaCha20-Poly1305` with the 128-byte header as AAD and tag-inclusive wire length.
4. **Always run a real UDP NTP `TimingServer` and send `RECORD` before `SETUP #2`.** Real Apple AirPlay Receiver SDK TVs expect active NTP sync (`0xD2` -> `0xD3`) to lock their presentation clock.
5. **Never put a non-zero PTS in `VideoConfig` (`opcode=1`), and set `KEY_MAX_B_FRAMES = 0`.** Strict TV decoders choke on both.

---

## 11. How to Build, Sideload, and Run OpenQuestCast Yourself

### Prerequisites
- Android Studio (or Android SDK + JDK 17 / Android Studio JBR)
- Meta Quest 3 with Developer Mode enabled & connected over USB (or wireless ADB)
- Quest and TV on the same Wi-Fi network

### Build the Debug APK
```bash
cd open-quest-cast
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew clean assembleDebug
```

### Sideload & Launch on Meta Quest 3
```bash
~/Library/Android/sdk/platform-tools/adb install -r app/build/outputs/apk/debug/app-debug.apk
~/Library/Android/sdk/platform-tools/adb shell am start -n com.openquestcast.app/.MainActivity
```

### Live Debugging Logs
```bash
~/Library/Android/sdk/platform-tools/adb logcat -s OpenQuestCast:V
```
When AirPlay 2 mirroring connects cleanly, you'll see:
```text
Mirror SETUP #1 (et=32, NTP=...) HTTP 200
Mirror SETUP #2 resp={streams=[{type=110, dataPort=...}]}
Connected dataPort <tv-ip>:<dataPort>
Cached avcC config (34B) ...
Sent ChaCha20 mirror frame #1 (...B, key=true) ...
Sent ChaCha20 mirror frame #60 (...B, key=false) ...
```

---

## 12. Open-Source Roadmap (What's Next)

OpenQuestCast already streams **both live Quest 3 video (`type 110`) and lossless 44.1kHz stereo Quest audio (`type 96` ALAC verbatim via `AudioPlaybackCaptureConfiguration` + ChaCha20-Poly1305 UDP RTP + `0xD4` sync)** to my 50-inch Roku TV without touching the TV's volume setting! Next up:
- **True 60fps Encoder Wiring:** Passing `profile.fps` into `MediaFormat.KEY_FRAME_RATE` and scaling bitrate automatically for `1080p 60fps`.
- **HEVC (H.265) Mirroring Option:** Since Roku `/info` advertises `hev1.01.51`, adding optional H.265 encoding for sharper VR text at lower Wi-Fi bitrates.
- **Audio Toggle in Top Bar:** One-click mute/unmute button in the Quest toolbar.
- **Persistent Saved TVs:** Remembering manually added IP targets and favorite TVs across restarts.

---

*Built from scratch as a free, open-source project (`com.openquestcast.app`) — no subscriptions, no paywalls, no DRM extraction, just open protocols and working code.*
