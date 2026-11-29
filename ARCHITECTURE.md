# meeragram Architecture & Efficiency Guide

**meeragram** is an ultra-low-bandwidth, offline-first chat Progressive Web App (PWA) built with zero external dependencies. It uses a custom binary wire protocol (`microPacket.mjs`), client-side IndexedDB persistence, a network-first Service Worker, and a lightweight Node.js HTTP micro-relay.

---

## 1. System Architecture

```mermaid
flowchart LR
  subgraph Client["Browser PWA (public/index.html + sw.js)"]
    UI["Chat UI & Composer"]
    IDB["IndexedDB (meeragram-db)\n• messages\n• outbox"]
    Codec["microPacket.mjs\nBinary Codec + Dictionary"]
    SW["Service Worker (sw.js)\nNetwork-First Cache"]
    UI --> IDB
    UI --> Codec
    SW -. "Offline Shell" .-> UI
  end

  subgraph Server["Node.js Micro-Relay (server/relay.mjs)"]
    HTTP["HTTP Server (:3777)\nPOST /sync | GET /health | Static"]
    Store["In-Memory Room Store\nMap<roomHash, { seq, messages, seenClientIds }>"]
    HTTP --> Store
  end

  Codec -- "POST /sync\napplication/octet-stream\n(6 B poll / batched frames)" --> HTTP
  HTTP -- "Binary Delta Response\n(3 B empty / missed frames)" --> Codec
```

### Core Files

| Component | File | Responsibility |
| :--- | :--- | :--- |
| **Wire Protocol & Codec** | [`protocol/microPacket.mjs`](protocol/microPacket.mjs) | Dictionary text compression, 8-byte binary frame encoding/decoding, and sync request/response batching. |
| **End-to-End Encryption** | [`protocol/crypto.mjs`](protocol/crypto.mjs) | Zero-dependency Web Crypto `AES-256-GCM` + `PBKDF2-SHA256` (100k iterations) encryption/decryption. |
| **Micro-Relay Server** | [`server/relay.mjs`](server/relay.mjs) | Zero-dependency `node:http` server handling binary `POST /sync`, `/health`, and static PWA asset serving. |
| **PWA Client** | [`public/index.html`](public/index.html) | Single-file UI, IndexedDB storage (`messages` + `outbox`), and 8-second / on-demand `burstSync()` loop. |
| **Offline Shell** | [`public/sw.js`](public/sw.js) & [`public/manifest.webmanifest`](public/manifest.webmanifest) | Network-first caching for offline app loading and installable PWA metadata. |
| **Unit Tests** | [`tests/microPacket.test.mjs`](tests/microPacket.test.mjs) | Verifies lossless bilingual compression, `< 75 B` frame size, and idempotent retry deduplication. |

---

## 2. Binary Wire Protocol (`microPacket.mjs`)

Instead of sending JSON or XML/Protobuf over persistent sockets, **meeragram** packs messages into compact binary frames:

### Message Frame Layout (`encodeFrame`)

| Offset | Size | Field | Description |
| :--- | :--- | :--- | :--- |
| `0` | 1 B | `version \| flags` | High nibble = `0x1` (version); bit `0` = `FLAG_COMPRESSED` (`0x01`). |
| `1..3` | 3 B | `roomHash` | 24-bit FNV-1a hash of `roomId` (`hashRoomId`). |
| `4..5` | 2 B | `seqId` | 16-bit server-assigned sequence number per room. |
| `6..7` | 2 B | `payloadLen` | 16-bit byte length of the frame body. |
| `8` | 1 B | `senderLen` | Byte length of sender name (capped at 24 chars). |
| `9..` | *N* B | `senderBytes` | UTF-8 sender display name. |
| `+4` | 4 B | `clientMsgId` | Random 32-bit unsigned ID for idempotent retry deduplication. |
| `...` | *M* B | `textBytes` | Dictionary-compressed bytes or raw UTF-8 (whichever is smaller). |

- **Total framing overhead:** `13 bytes` + `senderLen` (8 B header + 1 B `senderLen` + 4 B `clientMsgId`).
- **Adaptive compression:** `encodeFrame()` compares `compressText(text).length` against raw UTF-8 byte length and only sets `FLAG_COMPRESSED` when compression actually saves bytes.
- **Bilingual + general chat token dictionary:** Maps 126 common English, Hinglish, general-chat, and punctuation tokens into single-byte codes (`0x80..0xFD`), escaping any raw non-ASCII UTF-8 bytes (`>= 0x80`) with `0xFE` so Unicode/Hindi/emojis remain 100% lossless.

### Push-Triggered Delta Sync (`GET /events` + `POST /sync`)

- **Persistent SSE Wakeup (`GET /events?roomId=...`):** Instead of polling every few seconds, the client holds a single lightweight Server-Sent Events stream (closed automatically when offline or tab is hidden). The server pushes `event: sync\ndata: <seq>` only when a new message is added to that room.
- **Sync Request (`encodeSyncRequest`):**
  `[3B roomHash][2B lastSeenSeq][1B frameCount]` + `[2B frameLen + frameBytes]...`
  → **6 bytes** of application payload when fetching with 0 queued outgoing messages.
- **Sync Response (`encodeSyncResponse`):**
  `[2B latestSeq][1B frameCount]` + `[2B frameLen + frameBytes]...`
  → **3 bytes** of application payload when there are 0 new messages.
- **Note on real wire cost:** That `9 B` (`6 B` up + `3 B` down) is **application payload only**; each `POST /sync` still carries HTTP headers (~200–500+ bytes) plus TCP/TLS framing, which is why **meeragram** triggers `POST /sync` only on send, reconnect, or SSE push rather than on an idle timer.

