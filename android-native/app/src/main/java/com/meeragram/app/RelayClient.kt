package com.meeragram.app

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object RelayClient {
    fun postSync(baseUrl: String, reqBytes: ByteArray, wakeupTo: String = ""): ByteArray {
        val url = URL("${baseUrl.trimEnd('/')}/sync")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8000
            readTimeout = 10000
            doOutput = true
            setRequestProperty("Content-Type", "application/octet-stream")
            setRequestProperty("X-Meeragram-Proto", "2")
            if (wakeupTo.isNotEmpty()) setRequestProperty("X-Meeragram-Wakeup", wakeupTo)
        }
        try {
            conn.outputStream.use { it.write(reqBytes) }
            if (conn.responseCode !in 200..299) throw RuntimeException("HTTP ${conn.responseCode}")
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    fun registerUser(baseUrl: String, handle: String, pubKeyB64: String) {
        val url = URL("${baseUrl.trimEnd('/')}/register")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 6000
            readTimeout = 6000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            val body = JSONObject().put("handle", handle).put("pubKey", pubKeyB64).toString()
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    fun fetchUsers(baseUrl: String): List<String> {
        val url = URL("${baseUrl.trimEnd('/')}/users")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = 6000
        }
        try {
            if (conn.responseCode !in 200..299) return emptyList()
            val json = JSONObject(conn.inputStream.bufferedReader().readText())
            val arr = json.optJSONArray("users") ?: return emptyList()
            return (0 until arr.length()).map { arr.getString(it) }
        } finally {
            conn.disconnect()
        }
    }

    fun fetchPubKey(baseUrl: String, handle: String): String {
        val q = URLEncoder.encode(handle, "UTF-8")
        val url = URL("${baseUrl.trimEnd('/')}/pubkey?handle=$q")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = 6000
        }
        try {
            if (conn.responseCode !in 200..299) return ""
            val json = JSONObject(conn.inputStream.bufferedReader().readText())
            return json.optString("pubKey", "")
        } finally {
            conn.disconnect()
        }
    }

    fun streamSse(
        fullUrl: String,
        isStopped: () -> Boolean,
        onEvent: (event: String, data: String) -> Unit,
        onError: () -> Unit
    ) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 40000
                setRequestProperty("Accept", "text/event-stream")
            }
            if (conn.responseCode !in 200..299) {
                onError()
                return
            }
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                var eventName = ""
                while (!isStopped()) {
                    val line = reader.readLine() ?: break
                    when {
                        line.startsWith("event:") -> eventName = line.substring(6).trim()
                        line.startsWith("data:") -> onEvent(eventName, line.substring(5).trim())
                        line.isEmpty() -> eventName = ""
                    }
                }
            }
            if (!isStopped()) onError()
        } catch (_: Exception) {
            if (!isStopped()) onError()
        } finally {
            conn?.disconnect()
        }
    }
}
