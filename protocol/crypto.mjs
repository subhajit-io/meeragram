// Zero-dependency End-to-End Encryption (ECDH P-256 + HKDF-SHA256 + AES-256-GCM)
// Works in both modern browsers (Web Crypto API) and Node.js 20+ (globalThis.crypto.subtle)

const textEncoder = new TextEncoder();

function toBase64(u8) {
  let bin = "";
  for (let i = 0; i < u8.length; i++) bin += String.fromCharCode(u8[i]);
  return btoa(bin);
}

function fromBase64(b64) {
  const bin = atob(b64);
  const u8 = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) u8[i] = bin.charCodeAt(i);
  return u8;
}

export async function generateIdentityKeyPair() {
  const kp = await globalThis.crypto.subtle.generateKey(
    { name: "ECDH", namedCurve: "P-256" },
    true,
    ["deriveBits"]
  );
  const rawPub = new Uint8Array(await globalThis.crypto.subtle.exportKey("raw", kp.publicKey));
  const hashBuf = new Uint8Array(await globalThis.crypto.subtle.digest("SHA-256", rawPub));
  // 6 unambiguous alphanumeric chars (~887M combinations) derived from public key SHA-256
  const alphabet = "23456789abcdefghjkmnpqrstuvwxyz";
  let shortId = "";
  for (let i = 0; i < 6; i++) {
    shortId += alphabet[hashBuf[i] % alphabet.length];
  }
  const privJwk = await globalThis.crypto.subtle.exportKey("jwk", kp.privateKey);
  return {
    userId: shortId,
    pubKeyB64: toBase64(rawPub),
    privJwk,
    publicKey: kp.publicKey,
    privateKey: kp.privateKey,
  };
}

export async function importPublicKeyB64(b64) {
  const raw = fromBase64(b64);
  return globalThis.crypto.subtle.importKey(
    "raw",
    raw,
    { name: "ECDH", namedCurve: "P-256" },
    true,
    []
  );
}

export async function importPrivateKeyJwk(jwk) {
  return globalThis.crypto.subtle.importKey(
    "jwk",
    jwk,
    { name: "ECDH", namedCurve: "P-256" },
    false,
    ["deriveBits"]
  );
}

export async function deriveEcdhSharedKey(myPrivateKey, peerPublicKey, roomId) {
  const sharedBits = await globalThis.crypto.subtle.deriveBits(
    { name: "ECDH", public: peerPublicKey },
    myPrivateKey,
    256
  );
  const hkdfKey = await globalThis.crypto.subtle.importKey(
    "raw",
    sharedBits,
    "HKDF",
    false,
    ["deriveKey"]
  );
  return globalThis.crypto.subtle.deriveKey(
    {
      name: "HKDF",
      hash: "SHA-256",
      salt: textEncoder.encode(`meeragram-ecdh:${String(roomId)}`),
      info: textEncoder.encode("aes-256-gcm"),
    },
    hkdfKey,
    { name: "AES-GCM", length: 256 },
    false,
    ["encrypt", "decrypt"]
  );
}

export async function deriveRoomKey(roomId, passphrase) {
  const subtle = globalThis.crypto?.subtle;
  if (!subtle) throw new Error("Web Crypto API unavailable");

  const baseKey = await subtle.importKey(
    "raw",
    textEncoder.encode(String(passphrase)),
    "PBKDF2",
    false,
    ["deriveKey"]
  );

  const salt = textEncoder.encode(`meeragram-e2ee:${String(roomId)}`);
  return subtle.deriveKey(
    {
      name: "PBKDF2",
      salt,
      iterations: 100000,
      hash: "SHA-256",
    },
    baseKey,
    { name: "AES-GCM", length: 256 },
    false,
    ["encrypt", "decrypt"]
  );
}

function buildAad(roomId, sender) {
  return textEncoder.encode(`${String(roomId)}:${String(sender).slice(0, 24)}`);
}

// Returns [12B IV][ciphertext + 16B GCM auth tag]
export async function encryptPayload(key, plainBytes, { roomId, sender }) {
  const iv = globalThis.crypto.getRandomValues(new Uint8Array(12));
  const encrypted = await globalThis.crypto.subtle.encrypt(
    {
      name: "AES-GCM",
      iv,
      additionalData: buildAad(roomId, sender),
    },
    key,
    plainBytes
  );
  const cipherBytes = new Uint8Array(encrypted);
  const out = new Uint8Array(12 + cipherBytes.length);
  out.set(iv, 0);
  out.set(cipherBytes, 12);
  return out;
}

export async function decryptPayload(key, encryptedBytes, { roomId, sender }) {
  if (encryptedBytes.length < 28) {
    throw new Error("Encrypted payload too short");
  }
  const iv = encryptedBytes.subarray(0, 12);
  const cipherBytes = encryptedBytes.subarray(12);
  const decrypted = await globalThis.crypto.subtle.decrypt(
    {
      name: "AES-GCM",
      iv,
      additionalData: buildAad(roomId, sender),
    },
    key,
    cipherBytes
  );
  return new Uint8Array(decrypted);
}