---

## 3. Offline-First, Bounded Storage & Idempotent Reliability

1. **Local-First Writes:** Submitting a message immediately saves it to IndexedDB (`messages` and `outbox`) and renders it in the UI, even with zero connectivity.
2. **Burst Batching:** When signal returns (or **Burst Sync ↻** / SSE wakeup fires), `burstSync()` packs all queued `outbox` frames into a single `POST /sync` request.
3. **Dropped-ACK Deduplication:** If the network drops *after* the server receives a batch but *before* the client gets the response, the client retries safely. `relay.mjs` tracks `${sender}:${clientMsgId}` in `room.seenClientIds` (capped at 1,000 entries) and ignores duplicates.
4. **Bounded Storage:** `relay.mjs` caps each room at **200** recent messages in RAM, and the PWA caps IndexedDB `messages` at **500** entries so neither memory nor disk grows unboundedly.
5. **Cache-First Shell (`sw.js`):** Static shell assets (`/`, `/protocol/microPacket.mjs`, `/manifest.webmanifest`) are served **cache-first** to avoid redundant network requests on reload.

---

## 4. Efficiency Comparison vs. WhatsApp (Honest Breakdown)

WhatsApp is a production mobile messaging platform engineered for flaky cellular networks, end-to-end encryption, rich media, and battery/radio efficiency. **meeragram** is a lightweight text-first PWA that optimizes for **small application-level payloads**, **push-triggered delta HTTP bursts**, and **tiny code/install footprint**:

| Dimension | meeragram | WhatsApp | Notes |
| :--- | :--- | :--- | :--- |
| **Application Payload per Text** | **~25–75 B** plain, or **+28 B** (`12 B IV + 16 B GCM tag`) with E2EE | **Larger per-stanza payload** (Noise/Protobuf framing, JIDs, timestamps, E2EE Signal ratchet headers) | Compresses plaintext *before* AES-256-GCM encryption; avoids multi-device fan-out metadata. |
| **Idle Connection** | **1 SSE stream** (`GET /events`), 0 idle `POST /sync` polling; disconnects when hidden/offline | **1 persistent TCP/Noise socket** with periodic keepalives | Avoids the ~180 KB+/hr idle polling cost while keeping real-time message delivery. |
| **Dictionary Compression** | **Pre-shared 1-byte token codec** (126 tokens) | Standard transport/protobuf encoding without a shared conversational phrase dictionary | Collapses common English/Hinglish/chat words from 4–8 bytes down to **1 byte** on the first message. *(Does not compress other scripts/languages.)* |
| **Offline Burst Batching** | Queues binary frames in IndexedDB `outbox` and flushes in **one `POST /sync`** | Replays individual encrypted stanzas + delivery/read receipts | One HTTP round-trip flushes all queued outgoing messages and pulls missed incoming ones together. |
| **Install & Server Footprint** | **1 HTML file + 1 tiny JS module + SW** (tens of KB, 0 npm packages) | **100+ MB native app** / heavy Web client + distributed BEAM/media backend | This is **install/code footprint**, not ongoing network efficiency; the PWA still downloads the shell once and runs inside a browser. |

### Remaining Trade-offs & Unmeasured Claims
- **Unmeasured vs. WhatsApp on Real Networks:** Lower application-layer frame sizes (`microPacket.mjs`) are verified in unit tests, but **total bytes on the wire** are **not yet measured** in DevTools Network or Wireshark against WhatsApp over the same idle + conversation scenario.
- **Estimated Keepalive Cost:** At one `event: ping\ndata:\n\n` every 25s (~144 pings/hour, ~20 B payload, ~40–60 B with TLS record overhead), idle SSE keepalive traffic is estimated at **~6–9 KB/hour** (excluding reconnects on flaky 2G). This is an estimate, not a measured figure.
- **Close-on-Hidden Trade-off:** Closing `EventSource` after a **60-second grace period** when `document.hidden` saves data and battery, **but** without Web Push a backgrounded PWA receives **no pushes after that grace period** (catching up only when the tab becomes visible again). Compared with WhatsApp, which delivers background notifications via APNs/FCM/persistent sockets, a long-hidden tab will miss real-time alerts.
- **No Media or Forward Secrecy:** Unlike Signal-protocol E2EE (which rotates per-message keys for forward secrecy), meeragram uses a shared room passphrase (`PBKDF2-SHA256`, 100k iterations → `AES-256-GCM` with fresh 12 B random IV per message + 16 B GCM tag = **28 bytes** overhead, AAD-bound to `roomId:sender`, compressing plaintext *before* encrypting). The relay never sees plaintext, though metadata (`roomHash`, `sender`, `clientMsgId`, and message timing) remains visible to the relay for routing/dedup.
- **Fixed Dictionary Scope:** Other languages and scripts outside the 126-token English/Hinglish dictionary fall back to raw UTF-8 or escaped bytes.
- **Mixed-Version Compatibility & SW Updates:** Frames use `VERSION = 0x2` (while `decodeFrame` accepts `v1` and `v2`, failing loudly on unknown versions). `relay.mjs` re-encodes missed frames as `v1` for legacy clients (`X-Meeragram-Proto` != `2`), emits `event: proto` on `/events` stream open, and the PWA auto-reloads on Service Worker `controllerchange`.
- **SSE Keepalives & Fallback:** `GET /events` sends `: ping\n\n` every 25s and cleans up subscribers on `close`/`error`; the client uses exponential backoff (`3s` → `60s`) on `EventSource` errors plus a 3-minute visible-tab safety-net sync.
- **Ephemeral Server State:** `relay.mjs` keeps the latest 200 messages per room in RAM rather than a persistent database.
