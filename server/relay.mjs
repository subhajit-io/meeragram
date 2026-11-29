import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";
import crypto from "node:crypto";
import { DatabaseSync } from "node:sqlite";
import { fileURLToPath } from "node:url";
import {
  decodeSyncRequest,
  encodeFrame,
  encodeSyncResponse,
  hashRoomId,
  MAX_FRAME_BYTES,
} from "../protocol/microPacket.mjs";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT_DIR = path.resolve(__dirname, "..");

const MAX_ROOM_MESSAGES = 200;
const MAX_SEEN_IDS = 1000;
const APP_VERSION = "1.2.0";
const APP_VERSION_CODE = 2;

// Persistent SQLite-backed room & user store (defaults to :memory: for unit tests)
export function createRelayStore(dbPath = ":memory:") {
  const db = new DatabaseSync(dbPath);
  db.exec(`
    PRAGMA journal_mode = WAL;
    CREATE TABLE IF NOT EXISTS users (
      handle TEXT PRIMARY KEY,
      pub_key TEXT NOT NULL DEFAULT '',
      last_seen INTEGER NOT NULL
    );
    CREATE TABLE IF NOT EXISTS room_seq (
      room_hash INTEGER PRIMARY KEY,
      seq INTEGER NOT NULL DEFAULT 0
    );
    CREATE TABLE IF NOT EXISTS messages (
      room_hash INTEGER NOT NULL,
      seq_id INTEGER NOT NULL,
      client_msg_id INTEGER NOT NULL,
      sender TEXT NOT NULL,
      text TEXT,
      encrypted INTEGER NOT NULL DEFAULT 0,
      is_compressed INTEGER NOT NULL DEFAULT 0,
      ciphertext BLOB,
      frame BLOB NOT NULL,
      PRIMARY KEY (room_hash, seq_id)
    );
    CREATE TABLE IF NOT EXISTS seen_ids (
      room_hash INTEGER NOT NULL,
      dedupe_key TEXT NOT NULL,
      seq_id INTEGER NOT NULL,
      PRIMARY KEY (room_hash, dedupe_key)
    );
  `);

  const rooms = new Map();
  const inboxListeners = new Map(); // handle -> Set<listener>

  function getRoom(roomHash) {
    if (!rooms.has(roomHash)) {
      const row = db.prepare("SELECT seq FROM room_seq WHERE room_hash = ?").get(roomHash);
      const seq = row ? row.seq : 0;
      const msgs = db.prepare(
        "SELECT seq_id, client_msg_id, sender, text, encrypted, is_compressed, ciphertext, frame FROM messages WHERE room_hash = ? ORDER BY seq_id ASC"
      ).all(roomHash).map((r) => ({
        seqId: r.seq_id,
        clientMsgId: r.client_msg_id,
        sender: r.sender,
        text: r.text,
        encrypted: r.encrypted === 1,
        isCompressed: r.is_compressed === 1,
        ciphertext: r.ciphertext ? new Uint8Array(r.ciphertext) : null,
        frame: new Uint8Array(r.frame),
      }));
      const seenRows = db.prepare("SELECT dedupe_key FROM seen_ids WHERE room_hash = ? ORDER BY seq_id ASC").all(roomHash);
      rooms.set(roomHash, {
        seq,
        messages: msgs,
        seenClientIds: new Set(seenRows.map((r) => r.dedupe_key)),
        listeners: new Set(),
        readBy: new Map(),
      });
    }
    return rooms.get(roomHash);
  }

  function subscribe(roomHash, listener) {
    const room = getRoom(roomHash);
    room.listeners.add(listener);
    return () => room.listeners.delete(listener);
  }

  function deriveIdFromPubKeyB64(pubKeyB64) {
    const raw = Buffer.from(pubKeyB64, "base64");
    if (raw.length !== 65 || raw[0] !== 0x04) return null;
    const hash = crypto.createHash("sha256").update(raw).digest();
    const alphabet = "23456789abcdefghjkmnpqrstuvwxyz";
    let id = "";
    for (let i = 0; i < 6; i++) id += alphabet[hash[i] % alphabet.length];
    return id;
  }

  function registerUser(handle, pubKey = "") {
    const clean = String(handle || "").trim().toLowerCase().replace(/^@+/, "").slice(0, 24);
    const cleanKey = String(pubKey || "").trim();
    if (!clean) return null;
    if (cleanKey) {
      const expected = deriveIdFromPubKeyB64(cleanKey);
      if (!expected || expected !== clean) {
        return { error: "Public key does not match User ID" };
      }
    } else {
      const existing = db.prepare("SELECT pub_key FROM users WHERE handle = ?").get(clean);
      if (existing && existing.pub_key) {
        return { error: "Cannot overwrite key-bound User ID without matching public key" };
      }
    }
    db.prepare(
      "INSERT INTO users (handle, pub_key, last_seen) VALUES (?, ?, ?) ON CONFLICT(handle) DO UPDATE SET pub_key = excluded.pub_key, last_seen = excluded.last_seen"
    ).run(clean, cleanKey, Date.now());
    return { handle: clean };
  }

  function getUserPubKey(handle) {
    const clean = String(handle || "").trim().toLowerCase().replace(/^@+/, "");
    const row = db.prepare("SELECT pub_key FROM users WHERE handle = ?").get(clean);
    return row ? row.pub_key : "";
  }

  function listUsers(query = "") {
    const q = String(query || "").trim().toLowerCase().replace(/^@+/, "");
    const rows = q
      ? db.prepare("SELECT handle FROM users WHERE handle LIKE ? ORDER BY last_seen DESC LIMIT 30").all(`%${q}%`)
      : db.prepare("SELECT handle FROM users ORDER BY last_seen DESC LIMIT 30").all();
    return rows.map((r) => r.handle);
  }

  function subscribeInbox(handle, listener) {
    const clean = String(handle || "").trim().toLowerCase().replace(/^@+/, "");
    if (!clean) return () => {};
    if (!inboxListeners.has(clean)) inboxListeners.set(clean, new Set());
    inboxListeners.get(clean).add(listener);
    return () => inboxListeners.get(clean)?.delete(listener);
  }

  function notifyInbox(toHandle) {
    const to = String(toHandle || "").trim().toLowerCase().replace(/^@+/, "");
    if (!to) return;
    const listeners = inboxListeners.get(to);
    if (!listeners) return;
    for (const fn of listeners) fn();
  }

  function processSyncBinary(reqBytes, targetVersion = 1) {
    const { roomHash, lastSeenSeq, frames } = decodeSyncRequest(reqBytes);
    const room = getRoom(roomHash);
    let added = false;

    for (const msg of frames) {
      const dedupeKey = `${msg.sender}:${msg.clientMsgId}`;
      if (msg.clientMsgId !== 0 && room.seenClientIds.has(dedupeKey)) {
        continue; // Idempotent retry: ignore duplicate
      }
      if (msg.clientMsgId !== 0) {
        room.seenClientIds.add(dedupeKey);
        db.prepare("INSERT OR IGNORE INTO seen_ids (room_hash, dedupe_key, seq_id) VALUES (?, ?, ?)").run(
          roomHash,
          dedupeKey,
          room.seq + 1
        );
        if (room.seenClientIds.size > MAX_SEEN_IDS) {
          const oldestKey = room.seenClientIds.values().next().value;
          room.seenClientIds.delete(oldestKey);
          db.prepare("DELETE FROM seen_ids WHERE room_hash = ? AND dedupe_key = ?").run(roomHash, oldestKey);
        }
      }
      room.seq += 1;
      db.prepare(
        "INSERT INTO room_seq (room_hash, seq) VALUES (?, ?) ON CONFLICT(room_hash) DO UPDATE SET seq = excluded.seq"
      ).run(roomHash, room.seq);
      const storedFrame = encodeFrame({
        roomId: roomHash,
        seqId: room.seq,
        clientMsgId: msg.clientMsgId,
        sender: msg.sender,
        text: msg.text,
        encrypted: msg.encrypted,
        isCompressed: msg.isCompressed,
        ciphertext: msg.ciphertext,
      });
      db.prepare(
        "INSERT OR REPLACE INTO messages (room_hash, seq_id, client_msg_id, sender, text, encrypted, is_compressed, ciphertext, frame) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
      ).run(
        roomHash,
        room.seq,
        msg.clientMsgId,
        msg.sender,
        msg.text ?? null,
        msg.encrypted ? 1 : 0,
        msg.isCompressed ? 1 : 0,
        msg.ciphertext ? Buffer.from(msg.ciphertext) : null,
        Buffer.from(storedFrame)
      );
      room.messages.push({
        seqId: room.seq,
        clientMsgId: msg.clientMsgId,
        sender: msg.sender,
        text: msg.text,
        encrypted: msg.encrypted,
        isCompressed: msg.isCompressed,
        ciphertext: msg.ciphertext,
        frame: storedFrame,
      });
      if (room.messages.length > MAX_ROOM_MESSAGES) {
        const evicted = room.messages.shift();
        db.prepare("DELETE FROM messages WHERE room_hash = ? AND seq_id = ?").run(roomHash, evicted.seqId);
      }
      added = true;
    }

    if (added) {
      for (const notify of room.listeners) {
        notify(room.seq);
      }
    }

    const missedFrames = [];
    for (const m of room.messages.filter((msg) => msg.seqId > lastSeenSeq).slice(-50)) {
      if (targetVersion === 1) {
        try {
          missedFrames.push(
            encodeFrame({
              roomId: roomHash,
              seqId: m.seqId,
              clientMsgId: m.clientMsgId,
              sender: m.sender,
              text: m.text,
              encrypted: m.encrypted,
              isCompressed: m.isCompressed,
              ciphertext: m.ciphertext,
              version: 1,
            })
          );
        } catch {
          // If v1 re-encoding exceeds MAX_FRAME_BYTES, truncate text so latestSeq never silently drops a message
          if (!m.encrypted && typeof m.text === "string") {
            let lo = 0;
            let hi = m.text.length;
            let best = null;
            while (lo <= hi) {
              const mid = (lo + hi) >> 1;
              const candidate = m.text.slice(0, mid) + "…";
              try {
                best = encodeFrame({
                  roomId: roomHash,
                  seqId: m.seqId,
                  clientMsgId: m.clientMsgId,
                  sender: m.sender,
                  text: candidate,
                  version: 1,
                });
                lo = mid + 1;
              } catch {
                hi = mid - 1;
              }
            }
            if (best) missedFrames.push(best);
          }
        }
      } else {
        missedFrames.push(m.frame);
      }
    }

    return encodeSyncResponse({
      latestSeq: room.seq,
      frames: missedFrames,
    });
  }

  return {
    processSyncBinary,
    getRoom,
    subscribe,
    registerUser,
    getUserPubKey,
    listUsers,
    subscribeInbox,
    notifyInbox,
  };
}

