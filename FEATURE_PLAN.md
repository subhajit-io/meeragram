# meeragram On-Device Feature Plan

All features below run **100% on-device with zero network cost**. There is **no artificial 1.5 MB APK size limit** for offline on-device capabilities — we only avoid unnecessary network traffic and sensitive OS permissions (`READ_CONTACTS`, `READ_SMS`, `ACCESS_FINE_LOCATION`) to stay **Play Protect–safe**.

---

## Implemented
- [x] **On-Device SQLite Message & Contact Search** (`ChatDb.searchMessages`)
- [x] **Offline Voice Dictation** (`RecognizerIntent` with `EXTRA_PREFER_OFFLINE`)
- [x] **Native Biometric Unlock** (`BiometricPrompt` + Android `KeyStore` `AES/GCM/NoPadding`)
- [x] **Auto-Saved Per-Contact Drafts** (`drafts` table in SQLite)
- [x] **Delete Single Message & Clear Chat** (`deleteMessage` / `clearRoomMessages`)
- [x] **Animated Sunflower Splash Screen** (`splashScreen` + mandatory lock gate)

---

## Next On-Device Features (Zero Network)

### 1. Offline QR Code Pairing & Scanner (ZXing / ML Kit)
- **What:** Generate and scan `{ id, pubKey }` QR codes face-to-face using the phone camera — zero internet or relay `/pubkey` lookup needed to pair two phones.
- **Permission:** Runtime `CAMERA` only when scanning.

### 2. Encrypted Local Backup & Restore (`.mgbackup`)
- **What:** Export/import your 6-char ID, ECDH private key, contacts, and message history into a password-encrypted file via Android Storage Access Framework (`ACTION_CREATE_DOCUMENT` / `ACTION_OPEN_DOCUMENT`, zero storage permission needed).

### 3. On-Device Bilingual Quick-Reply & Phrasebook
- **What:** Offline English ↔ Hindi/Hinglish quick-reply chips (`"Reached"`, `"Call me"`, `"Wait 5 min"`, `"Haan"`, `"Nahi"`) and an offline phrase helper that maps common phrases to 1-byte dictionary tokens.

### 4. Pin / Star Important Messages & Auto-Delete Timer
- **What:** Locally star/pin messages in SQLite (`starred` column) and optional per-chat disappearing-message cleanup (e.g., 24h / 7d local auto-purge).

### 5. Local Themes & Custom Chat Wallpapers
- **What:** Light / Dark / AMOLED mode toggle and local solid/gradient chat backgrounds stored in `SharedPreferences` — zero network assets.

### 6. Native Background Sync (`JobScheduler`)
- **What:** Built-in Android `JobService` to flush queued `outbox` frames whenever connectivity returns, without keeping a heavy foreground service running.

---

## Extreme Low-Connectivity Upgrades (2G / < 5 kbps / Dead-Zone)

- [x] **Binary Inner Payload (`[1B senderLen][sender][text]`):** Eliminated JSON wrapping inside E2EE frames, saving ~13 bytes per message.
- [x] **Multiplexed Single SSE Stream (`/events?roomId=...&handle=...`):** Merged room sync and DM inbox wakeups into one SSE stream, cutting idle keepalive traffic by 50%.
- [x] **HTTP/1.1 Keep-Alive Reuse (`keepAliveTimeout = 65s`):** Reuses TCP/TLS sockets across `/sync` bursts instead of paying multi-KB handshakes.
- [ ] **160-Char SMS Fallback:** Encode a compressed E2EE `microPacket` frame as Base85 so urgent messages fit in 1 SMS when mobile data is completely dead.
- [ ] **Delay-Tolerant Village Mesh (Wi-Fi Direct / Nearby):** Pass queued encrypted `outbox` frames between nearby phones offline until one phone reaches 2G/4G coverage.

## Guardrails (Always Enforced)
1. **Play Protect Hygiene:** Never request `READ_CONTACTS`, `READ_SMS`, `CALL_LOG`, or `ACCESS_FINE_LOCATION`.
2. **Always-On E2EE:** All messaging stays `ECDH P-256` + `AES-256-GCM` with anonymous wire sender (`"a"`).
3. **Zero Network Bloat:** On-device features must never add background polling or extra wire bytes.
