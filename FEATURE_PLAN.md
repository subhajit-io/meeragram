# meeragram On-Device Feature Plan

Because the signed pure-Kotlin release APK (`meeragram-release.apk`) is currently only **727 KB**, we have generous headroom to add high-value **on-device, offline-first** features while keeping the final release APK **under ~1.5 MB** and **Play Protect–safe** (no `READ_CONTACTS`, `READ_SMS`, or location permissions).

---

## Phase 1: Zero-Bloat Core UX & Offline Reliability (+~50 KB)

### 1.1 Encrypted Local Backup & Restore (`.mgbackup`)
- **What:** Export/import your `auth` identity (6-char ID + ECDH private key), `contacts`, and `messages` into a single password-encrypted file via Android's Storage Access Framework (`ACTION_CREATE_DOCUMENT` / `ACTION_OPEN_DOCUMENT` — **no storage permission needed**).
- **Why:** If a user loses or switches phones, they can restore their exact 6-char ID and chat history offline.
- **APK impact:** **0 KB** (uses `javax.crypto` + built-in Android SAF).

### 1.2 On-Device Full-Text Message Search (SQLite)
- **What:** Search bar in the Contacts/Chat screen querying local SQLite (`LIKE` / `FTS4`) across all stored messages and contacts.
- **APK impact:** **0 KB** (built into Android SQLite).

### 1.3 Per-Contact Drafts & Quick Bilingual Replies
- **What:** Auto-save unsent drafts per contact in SQLite + customizable 1-tap quick-reply chips (`"Reached"`, `"Call me"`, `"Wait 5 min"`, `"Haan"`, `"Nahi"`).
- **APK impact:** **0 KB**.

### 1.4 Native Background Sync (`JobScheduler`)
- **What:** Schedule a lightweight periodic `JobService` (every 15 min when network is available) to flush `outbox` and check for new messages without keeping a WebView or heavy service alive.
- **APK impact:** **0 KB** (built into Android SDK).

---

## Phase 2: Hardware & Biometric Features (+~150–300 KB)

### 2.1 Native Android Biometric Unlock (`BiometricPrompt`)
- **What:** Unlock the mandatory lock gate with **Fingerprint / Face** on Android, backed by Android `Keystore` so the ECDH private key is hardware-bound.
- **Dependency:** `androidx.biometric:biometric` (~100 KB after R8).
- **Permissions:** `USE_BIOMETRIC` (standard, non-sensitive).

### 2.2 Offline Face-to-Face Contact Pairing (QR Code)
- **What:** Display a QR code containing `{ id, pubKey }` so two people standing next to each other can pair **100% offline** without needing the relay's `/pubkey` endpoint.
- **Options:**
  - Generate QR with a tiny ~15 KB pure-Kotlin QR encoder.
  - Scan via CameraX + ML Kit Barcode (or lightweight ZXing-core ~200 KB) using runtime `CAMERA` permission only when tapped.

### 2.3 Offline Voice Dictation (`SpeechRecognizer`)
- **What:** Mic button in the composer using Android's built-in `RecognizerIntent` / `SpeechRecognizer` so users can dictate messages in English or Hindi and send them as **< 80-byte compressed text** instead of heavy audio files.
- **APK impact:** **0 KB** (uses OS speech engine).

---

## Phase 3: Guardrails (Never Compromise)
1. **APK Size Cap:** Target **≤ 1.5 MB** release APK.
2. **Play Protect Hygiene:** Never request `READ_CONTACTS`, `READ_SMS`, `CALL_LOG`, or `ACCESS_FINE_LOCATION`.
3. **Always-On E2EE:** Every new feature (backups, QR pairing, voice-to-text) must keep plaintext off the wire (`ECDH P-256` + `AES-256-GCM` mandatory).
4. **Production Hardening:** Set `usesCleartextTraffic="false"` and point default `relayUrl` to your deployed `https://` Render relay before public distribution.
