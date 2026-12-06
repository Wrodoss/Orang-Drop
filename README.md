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

- Bound to a private LAN address, never `0.0.0.0` by default; non-private clients get 403.
- Join token: 192-bit random. PIN: per-IP lockout (5 tries / 5 min), global lockout and
  automatic PIN rotation after 20 wrong guesses.
- Sessions: 256-bit random token in an `HttpOnly; SameSite=Strict` cookie, stored hashed,
  30 min idle / 8 h absolute lifetime, max 16 sessions. New link + PIN on every start.
- State-changing requests require the `X-OrangeDrop` header (CSRF); no CORS is served.
- Downloads address files by random id only, so there is no path to traverse.
- Uploads: names sanitized per segment, `.`/`..` rejected, canonical path must stay inside
  the save folder (symlinks included), Windows reserved names renamed, never overwrite,
  written to a hidden `.part` file and renamed when complete, size limit enforced while streaming.
- Strict CSP, `nosniff`, `no-referrer`, no frames. Nothing is written to logs.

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

- Files shared from another app's *Share* menu are readable only while OrangeDrop stays open (Android grants them temporarily).
- Speed on a real network has not been measured yet.
