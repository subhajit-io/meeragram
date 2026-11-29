// Ultra-compact binary wire protocol + bilingual short-string dictionary codec
// Designed for 2G / 1-bar village networks (< 100 bytes per typical message)

const VERSION = 0x2;
const LEGACY_VERSION = 0x1;
const FLAG_COMPRESSED = 0x01;
const FLAG_ENCRYPTED = 0x02;
const ESCAPE_BYTE = 0xfe;
export const MAX_FRAME_BYTES = 4096;

// 126 high-frequency tokens (0x80..0xFD) for general chat + English/Hindi/Hinglish
const DICTIONARY = [
  "question", "explain", "formula", "please", "network", "problem", "answer", "teacher",
  "student", "chapter", "example", "homework", "village", "signal", "message", "offline",
  "because", "between", "through", "another", "before", "should", "could", "would",
  "number", "divide", "multiply", "subtract", "equation", "percent", "interest", "amount",
  "samajh", "nahi", "kaise", "kya", "hai", "hain", "bhai", "didi", "sir ", "madam ",
  "batao", "bataiye", "karo", "karen", "hota", "hoti", "iske", "iska", "baad", "pehle",
  "the ", "and ", "for ", "that ", "this ", "with ", "from ", "have ", "what ", "when ",
  "where ", "which ", "how ", "why ", "can ", "will ", "you ", "your ", "are ", "was ",
  "not ", "but ", "all ", "one ", "two ", "use ", "get ", "let ", "see ", "now ",
  "ing ", "tion", "ment", "ness", "able", "ight", "ough", "ther", "here", "wher",
  "http", "www.", ".com", "?", "!", "\n", "  ", ": ", ", ", ". ",
  "hello", "thanks", "okay", "good", "morning", "night", "today", "tomorrow",
  "time", "call", "send", "coming", "reached", "sorry", "haha", "nice",
  "sure", "wait", "done", "home", "work", "meeting", "check", "update",
];

const V1_DICTIONARY_LEN = 102;
const TOKEN_TO_CODE = new Map(DICTIONARY.map((tok, i) => [tok, 0x80 + i]));
const SORTED_TOKENS = [...DICTIONARY].sort((a, b) => b.length - a.length);
const V1_SORTED_TOKENS = DICTIONARY.slice(0, V1_DICTIONARY_LEN).sort((a, b) => b.length - a.length);

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder();

export function hashRoomId(roomId) {
  let h = 0x811c9dc5;
  for (let i = 0; i < roomId.length; i++) {
    h ^= roomId.charCodeAt(i);
    h = Math.imul(h, 0x01000193);
  }
  return h & 0xffffff; // 24-bit room hash
}

export function compressText(text, maxTokens = DICTIONARY.length) {
  const tokens = maxTokens <= V1_DICTIONARY_LEN ? V1_SORTED_TOKENS : SORTED_TOKENS;
  const out = [];
  let i = 0;
  while (i < text.length) {
    let matched = false;
    for (let t = 0; t < tokens.length; t++) {
      const tok = tokens[t];
      if (text.startsWith(tok, i)) {
        out.push(TOKEN_TO_CODE.get(tok));
        i += tok.length;
        matched = true;
        break;
      }
    }
    if (!matched) {
      const cp = text.codePointAt(i);
      const charStr = String.fromCodePoint(cp);
      const utf8 = textEncoder.encode(charStr);
      for (const b of utf8) {
        if (b >= 0x80) {
          out.push(ESCAPE_BYTE, b);
        } else {
          out.push(b);
        }
      }
      i += charStr.length;
    }
  }
  return new Uint8Array(out);
}

export function decompressText(bytes) {
  const raw = [];
  for (let i = 0; i < bytes.length; i++) {
    const b = bytes[i];
    if (b === ESCAPE_BYTE && i + 1 < bytes.length) {
      raw.push(bytes[++i]);
    } else if (b >= 0x80 && b - 0x80 < DICTIONARY.length) {
      const tokBytes = textEncoder.encode(DICTIONARY[b - 0x80]);
      for (const tb of tokBytes) raw.push(tb);
    } else {
      raw.push(b);
    }
  }
  return textDecoder.decode(new Uint8Array(raw));
}

export function encodeFrame({
  roomId,
  seqId = 0,
  clientMsgId = 0,
  sender = "user",
  text = "",
  encrypted = false,
  isCompressed = false,
  ciphertext = null,
  version = VERSION,
}) {
  const frameVersion = version === LEGACY_VERSION ? LEGACY_VERSION : VERSION;
  const roomHash = typeof roomId === "number" ? roomId & 0xffffff : hashRoomId(String(roomId));
  const senderBytes = textEncoder.encode(String(sender).slice(0, 24));

  let useCompressed = false;
  let textBytes;
  if (encrypted && ciphertext) {
    useCompressed = Boolean(isCompressed);
    textBytes = ciphertext instanceof Uint8Array ? ciphertext : new Uint8Array(ciphertext);
  } else {
    const rawUtf8 = textEncoder.encode(text);
    const compressed = compressText(text, frameVersion === LEGACY_VERSION ? V1_DICTIONARY_LEN : DICTIONARY.length);
    useCompressed = compressed.length < rawUtf8.length;
    textBytes = useCompressed ? compressed : rawUtf8;
  }

  // Body: [1B senderLen][senderBytes][4B clientMsgId][textBytes]
  const payloadLen = 1 + senderBytes.length + 4 + textBytes.length;
  if (8 + payloadLen > MAX_FRAME_BYTES) {
    throw new Error(`Frame exceeds ${MAX_FRAME_BYTES} byte limit`);
  }
  const buf = new Uint8Array(8 + payloadLen);
  const view = new DataView(buf.buffer);

  const flags = (useCompressed ? FLAG_COMPRESSED : 0) | (encrypted ? FLAG_ENCRYPTED : 0);
  buf[0] = (frameVersion << 4) | flags;
  buf[1] = (roomHash >> 16) & 0xff;
  buf[2] = (roomHash >> 8) & 0xff;
  buf[3] = roomHash & 0xff;
  view.setUint16(4, seqId & 0xffff);
  view.setUint16(6, payloadLen & 0xffff);

  let offset = 8;
  buf[offset++] = senderBytes.length;
  buf.set(senderBytes, offset);
  offset += senderBytes.length;
  view.setUint32(offset, clientMsgId >>> 0);
  offset += 4;
  buf.set(textBytes, offset);

  return buf;
}

