# meeragram

An ultra-low-bandwidth, offline-first, end-to-end encrypted (E2EE) chat platform with a **zero-dependency Node.js relay**, a **cache-first PWA**, and a **pure Kotlin Android app**.

## Key Features
- **Compact Binary Protocol (`protocol/microPacket.mjs`):** 8-byte binary framing + 126-token bilingual compression dictionary (`v2`, backward-compatible with `v1`).
- **Automatic E2EE (`protocol/crypto.mjs`):** `ECDH P-256` + `HKDF-SHA256` + `AES-256-GCM` with hidden wire sender metadata (`sender = "a"`).
- **Zero-Internet Unique User ID & Lock Gate:** Auto-generates an unselectable 6-char ID from your ECDH P-256 public key (`SHA-256(pubKey)`), protected on-device with PBKDF2 + AES-GCM (and optional WebAuthn biometrics).
- **Persistent SQLite Relay (`server/relay.mjs`):** Uses built-in `node:sqlite`, gzip shell compression, SSE push streams (`/events`, `/inbox-events`), and anti-hijack `SHA-256(pubKey) == handle` verification.
- **Pure Kotlin Android App (`android-native/`):** Native `RecyclerView`, `SQLiteOpenHelper`, `HttpURLConnection`, and `javax.crypto` (zero WebView, zero `READ_CONTACTS` permission).

## Project Structure
```text
meeragram/
├── protocol/        # Shared binary codec (microPacket.mjs) & E2EE (crypto.mjs)
├── public/          # Offline-first PWA UI, Service Worker, manifest, SVG logo
├── server/          # Zero-dependency Node.js HTTP + SQLite relay (relay.mjs)
├── tests/           # Unit & HTTP integration tests (18 tests)
├── android-native/  # Pure Kotlin Android app
├── Dockerfile       # Container image for cloud deployment
├── render.yaml      # Render.com Blueprint config
└── ARCHITECTURE.md  # Protocol & efficiency breakdown
```

## Quick Start

### Run Relay & Web/PWA Locally
```bash
npm start
# Open http://localhost:3777
```

### Run Tests
```bash
npm test
```

### Build Pure Kotlin Android APK
```bash
cd android-native
./gradlew testDebugUnitTest assembleDebug
```
