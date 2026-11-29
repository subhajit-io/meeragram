package com.meeragram.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class ChatDb(context: Context) : SQLiteOpenHelper(context, "meeragram.db", null, 6) {

    data class Contact(
        val roomId: String,
        val name: String,
        val peerHandle: String,
        val peerPubKey: String,
        val unreadCount: Int = 0,
        val muted: Boolean = false,
        val blocked: Boolean = false,
        val ttlSeconds: Long = 0L
    )

    data class ChatMessage(
        val localKey: String,
        val roomId: String,
        val clientMsgId: Long,
        val seqId: Int,
        val sender: String,
        val text: String,
        val ts: Long,
        val starred: Boolean = false
    )

    data class OutboxItem(val clientMsgId: Long, val roomId: String, val frame: ByteArray)

    data class AuthRecord(
        val userId: String,
        val pubKeyB64: String,
        val salt: ByteArray,
        val iv: ByteArray,
        val cipher: ByteArray
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE contacts (
                room_id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                peer_handle TEXT NOT NULL DEFAULT '',
                peer_pub_key TEXT NOT NULL DEFAULT '',
                unread_count INTEGER NOT NULL DEFAULT 0,
                muted INTEGER NOT NULL DEFAULT 0,
                blocked INTEGER NOT NULL DEFAULT 0,
                ttl_seconds INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE messages (
                local_key TEXT PRIMARY KEY,
                room_id TEXT NOT NULL,
                client_msg_id INTEGER NOT NULL,
                seq_id INTEGER NOT NULL,
                sender TEXT NOT NULL,
                text TEXT NOT NULL,
                ts INTEGER NOT NULL,
                starred INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE outbox (
                client_msg_id INTEGER PRIMARY KEY,
                room_id TEXT NOT NULL,
                frame BLOB NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE auth (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL,
                pub_key TEXT NOT NULL,
                salt BLOB NOT NULL,
                iv BLOB NOT NULL,
                cipher BLOB NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE drafts (
                room_id TEXT PRIMARY KEY,
                text TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion in 3..5 && newVersion == 6) {
            if (oldVersion == 3) {
                db.execSQL("CREATE TABLE IF NOT EXISTS drafts (room_id TEXT PRIMARY KEY, text TEXT NOT NULL DEFAULT '')")
            }
            if (oldVersion <= 4) {
                db.execSQL("ALTER TABLE contacts ADD COLUMN muted INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE contacts ADD COLUMN blocked INTEGER NOT NULL DEFAULT 0")
            }
            db.execSQL("ALTER TABLE contacts ADD COLUMN ttl_seconds INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE messages ADD COLUMN starred INTEGER NOT NULL DEFAULT 0")
            return
        }
        db.execSQL("DROP TABLE IF EXISTS contacts")
        db.execSQL("DROP TABLE IF EXISTS messages")
        db.execSQL("DROP TABLE IF EXISTS outbox")
        db.execSQL("DROP TABLE IF EXISTS auth")
        db.execSQL("DROP TABLE IF EXISTS drafts")
        onCreate(db)
    }

    fun saveAuth(rec: AuthRecord) {
        val cv = ContentValues().apply {
            put("id", "primary")
            put("user_id", rec.userId)
            put("pub_key", rec.pubKeyB64)
            put("salt", rec.salt)
            put("iv", rec.iv)
            put("cipher", rec.cipher)
        }
        writableDatabase.insertWithOnConflict("auth", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getAuth(): AuthRecord? {
        readableDatabase.rawQuery(
            "SELECT user_id, pub_key, salt, iv, cipher FROM auth WHERE id = 'primary'",
            null
        ).use { c ->
            if (c.moveToFirst()) {
                return AuthRecord(c.getString(0), c.getString(1), c.getBlob(2), c.getBlob(3), c.getBlob(4))
            }
        }
        return null
    }

    fun saveContact(contact: Contact) {
        val cv = ContentValues().apply {
            put("room_id", contact.roomId)
            put("name", contact.name)
            put("peer_handle", contact.peerHandle)
            put("peer_pub_key", contact.peerPubKey)
            put("unread_count", contact.unreadCount)
            put("muted", if (contact.muted) 1 else 0)
            put("blocked", if (contact.blocked) 1 else 0)
            put("ttl_seconds", contact.ttlSeconds)
        }
        writableDatabase.insertWithOnConflict("contacts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun setContactTtl(roomId: String, ttlSeconds: Long) {
        val cv = ContentValues().apply { put("ttl_seconds", ttlSeconds) }
        writableDatabase.update("contacts", cv, "room_id = ?", arrayOf(roomId))
    }

    fun renameContact(roomId: String, newName: String) {
        val cv = ContentValues().apply { put("name", newName) }
        writableDatabase.update("contacts", cv, "room_id = ?", arrayOf(roomId))
    }

    fun setContactMuted(roomId: String, muted: Boolean) {
        val cv = ContentValues().apply { put("muted", if (muted) 1 else 0) }
        writableDatabase.update("contacts", cv, "room_id = ?", arrayOf(roomId))
    }

    fun setContactBlocked(roomId: String, blocked: Boolean) {
        val cv = ContentValues().apply { put("blocked", if (blocked) 1 else 0) }
        writableDatabase.update("contacts", cv, "room_id = ?", arrayOf(roomId))
    }

    fun deleteContact(roomId: String) {
        writableDatabase.delete("contacts", "room_id = ?", arrayOf(roomId))
    }

    fun incrementUnread(roomId: String, delta: Int) {
        if (delta <= 0) return
        writableDatabase.execSQL(
            "UPDATE contacts SET unread_count = unread_count + ? WHERE room_id = ?",
            arrayOf(delta, roomId)
        )
    }

    fun clearUnread(roomId: String) {
        writableDatabase.execSQL("UPDATE contacts SET unread_count = 0 WHERE room_id = ?", arrayOf(roomId))
    }

    fun getContacts(includeBlocked: Boolean = false): List<Contact> {
        val list = ArrayList<Contact>()
        val where = if (includeBlocked) "" else "WHERE blocked = 0 "
        readableDatabase.rawQuery(
            "SELECT room_id, name, peer_handle, peer_pub_key, unread_count, muted, blocked, ttl_seconds FROM contacts ${where}ORDER BY unread_count DESC, name ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    Contact(
                        c.getString(0), c.getString(1), c.getString(2),
                        c.getString(3), c.getInt(4), c.getInt(5) == 1, c.getInt(6) == 1, c.getLong(7)
                    )
                )
            }
        }
        return list
    }

    fun saveMessage(msg: ChatMessage): Boolean {
        val canonicalKey = "${msg.roomId}-${msg.sender}-${msg.clientMsgId}"
        var keepStarred = msg.starred
        var keepTs = msg.ts
        var keepSeq = msg.seqId
        var existed = false
        readableDatabase.rawQuery(
            "SELECT local_key, starred, ts, seq_id FROM messages WHERE local_key = ? OR (room_id = ? AND sender = ? AND client_msg_id = ?)",
            arrayOf(canonicalKey, msg.roomId, msg.sender, msg.clientMsgId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                existed = true
                if (c.getInt(1) == 1) keepStarred = true
                keepTs = minOf(keepTs, c.getLong(2))
                keepSeq = maxOf(keepSeq, c.getInt(3))
            }
        }
        if (existed) {
            writableDatabase.delete(
                "messages",
                "room_id = ? AND sender = ? AND client_msg_id = ? AND local_key != ?",
                arrayOf(msg.roomId, msg.sender, msg.clientMsgId.toString(), canonicalKey)
            )
        }
        val cv = ContentValues().apply {
            put("local_key", canonicalKey)
            put("room_id", msg.roomId)
            put("client_msg_id", msg.clientMsgId)
            put("seq_id", keepSeq)
            put("sender", msg.sender)
            put("text", msg.text)
            put("ts", keepTs)
            put("starred", if (keepStarred) 1 else 0)
        }
        writableDatabase.insertWithOnConflict("messages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        writableDatabase.execSQL(
            "DELETE FROM messages WHERE local_key NOT IN (SELECT local_key FROM messages ORDER BY ts DESC LIMIT 500)"
        )
        return !existed
    }

    fun deduplicateMessages() {
        writableDatabase.execSQL(
            """
            DELETE FROM messages WHERE rowid NOT IN (
                SELECT MAX(rowid) FROM messages GROUP BY room_id, sender, client_msg_id
            )
            """.trimIndent()
        )
    }

    fun getMessages(roomId: String): List<ChatMessage> {
        val list = ArrayList<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT local_key, room_id, client_msg_id, seq_id, sender, text, ts, starred FROM messages WHERE room_id = ? ORDER BY ts ASC",
            arrayOf(roomId)
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ChatMessage(
                        c.getString(0), c.getString(1), c.getLong(2), c.getInt(3),
                        c.getString(4), c.getString(5), c.getLong(6), c.getInt(7) == 1
                    )
                )
            }
        }
        return list
    }

    fun setMessageStarred(localKey: String, starred: Boolean) {
        val cv = ContentValues().apply { put("starred", if (starred) 1 else 0) }
        writableDatabase.update("messages", cv, "local_key = ?", arrayOf(localKey))
    }

    fun getStarredMessages(roomId: String): List<ChatMessage> {
        val list = ArrayList<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT local_key, room_id, client_msg_id, seq_id, sender, text, ts, starred FROM messages WHERE room_id = ? AND starred = 1 ORDER BY ts DESC",
            arrayOf(roomId)
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ChatMessage(
                        c.getString(0), c.getString(1), c.getLong(2), c.getInt(3),
                        c.getString(4), c.getString(5), c.getLong(6), true
                    )
                )
            }
        }
        return list
    }

    fun purgeExpiredMessages() {
        val now = System.currentTimeMillis()
        readableDatabase.rawQuery(
            "SELECT room_id, ttl_seconds FROM contacts WHERE ttl_seconds > 0",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val roomId = c.getString(0)
                val cutoff = now - c.getLong(1) * 1000L
                writableDatabase.delete(
                    "messages",
                    "room_id = ? AND ts < ?",
                    arrayOf(roomId, cutoff.toString())
                )
            }
        }
    }

    fun getMaxSeq(roomId: String): Int {
        readableDatabase.rawQuery("SELECT COALESCE(MAX(seq_id), 0) FROM messages WHERE room_id = ?", arrayOf(roomId)).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun getLastMessage(roomId: String): ChatMessage? {
        readableDatabase.rawQuery(
            "SELECT local_key, room_id, client_msg_id, seq_id, sender, text, ts FROM messages WHERE room_id = ? ORDER BY ts DESC LIMIT 1",
            arrayOf(roomId)
        ).use { c ->
            if (c.moveToFirst()) {
                return ChatMessage(
                    c.getString(0), c.getString(1), c.getLong(2), c.getInt(3),
                    c.getString(4), c.getString(5), c.getLong(6)
                )
            }
        }
        return null
    }

    fun enqueueOutbox(clientMsgId: Long, roomId: String, frame: ByteArray) {
        val cv = ContentValues().apply {
            put("client_msg_id", clientMsgId)
            put("room_id", roomId)
            put("frame", frame)
        }
        writableDatabase.insertWithOnConflict("outbox", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getOutbox(roomId: String): List<OutboxItem> {
        val list = ArrayList<OutboxItem>()
        readableDatabase.rawQuery("SELECT client_msg_id, room_id, frame FROM outbox WHERE room_id = ?", arrayOf(roomId)).use { c ->
            while (c.moveToNext()) {
                list.add(OutboxItem(c.getLong(0), c.getString(1), c.getBlob(2)))
            }
        }
        return list
    }

    fun getAllOutboxRoomIds(): List<String> {
        val list = ArrayList<String>()
        readableDatabase.rawQuery("SELECT DISTINCT room_id FROM outbox", null).use { c ->
            while (c.moveToNext()) list.add(c.getString(0))
        }
        return list
    }

    fun getOutboxIds(): Set<Long> {
        val set = HashSet<Long>()
        readableDatabase.rawQuery("SELECT client_msg_id FROM outbox", null).use { c ->
            while (c.moveToNext()) set.add(c.getLong(0))
        }
        return set
    }

    fun deleteOutbox(clientMsgId: Long) {
        writableDatabase.delete("outbox", "client_msg_id = ?", arrayOf(clientMsgId.toString()))
    }

    fun deleteMessage(localKey: String) {
        writableDatabase.delete("messages", "local_key = ?", arrayOf(localKey))
    }

    fun clearRoomMessages(roomId: String) {
        writableDatabase.delete("messages", "room_id = ?", arrayOf(roomId))
    }

    fun searchMessages(query: String): List<ChatMessage> {
        val list = ArrayList<ChatMessage>()
        val like = "%${query.trim()}%"
        readableDatabase.rawQuery(
            "SELECT local_key, room_id, client_msg_id, seq_id, sender, text, ts FROM messages WHERE text LIKE ? OR sender LIKE ? ORDER BY ts DESC LIMIT 50",
            arrayOf(like, like)
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ChatMessage(
                        c.getString(0), c.getString(1), c.getLong(2), c.getInt(3),
                        c.getString(4), c.getString(5), c.getLong(6)
                    )
                )
            }
        }
        return list
    }

    fun saveDraft(roomId: String, text: String) {
        if (text.isEmpty()) {
            writableDatabase.delete("drafts", "room_id = ?", arrayOf(roomId))
            return
        }
        val cv = ContentValues().apply {
            put("room_id", roomId)
            put("text", text)
        }
        writableDatabase.insertWithOnConflict("drafts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getDraft(roomId: String): String {
        readableDatabase.rawQuery("SELECT text FROM drafts WHERE room_id = ?", arrayOf(roomId)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else ""
        }
    }
}
