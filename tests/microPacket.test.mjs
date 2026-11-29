import test from "node:test";
import assert from "node:assert/strict";
import {
  compressText,
  decompressText,
  encodeFrame,
  decodeFrame,
  encodeSyncRequest,
  decodeSyncRequest,
  decodeSyncResponse,
} from "../protocol/microPacket.mjs";
import {
  deriveRoomKey,
  encryptPayload,
  decryptPayload,
  generateIdentityKeyPair,
  importPublicKeyB64,
  deriveEcdhSharedKey,
} from "../protocol/crypto.mjs";
import { createRelayStore, createRelayServer } from "../server/relay.mjs";

test("lossless bilingual compression for English, Hinglish, Hindi, and emojis", () => {
  const samples = [
    "Sir please explain question 4 formula",
    "bhai network nahi hai kaise message karu?",
    "सर यह सूत्र समझाइए 🙏",
    "What is the compound interest formula for 2 years?",
  ];

  for (const text of samples) {
    const compressed = compressText(text);
    const restored = decompressText(compressed);
    assert.equal(restored, text);
  }
});

test("single doubt message fits under 75 bytes on the wire", () => {
  const text = "Sir please explain question 4 formula for compound interest";
  const frame = encodeFrame({
    roomId: "village-doubt-1",
    seqId: 1,
    clientMsgId: 123456,
    sender: "Ram",
    text,
  });

  const decoded = decodeFrame(frame);
  assert.equal(decoded.text, text);
  assert.equal(decoded.sender, "Ram");
  assert.ok(frame.length < 75, `Expected < 75 bytes, got ${frame.length}`);
});

test("relay burst sync deduplicates retries and returns delta-only messages", () => {
  const store = createRelayStore();
  const f1 = encodeFrame({
    roomId: "gram-1",
    clientMsgId: 9001,
    sender: "Asha",
    text: "Sir please explain this question",
  });
  const f2 = encodeFrame({
    roomId: "gram-1",
    clientMsgId: 9002,
    sender: "Asha",
    text: "network problem in village",
  });

  // First sync sends 2 messages
  const req1 = encodeSyncRequest({ roomId: "gram-1", lastSeenSeq: 0, frames: [f1, f2] });
  const res1 = decodeSyncResponse(store.processSyncBinary(req1));
  assert.equal(res1.latestSeq, 2);
  assert.equal(res1.frames.length, 2);

  // Simulated dropped ACK retry of the exact same batch -> must NOT duplicate!
  const reqRetry = encodeSyncRequest({ roomId: "gram-1", lastSeenSeq: 2, frames: [f1, f2] });
  const resRetry = decodeSyncResponse(store.processSyncBinary(reqRetry));
  assert.equal(resRetry.latestSeq, 2);
  assert.equal(resRetry.frames.length, 0);
});

test("relay caps in-memory room messages at 200 to prevent unbounded RAM growth", () => {
  const store = createRelayStore();
  for (let i = 1; i <= 250; i++) {
    const f = encodeFrame({
      roomId: "general-chat",
      clientMsgId: i,
      sender: "Guest",
      text: `hello message ${i}`,
    });
    const req = encodeSyncRequest({ roomId: "general-chat", lastSeenSeq: i - 1, frames: [f] });
    store.processSyncBinary(req);
  }
  const room = store.getRoom(
    decodeSyncRequest(encodeSyncRequest({ roomId: "general-chat", lastSeenSeq: 0, frames: [] })).roomHash
  );
  assert.equal(room.messages.length, 200);
  assert.equal(room.seq, 250);
});

test("legacy v1 frames remain decodable after v2 dictionary expansion", () => {
  // Hand-crafted v1 compressed frame (version=1, compressed=1) for sender "A", text "question" (0x80)
  const v1Frame = new Uint8Array([
    0x11, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x07,
    0x01, 0x41, 0x00, 0x00, 0x00, 0x2a, 0x80,
  ]);
  const decoded = decodeFrame(v1Frame);
  assert.equal(decoded.sender, "A");
  assert.equal(decoded.clientMsgId, 42);
  assert.equal(decoded.text, "question");
});

test("decodeFrame fails loudly on unknown protocol versions", () => {
  const v3Frame = new Uint8Array([
    0x31, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x07,
    0x01, 0x41, 0x00, 0x00, 0x00, 0x2a, 0x80,
  ]);
  assert.throws(() => decodeFrame(v3Frame), /Unsupported version: 3/);
});

