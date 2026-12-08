# OrangeDrop

Send files between an Android phone and a Windows PC over the local Wi-Fi.
The receiving device only needs a browser. No account, no internet, no cloud.

> **Status: steps 1–4 and 8 written** — server core, receiver page, shared Compose UI,
> Android app and Windows app, plus CI that builds the APK and EXE.
> Not yet compiled by the author: the first CI runs will show what needs fixing.

## Layout

```
shared/    Kotlin/JVM core: Ktor CIO server, auth, uploads, downloads, transfers, HostCoordinator
ui/        Compose Multiplatform screens (Android + Desktop) — one look on both
android/   APK: foreground service, system file picker, export to Downloads/OrangeDrop
desktop/   Windows app: bundled Java runtime, installer (.exe) and portable folder
web/       Receiver page (plain HTML/CSS/JS, bundled into the shared jar) + node tests
.github/   CI: core-tests.yml, build-android.yml, build-windows.yml
```

## Getting the APK and EXE

Push to GitHub, open **Actions**, pick the latest run of the workflow and download the artifact:

- **Build Android APK** → `OrangeDrop-apk` (`OrangeDrop.apk`). Allow "install unknown apps", open it.
- **Build Windows EXE** → `OrangeDrop-windows-installer` (`OrangeDrop-Setup.exe`) or
  `OrangeDrop-windows-portable` (unzip, run `OrangeDrop.exe`). No Java needed.
- Publishing a GitHub Release attaches the same files to the release automatically.
- Every workflow can also be started by hand (**Run workflow**).

On first start Windows Firewall asks whether OrangeDrop may use the network: allow **private networks**.
The Android APK is signed with the key in `android/orangedrop.jks` so new builds install over old ones.

## What it can do

- Send many files and many folders at once (folders keep their structure); drop them onto the Windows window.
- Android: *Share → OrangeDrop* from any app (gallery, file manager, browser), or pick files/folders inside the app.
- Send text or a link (arrives as a small `.txt`).
- Receivers: the app (device list, QR, address+code) or any browser; one **zip** with everything for browsers.
- Remembered devices: *Zezwól i zapamiętaj* once, then that device connects without asking (revocable in settings).
- Interrupted downloads resume by themselves; history and settings survive restarts; a notification says what arrived.

## Using it

- **Phone → computer:** phone: *Wyślij pliki* → pick files. Computer: open the shown address in a
  browser and type the code. Download from the page.
- **Receive in the app (easiest):** on the sending device choose *Wyślij pliki*. On the receiving device
  choose *Odbieraj pliki*: the sender shows up under *Urządzenia w pobliżu* — tap it, then tap *Zezwól*
  on the sender. No typing. Or scan the sender's QR code (phone), or type its address and code.
  Then *Pobierz*. Works app-to-app (phone ↔ computer ↔ phone) with no browser needed.
- **Receive via a browser:** on the receiving device choose *Odbieraj pliki* → *Pokaż mój adres i kod*.
  The sender opens the address in any browser, types the code and uploads files from the page.
  Files land in the folder chosen in settings (Windows) or `Downloads/OrangeDrop` (Android).
- **Browser as receiver of a download:** open the sender's address in any browser, then either type the
  code, scan the QR, or press *Poproś o dostęp bez kodu* and tap *Zezwól* on the sender.
  The Windows app uses port 80, so its address is just the IP (e.g. `192.168.1.23`); the Android app
  uses `:8080` because phones may not open ports below 1024.
All devices must be on the same Wi-Fi.

## How a session works

1. The host starts the server; it binds to the private Wi-Fi/Ethernet address only.
2. It shows an address (`http://192.168.1.23:8080`), a 6-digit PIN and a QR code.
3. The other device either scans the QR (link with a long random token) or opens the
   address and types the PIN. Both end in a random session cookie.
4. The page lists shared files (download) and/or accepts uploads, depending on the mode.

## Security model

OrangeDrop talks plain HTTP on your local network (no TLS), so the design assumes a home or
hotspot network and tries to make sure that **nothing worth stealing travels over it**.

- Bound to a private LAN address, never `0.0.0.0`; clients outside private ranges get 403.
  Requests whose `Host` header is not the server's own address are refused (blocks DNS rebinding).
- Three ways in, all ending in a random 256-bit session token in an `HttpOnly; SameSite=Strict` cookie
  (stored hashed, 30 min idle / 8 h absolute, max 16 sessions, **valid only from the address it was issued to**):
  - QR link: 192-bit random token that is **replaced as soon as it has been used**;
  - PIN: per-IP lockout (5 tries / 5 min), global lockout, automatic PIN rotation after 20 wrong guesses;
  - access request: the host taps *Zezwól*; 6 requests per minute per device, 3 denials block a device for 10 minutes.
- Remembered devices: no token is ever sent. When the host chooses *Zezwól i zapamiętaj*, both sides derive
  a shared key with an ECDH (P-256) exchange, so a passive listener cannot compute it. Afterwards the device
  proves it owns the key with an HMAC over a **one-time, address-bound, 30-second challenge** (replay-proof)
  and the host answers with its own proof. Forgetting a device deletes the key.
- The host sees who is connected and can disconnect any device at any moment.
- State-changing requests require the `X-OrangeDrop` header (CSRF); no CORS is served.
- Downloads address files by random id only, so there is no path to traverse. A device you connect to
  cannot write outside your save folder either (paths are sanitized, `..` and symlinks rejected), and the
  app checks free space before downloading.
- Uploads: names sanitized per segment, Windows reserved names renamed, never overwrite, written to a hidden
  `.part` file and renamed when complete, size limit enforced while streaming.
- Strict CSP, `nosniff`, `no-referrer`, COOP, Permissions-Policy, no frames. Nothing is written to logs.
- The app only connects to private/local addresses, never to the internet.

What is **not** protected: file contents and session cookies are not encrypted on the wire, and an
attacker already on your Wi-Fi who can also *change* traffic could still interfere. Do not use it on networks you do not trust.

## Running the tests

CI does this on every push (`.github/workflows/core-tests.yml`). Locally:

```
gradle :shared:test        # needs JDK 17 and Gradle 8.14+
cd web && npm test         # needs Node 20+
```

A Gradle wrapper is not committed (it needs a binary jar); run `gradle wrapper` once if you want one.

## Verification status

- `shared/`: compiles and its tests ran green in CI (before the host/coordinator additions).
- `web/`: node tests pass; the page has not been opened in a real browser yet.
- `ui/`, `android/`, `desktop/`, `HostCoordinator`: written without a compiler — expect a few CI fixes.
- Not tried on real devices yet: foreground service behaviour, file picker, Windows firewall prompt.

## Known limits

- Speed on a real network has not been measured yet.