const MIME_TYPES = {
  ".html": "text/html; charset=utf-8",
  ".mjs": "application/javascript; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".webmanifest": "application/manifest+json; charset=utf-8",
  ".svg": "image/svg+xml",
};

export function createRelayServer(store = createRelayStore()) {
  const srv = http.createServer(async (req, res) => {
    const urlPath = (req.url || "/").split("?")[0];

    // Allow native mobile WebView (Capacitor) to call the relay across origins
    res.setHeader("Access-Control-Allow-Origin", "*");
    res.setHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
    res.setHeader("Access-Control-Allow-Headers", "Content-Type, X-Meeragram-Proto, X-Meeragram-Wakeup, X-Meeragram-Read-Seq");
    res.setHeader("Access-Control-Expose-Headers", "X-Meeragram-Proto, X-Meeragram-Server-Proto");
    if (req.method === "OPTIONS") {
      res.writeHead(204);
      res.end();
      return;
    }

    if (req.method === "POST" && urlPath === "/sync") {
      try {
        const chunks = [];
        for await (const chunk of req) chunks.push(chunk);
        const body = Buffer.concat(chunks);
        const clientProto = req.headers["x-meeragram-proto"] === "2" ? 2 : 1;
        const wakeupTo = String(req.headers["x-meeragram-wakeup"] || "").trim().toLowerCase();

        const resBytes = store.processSyncBinary(new Uint8Array(body), clientProto);
        if (wakeupTo) {
          store.notifyInbox(wakeupTo);
        }
        res.writeHead(200, {
          "Content-Type": "application/octet-stream",
          "Content-Length": resBytes.length,
          "Cache-Control": "no-store",
          "X-Meeragram-Proto": String(clientProto),
          "X-Meeragram-Server-Proto": "2",
        });
        res.end(Buffer.from(resBytes));
      } catch (err) {
        res.writeHead(400, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ error: err.message || "Invalid binary sync frame" }));
      }
      return;
    }

    if (req.method === "POST" && urlPath === "/register") {
      try {
        const chunks = [];
        for await (const chunk of req) chunks.push(chunk);
        const parsed = JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}");
        const result = store.registerUser(parsed.handle, parsed.pubKey || "");
        if (!result) {
          res.writeHead(400, { "Content-Type": "application/json" });
          res.end(JSON.stringify({ error: "Handle required" }));
          return;
        }
        if (result.error) {
          res.writeHead(403, { "Content-Type": "application/json" });
          res.end(JSON.stringify({ error: result.error }));
          return;
        }
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ ok: true, handle: result.handle }));
      } catch {
        res.writeHead(400, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ error: "Invalid JSON" }));
      }
      return;
    }

    if (req.method === "GET" && urlPath === "/pubkey") {
      const fullUrl = new URL(req.url, "http://localhost");
      const handle = fullUrl.searchParams.get("handle") || "";
      const pubKey = store.getUserPubKey(handle);
      if (!pubKey) {
        res.writeHead(404, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ error: "Public key not found" }));
        return;
      }
      res.writeHead(200, { "Content-Type": "application/json", "Cache-Control": "no-store" });
      res.end(JSON.stringify({ handle, pubKey }));
      return;
    }

    if (req.method === "GET" && urlPath === "/users") {
      const fullUrl = new URL(req.url, "http://localhost");
      const q = fullUrl.searchParams.get("q") || "";
      res.writeHead(200, { "Content-Type": "application/json", "Cache-Control": "no-store" });
      res.end(JSON.stringify({ users: store.listUsers(q) }));
      return;
    }

    if (req.method === "GET" && urlPath === "/inbox-events") {
      const fullUrl = new URL(req.url, "http://localhost");
      const handle = fullUrl.searchParams.get("handle") || "";
      res.writeHead(200, {
        "Content-Type": "text/event-stream; charset=utf-8",
        "Cache-Control": "no-cache",
        Connection: "keep-alive",
      });
      res.write("event: ping\ndata:\n\n");
      const unsub = store.subscribeInbox(handle, () => {
        if (!res.writableEnded) {
          res.write("event: dm\ndata: {}\n\n");
        }
      });
      const pingTimer = setInterval(() => {
        if (!res.writableEnded) res.write("event: ping\ndata:\n\n");
      }, 25000);
      const cleanup = () => {
        clearInterval(pingTimer);
        unsub();
      };
      req.on("close", cleanup);
      res.on("close", cleanup);
      res.on("error", cleanup);
      return;
    }

    if (req.method === "GET" && urlPath === "/events") {
      const fullUrl = new URL(req.url, "http://localhost");
      const roomParam = fullUrl.searchParams.get("roomId") || "";
      const handleParam = fullUrl.searchParams.get("handle") || "";
      const roomHash = roomParam ? hashRoomId(roomParam) : 0;
      const room = roomParam ? store.getRoom(roomHash) : null;

      res.writeHead(200, {
        "Content-Type": "text/event-stream; charset=utf-8",
        "Cache-Control": "no-cache",
        Connection: "keep-alive",
      });
      res.write(room ? `event: proto\ndata: 2\n\nevent: sync\ndata: ${room.seq}\n\n` : "event: proto\ndata: 2\n\n");

      const unsubscribeRoom = room
        ? store.subscribe(roomHash, (seq) => {
            if (!res.writableEnded) res.write(`event: sync\ndata: ${seq}\n\n`);
          })
        : () => {};

      const unsubscribeInbox = handleParam
        ? store.subscribeInbox(handleParam, () => {
            if (!res.writableEnded) res.write("event: dm\ndata: {}\n\n");
          })
        : () => {};

      // Single multiplexed 25s ping event (cuts idle SSE traffic in half vs 2 streams)
      const pingTimer = setInterval(() => {
        if (!res.writableEnded) res.write("event: ping\ndata:\n\n");
      }, 25000);

      const cleanup = () => {
        clearInterval(pingTimer);
        unsubscribeRoom();
        unsubscribeInbox();
      };
      req.on("close", cleanup);
      res.on("close", cleanup);
      res.on("error", cleanup);
      return;
    }

    if (req.method === "GET" && urlPath === "/version") {
      res.writeHead(200, { "Content-Type": "application/json", "Cache-Control": "no-store" });
      res.end(
        JSON.stringify({
          version: APP_VERSION,
          versionCode: APP_VERSION_CODE,
          proto: 2,
          apkUrl: "/app-latest.apk",
        })
      );
      return;
    }

    if (req.method === "GET" && urlPath === "/app-latest.apk") {
      const apkPath = path.join(ROOT_DIR, "meeragram-native.apk");
      if (fs.existsSync(apkPath) && fs.statSync(apkPath).isFile()) {
        const stat = fs.statSync(apkPath);
        res.writeHead(200, {
          "Content-Type": "application/vnd.android.package-archive",
          "Content-Length": stat.size,
          "Content-Disposition": "attachment; filename=\"meeragram-native.apk\"",
        });
        fs.createReadStream(apkPath).pipe(res);
      } else {
        res.writeHead(404);
        res.end("APK not built");
      }
      return;
    }

    if (req.method === "GET" && urlPath === "/health") {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: true, mode: "micro-binary-relay" }));
      return;
    }

    // Serve minimal PWA shell and shared protocol module
    let filePath;
    if (urlPath === "/") {
      filePath = path.join(ROOT_DIR, "public", "index.html");
    } else if (urlPath === "/protocol/microPacket.mjs") {
      filePath = path.join(ROOT_DIR, "protocol", "microPacket.mjs");
    } else if (urlPath === "/protocol/crypto.mjs") {
      filePath = path.join(ROOT_DIR, "protocol", "crypto.mjs");
    } else {
      const safeRel = path.normalize(urlPath).replace(/^(\.\.(\/|\\|$))+/, "");
      filePath = path.join(ROOT_DIR, "public", safeRel);
    }

    if (fs.existsSync(filePath) && fs.statSync(filePath).isFile()) {
      const ext = path.extname(filePath);
      const isNoCache = urlPath === "/" || urlPath === "/sw.js" || ext === ".html";
      const acceptGzip = String(req.headers["accept-encoding"] || "").includes("gzip");
      const raw = fs.readFileSync(filePath);
      const headers = {
        "Content-Type": MIME_TYPES[ext] || "application/octet-stream",
        "Cache-Control": isNoCache ? "no-store" : "public, max-age=300",
        Vary: "Accept-Encoding",
      };
      if (acceptGzip) {
        const gz = zlib.gzipSync(raw);
        headers["Content-Encoding"] = "gzip";
        headers["Content-Length"] = gz.length;
        res.writeHead(200, headers);
        res.end(gz);
      } else {
        headers["Content-Length"] = raw.length;
        res.writeHead(200, headers);
        res.end(raw);
      }
      return;
    }

    res.writeHead(404);
    res.end("Not Found");
  });
  // Reuse TCP/TLS connections across burst syncs on 2G links
  srv.keepAliveTimeout = 65000;
  srv.headersTimeout = 66000;
  return srv;
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  const PORT = Number(process.env.PORT || 3777);
  const dbPath = process.env.MERAGRAM_DB || path.join(ROOT_DIR, "meeragram-relay.db");
  const server = createRelayServer(createRelayStore(dbPath));
  server.listen(PORT, () => {
    console.log(`meeragram Micro-Relay running at http://localhost:${PORT} (SQLite: ${dbPath})`);
  });

  // Optional keepalive knock every 10 minutes when hosted on Render
  const knockUrl = process.env.KEEPALIVE_URL || process.env.RENDER_EXTERNAL_URL;
  if (knockUrl) {
    const healthUrl = `${knockUrl.replace(/\/+$/, "")}/health`;
    setInterval(() => {
      fetch(healthUrl).catch(() => {});
    }, 10 * 60 * 1000).unref();
  }
}