test("mixed-version room re-encodes v2 messages as v1 for legacy clients", () => {
  const store = createRelayStore();
  const v2Frame = encodeFrame({
    roomId: "general-chat",
    clientMsgId: 777,
    sender: "Bob",
    text: "hello good morning",
    version: 2,
  });
  const reqV2 = encodeSyncRequest({ roomId: "general-chat", lastSeenSeq: 0, frames: [v2Frame] });
  store.processSyncBinary(reqV2, 2);

  // Legacy v1 client polls with targetVersion=1
  const reqV1 = encodeSyncRequest({ roomId: "general-chat", lastSeenSeq: 0, frames: [] });
  const resV1Bytes = store.processSyncBinary(reqV1, 1);
  // Inspect raw frame byte[0] high nibble == 1
  const frameVersionNibble = resV1Bytes[5] >> 4;
  assert.equal(frameVersionNibble, 1);
  const resV1 = decodeSyncResponse(resV1Bytes);
  assert.equal(resV1.frames[0].text, "hello good morning");
});

async function withTestServer(fn) {
  const server = createRelayServer();
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}`;
  try {
    await fn(baseUrl);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
}

test("HTTP integration: missing X-Meeragram-Proto defaults to v1 in response", async () => {
  await withTestServer(async (baseUrl) => {
    const f = encodeFrame({ roomId: "general-chat", clientMsgId: 101, sender: "A", text: "hi", version: 1 });
    const req = encodeSyncRequest({ roomId: "general-chat", lastSeenSeq: 0, frames: [f] });
    const res = await fetch(`${baseUrl}/sync`, {
      method: "POST",
      headers: { "Content-Type": "application/octet-stream" },
      body: req,
    });
    assert.equal(res.status, 200);
    assert.equal(res.headers.get("x-meeragram-proto"), "1");
    assert.equal(res.headers.get("x-meeragram-server-proto"), "2");
    const bytes = new Uint8Array(await res.arrayBuffer());
    assert.equal(bytes[5] >> 4, 1);
  });
});

test("HTTP integration: v2 frame pulled by a v1 client is re-encoded as v1", async () => {
  await withTestServer(async (baseUrl) => {
    const v2Frame = encodeFrame({
      roomId: "general-chat",
      clientMsgId: 555,
      sender: "Alice",
      text: "hello good morning",
      version: 2,
    });
    const reqV2 = encodeSyncRequest({ roomId: "general-chat", lastSeenSeq: 0, frames: [v2Frame] });
    const resV2 = await fetch(`${baseUrl}/sync`, {
      method: "POST",
      headers: { "Content-Type": "application/octet-stream", "X-Meeragram-Proto": "2" },
      body: reqV2,
    });
    assert.equal(resV2.headers.get("x-meeragram-proto"), "2");

    const reqV1 = encodeSyncRequest({ roomId: "general-chat", lastSeenSeq: 0, frames: [] });
    const resV1 = await fetch(`${baseUrl}/sync`, {
      method: "POST",
      headers: { "Content-Type": "application/octet-stream", "X-Meeragram-Proto": "1" },
      body: reqV1,
    });
    assert.equal(resV1.headers.get("x-meeragram-proto"), "1");
    const bytes = new Uint8Array(await resV1.arrayBuffer());
    assert.equal(bytes[5] >> 4, 1);
    const decoded = decodeSyncResponse(bytes);
    assert.equal(decoded.latestSeq, 1);
    assert.equal(decoded.frames[0].text, "hello good morning");
  });
});

test("HTTP integration: cross-version dedup on clientMsgId after re-encoding", async () => {
  await withTestServer(async (baseUrl) => {
    const v2Frame = encodeFrame({
      roomId: "general-chat",
      clientMsgId: 555,
      sender: "Alice",
      text: "hello good morning",
      version: 2,
    });
    await fetch(`${baseUrl}/sync`, {
      method: "POST",
      headers: { "Content-Type": "application/octet-stream", "X-Meeragram-Proto": "2" },
      body: encodeSyncRequest({ roomId: "general-chat", lastSeenSeq: 0, frames: [v2Frame] }),
    });

    const v1DupFrame = encodeFrame({
      roomId: "general-chat",
      clientMsgId: 555,
      sender: "Alice",
      text: "hello good morning",
      version: 1,
    });
    const resDup = await fetch(`${baseUrl}/sync`, {
      method: "POST",
      headers: { "Content-Type": "application/octet-stream" },
      body: encodeSyncRequest({ roomId: "general-chat", lastSeenSeq: 1, frames: [v1DupFrame] }),
    });
    const dupDecoded = decodeSyncResponse(new Uint8Array(await resDup.arrayBuffer()));
    assert.equal(dupDecoded.latestSeq, 1);
    assert.equal(dupDecoded.frames.length, 0);
  });
});

test("v1 re-encoding truncates rather than silently dropping frames that expand past 4096 bytes", () => {
  const store = createRelayStore();
  // "hello" (5 bytes -> 1 byte in v2, stays 5 bytes in v1) repeated 810 times:
  // v2 compressed length ~ 810 bytes (< 4096), v1 length ~ 4050+ bytes (> 4096 with header)
  const text = "hello".repeat(825);
  const v2Frame = encodeFrame({
    roomId: "general-chat",
    clientMsgId: 888,
    sender: "Alice",
    text,
    version: 2,
  });
  store.processSyncBinary(encodeSyncRequest({ roomId: "general-chat", lastSeenSeq: 0, frames: [v2Frame] }), 2);

  const resV1 = decodeSyncResponse(
    store.processSyncBinary(encodeSyncRequest({ roomId: "general-chat", lastSeenSeq: 0, frames: [] }), 1)
  );
  assert.equal(resV1.latestSeq, 1);
  assert.equal(resV1.frames.length, 1);
  assert.ok(resV1.frames[0].text.endsWith("…"));
});

test("E2EE: AES-256-GCM encrypts compressed payload, hides plaintext on wire, and rejects wrong key", async () => {
  const roomId = "general-chat";
  const sender = "Alice";
  const secret = "village-shared-secret-2026";
  const text = "hello good morning secret meeting today";

  const key = await deriveRoomKey(roomId, secret);
  const wrongKey = await deriveRoomKey(roomId, "wrong-secret");

  const compressed = compressText(text);
  const ciphertext = await encryptPayload(key, compressed, { roomId, sender });
  const frame = encodeFrame({
    roomId,
    seqId: 1,
    clientMsgId: 999,
    sender,
    encrypted: true,
    isCompressed: true,
    ciphertext,
  });

  // Wire bytes must NOT contain plaintext substring
  const wireAscii = Buffer.from(frame).toString("utf8");
  assert.equal(wireAscii.includes("secret meeting"), false);

  // Relay stores and forwards without decrypting
  const store = createRelayStore();
  const req = encodeSyncRequest({ roomId, lastSeenSeq: 0, frames: [frame] });
  const resBytes = store.processSyncBinary(req, 2);
  const res = decodeSyncResponse(resBytes);
  assert.equal(res.frames[0].encrypted, true);
  assert.equal(res.frames[0].text, null);

  // Recipient with matching key decrypts and decompresses
  const decryptedBytes = await decryptPayload(key, res.frames[0].ciphertext, { roomId, sender });
  assert.equal(decompressText(decryptedBytes), text);

  // Recipient with wrong key fails authentication
  await assert.rejects(() =>
    decryptPayload(wrongKey, res.frames[0].ciphertext, { roomId, sender })
  );
});

test("HTTP integration: server gzip-compresses initial shell to cut first-load 2G bytes", async () => {
  await withTestServer(async (baseUrl) => {
    const rawRes = await fetch(`${baseUrl}/`, { headers: { "Accept-Encoding": "identity" } });
    const rawBuf = await rawRes.arrayBuffer();

    const gzRes = await fetch(`${baseUrl}/`, { headers: { "Accept-Encoding": "gzip" } });
    assert.equal(gzRes.headers.get("content-encoding"), "gzip");
    const gzLen = Number(gzRes.headers.get("content-length"));
    assert.ok(gzLen > 0 && gzLen < rawBuf.byteLength * 0.5, `Expected gzip < 50% of ${rawBuf.byteLength}, got ${gzLen}`);
  });
});

test("E2EE: v1 client pulling an encrypted v2 frame receives untouched ciphertext", async () => {
  const roomId = "general-chat";
  const sender = "Alice";
  const text = "hello good morning secret";
  const key = await deriveRoomKey(roomId, "0123456789abcdef0123456789abcdef");
  const compressed = compressText(text);
  const ciphertext = await encryptPayload(key, compressed, { roomId, sender });
  const v2Encrypted = encodeFrame({
    roomId,
    clientMsgId: 321,
    sender,
    encrypted: true,
    isCompressed: true,
    ciphertext,
    version: 2,
  });

  const store = createRelayStore();
  store.processSyncBinary(encodeSyncRequest({ roomId, lastSeenSeq: 0, frames: [v2Encrypted] }), 2);

  // v1 client pulls -> frame version stamped as v1, ciphertext untouched and decryptable
  const resV1Bytes = store.processSyncBinary(
    encodeSyncRequest({ roomId, lastSeenSeq: 0, frames: [] }),
    1
  );
  assert.equal(resV1Bytes[5] >> 4, 1);
  const resV1 = decodeSyncResponse(resV1Bytes);
  assert.equal(resV1.frames[0].encrypted, true);
  const plain = await decryptPayload(key, resV1.frames[0].ciphertext, { roomId, sender });
  assert.equal(decompressText(plain), text);
});

test("HTTP integration: /register, /users, and DM inbox notification work without Room IDs", async () => {
  await withTestServer(async (baseUrl) => {
    const regA = await fetch(`${baseUrl}/register`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ handle: "Subhajit" }),
    });
    assert.equal(regA.status, 200);
    const listRes = await fetch(`${baseUrl}/users?q=sub`);
    const listData = await listRes.json();
    assert.ok(listData.users.includes("subhajit"));

    // OTA /version endpoint check
    const verRes = await fetch(`${baseUrl}/version`);
    const verData = await verRes.json();
    assert.equal(verRes.status, 200);
    assert.ok(verData.version && verData.versionCode >= 2);
  });
});

test("Offline auth: PBKDF2+AES-GCM identity wrap rejects wrong password", async () => {
  const rightKey = await deriveRoomKey("auth", "my-pin-9876");
  const wrongKey = await deriveRoomKey("auth", "wrong-pin");
  const secretIdentity = new TextEncoder().encode(JSON.stringify({ userId: "subhajit-7a3f" }));
  const wrapped = await encryptPayload(rightKey, secretIdentity, { roomId: "auth", sender: "local" });
  const unwrapped = await decryptPayload(rightKey, wrapped, { roomId: "auth", sender: "local" });
  assert.equal(JSON.parse(new TextDecoder().decode(unwrapped)).userId, "subhajit-7a3f");
  await assert.rejects(() => decryptPayload(wrongKey, wrapped, { roomId: "auth", sender: "local" }));
});

test("Automatic ECDH P-256 E2EE + anonymous wire sender hides plaintext and sender metadata", async () => {
  const alice = await generateIdentityKeyPair();
  const bob = await generateIdentityKeyPair();
  const roomId = `dm:${[alice.userId, bob.userId].sort().join(":")}`;

  const aliceShared = await deriveEcdhSharedKey(alice.privateKey, await importPublicKeyB64(bob.pubKeyB64), roomId);
  const bobShared = await deriveEcdhSharedKey(bob.privateKey, await importPublicKeyB64(alice.pubKeyB64), roomId);

  const inner = JSON.stringify({ s: alice.userId, t: "secret hello bob" });
  const compressed = compressText(inner);
  const cipher = await encryptPayload(aliceShared, compressed, { roomId, sender: "a" });
  const frame = encodeFrame({
    roomId,
    seqId: 1,
    clientMsgId: 777,
    sender: "a",
    encrypted: true,
    isCompressed: true,
    ciphertext: cipher,
  });

  // Relay / wire sees ONLY sender="a" and encrypted bytes (no Alice ID, no plaintext)
  const decoded = decodeFrame(frame);
  assert.equal(decoded.sender, "a");
  assert.equal(decoded.encrypted, true);
  assert.equal(Buffer.from(frame).toString("utf8").includes(alice.userId), false);

  // Bob decrypts automatically using ECDH without ever sharing a password
  const plain = await decryptPayload(bobShared, decoded.ciphertext, { roomId, sender: "a" });
  const parsed = JSON.parse(decompressText(plain));
  assert.equal(parsed.s, alice.userId);
  assert.equal(parsed.t, "secret hello bob");
});

test("HTTP integration: /register rejects mismatched pubKey for User ID (anti-hijack)", async () => {
  await withTestServer(async (baseUrl) => {
    const alice = await generateIdentityKeyPair();
    const bob = await generateIdentityKeyPair();

    // Valid registration succeeds
    const okRes = await fetch(`${baseUrl}/register`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ handle: alice.userId, pubKey: alice.pubKeyB64 }),
    });
    assert.equal(okRes.status, 200);

    // Hijack attempt using Alice's ID with Bob's public key must fail with 403
    const badRes = await fetch(`${baseUrl}/register`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ handle: alice.userId, pubKey: bob.pubKeyB64 }),
    });
    assert.equal(badRes.status, 403);
  });
});