export function decodeFrame(buf) {
  const u8 = buf instanceof Uint8Array ? buf : new Uint8Array(buf);
  if (u8.length < 13) throw new Error("Frame too short");
  const view = new DataView(u8.buffer, u8.byteOffset, u8.byteLength);

  const version = u8[0] >> 4;
  if (version !== VERSION && version !== LEGACY_VERSION) {
    throw new Error(`Unsupported version: ${version}`);
  }
  const isCompressed = (u8[0] & FLAG_COMPRESSED) !== 0;
  const isEncrypted = (u8[0] & FLAG_ENCRYPTED) !== 0;
  const roomHash = (u8[1] << 16) | (u8[2] << 8) | u8[3];
  const seqId = view.getUint16(4);
  const payloadLen = view.getUint16(6);

  let offset = 8;
  const senderLen = u8[offset++];
  const sender = textDecoder.decode(u8.subarray(offset, offset + senderLen));
  offset += senderLen;
  const clientMsgId = view.getUint32(offset);
  offset += 4;
  const textSlice = u8.subarray(offset, 8 + payloadLen);

  if (isEncrypted) {
    return {
      roomHash,
      seqId,
      clientMsgId,
      sender,
      encrypted: true,
      isCompressed,
      ciphertext: textSlice,
      text: null,
      wireBytes: 8 + payloadLen,
      rawBytes: textSlice.length,
    };
  }

  const text = isCompressed ? decompressText(textSlice) : textDecoder.decode(textSlice);

  return {
    roomHash,
    seqId,
    clientMsgId,
    sender,
    encrypted: false,
    isCompressed,
    text,
    wireBytes: 8 + payloadLen,
    rawBytes: textEncoder.encode(text).length,
  };
}

// Pack [3B roomHash][2B lastSeenSeq][1B frameCount][2B frameLen + frameBytes]...
export function encodeSyncRequest({ roomId, lastSeenSeq = 0, frames = [] }) {
  const roomHash = typeof roomId === "number" ? roomId & 0xffffff : hashRoomId(String(roomId));
  let total = 6;
  for (const f of frames) total += 2 + f.length;

  const out = new Uint8Array(total);
  const view = new DataView(out.buffer);
  out[0] = (roomHash >> 16) & 0xff;
  out[1] = (roomHash >> 8) & 0xff;
  out[2] = roomHash & 0xff;
  view.setUint16(3, lastSeenSeq & 0xffff);
  out[5] = frames.length & 0xff;

  let offset = 6;
  for (const f of frames) {
    view.setUint16(offset, f.length);
    offset += 2;
    out.set(f, offset);
    offset += f.length;
  }
  return out;
}

export function decodeSyncRequest(buf) {
  const u8 = buf instanceof Uint8Array ? buf : new Uint8Array(buf);
  const view = new DataView(u8.buffer, u8.byteOffset, u8.byteLength);
  const roomHash = (u8[0] << 16) | (u8[1] << 8) | u8[2];
  const lastSeenSeq = view.getUint16(3);
  const count = u8[5];

  const frames = [];
  let offset = 6;
  for (let i = 0; i < count; i++) {
    const len = view.getUint16(offset);
    offset += 2;
    frames.push(decodeFrame(u8.subarray(offset, offset + len)));
    offset += len;
  }
  return { roomHash, lastSeenSeq, frames };
}

// Pack [2B latestSeq][1B frameCount][2B frameLen + frameBytes]...
export function encodeSyncResponse({ latestSeq = 0, frames = [] }) {
  let total = 3;
  for (const f of frames) total += 2 + f.length;

  const out = new Uint8Array(total);
  const view = new DataView(out.buffer);
  view.setUint16(0, latestSeq & 0xffff);
  out[2] = frames.length & 0xff;

  let offset = 3;
  for (const f of frames) {
    view.setUint16(offset, f.length);
    offset += 2;
    out.set(f, offset);
    offset += f.length;
  }
  return out;
}

export function decodeSyncResponse(buf) {
  const u8 = buf instanceof Uint8Array ? buf : new Uint8Array(buf);
  const view = new DataView(u8.buffer, u8.byteOffset, u8.byteLength);
  const latestSeq = view.getUint16(0);
  const count = u8[2];

  const frames = [];
  let offset = 3;
  for (let i = 0; i < count; i++) {
    const len = view.getUint16(offset);
    offset += 2;
    frames.push(decodeFrame(u8.subarray(offset, offset + len)));
    offset += len;
  }
  return { latestSeq, frames };
}
