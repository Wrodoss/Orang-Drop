# OrangeDrop

Send files between an Android phone and a Windows PC over the local Wi-Fi.
The receiving device only needs a browser. No account, no internet, no cloud.

> **Status: steps 1–2 of 10.** The shared server core (`shared/`) and the receiver
> web page (`web/`) exist. The Android app (step 3), Windows app (step 4) and the
> APK/EXE workflows (step 8) are not written yet. **Nothing here has been compiled
> or run yet** — see "Verification status".

## Layout

```
shared/   Kotlin/JVM core: Ktor CIO server, auth, uploads, downloads, transfer tracking
web/      Receiver page (plain HTML/CSS/JS, bundled into the shared jar) + node tests
.github/  CI (core tests now; APK/EXE builds in step 8)
```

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

- `web/util.js`: node unit tests pass; `web/app.js` passes `node --check`.
- `shared/` (Kotlin): written against Ktor 3.2.x / Kotlin 2.2 but **not compiled** — the
  authoring environment had no Gradle or network. First CI run will likely surface a few
  compile errors; fix those before moving on.
- The web page has not been opened in a real browser yet.
