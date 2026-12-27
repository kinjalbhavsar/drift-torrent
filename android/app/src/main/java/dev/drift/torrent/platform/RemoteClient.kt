package dev.drift.torrent.platform

import dev.drift.torrent.data.db.RemoteProfileEntity
import dev.drift.torrent.data.prefs.KeystoreCrypto
import dev.drift.torrent.engine.EngineClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

data class RemoteTorrentItem(
    val hash: String,
    val name: String,
    val state: String,
    val progress: Float,
    val dlSpeed: Long,
    val ulSpeed: Long
)

/**
 * Remote controller supporting both Drift native API and qBittorrent v2 API.
 * All requests run through the Rust engine (`remoteHttpRequest`) so VPN kill switch,
 * proxy settings, SSRF handling, and constant-time SHA-256 leaf TLS cert pinning
 * are enforced identically without weakening Android network security config.
 */
object RemoteClient {
    private const val MAX_REMOTE_BYTES = 4L * 1024L * 1024L

    private fun loginCookie(engine: EngineClient, profile: RemoteProfileEntity): String {
        val base = profile.baseUrl.trimEnd('/')
        val password = if (profile.passwordEnc.isNotBlank()) {
            KeystoreCrypto.decryptResult(profile.passwordEnc).getOrThrow()
        } else {
            ""
        }
        val isQbt = profile.apiFlavor.equals("QBT_V2", ignoreCase = true)
        val pin = profile.pinnedCertSha256.trim().takeIf { it.isNotBlank() }

        val loginUrl = if (isQbt) "$base/api/v2/auth/login" else "$base/api/login"
        val contentType = if (isQbt) "application/x-www-form-urlencoded" else "application/json"
        val body = if (isQbt) {
            "username=${URLEncoder.encode(profile.username, "UTF-8")}&password=${URLEncoder.encode(password, "UTF-8")}"
        } else {
            JSONObject().put("username", profile.username).put("password", password).toString()
        }
        val loginResp = engine.remoteHttpRequest(
            url = loginUrl,
            method = "POST",
            headers = listOf("Content-Type" to contentType),
            body = body.toByteArray(Charsets.UTF_8),
            pinnedCertSha256 = pin,
            maxBytes = 64L * 1024L
        )
        if (loginResp.status !in 200..299) {
            throw IllegalStateException("Login failed: HTTP ${loginResp.status}")
        }
        val respText = String(loginResp.body, Charsets.UTF_8).trim()
        if (isQbt && respText.equals("Fails.", ignoreCase = true)) {
            throw IllegalStateException("Login rejected by server")
        }
        return loginResp.setCookies
            .map { it.substringBefore(';').trim() }
            .filter { it.isNotEmpty() }
            .joinToString("; ")
    }

    fun listTorrents(engine: EngineClient, profile: RemoteProfileEntity): Result<List<RemoteTorrentItem>> = runCatching {
        val base = profile.baseUrl.trimEnd('/')
        val isQbt = profile.apiFlavor.equals("QBT_V2", ignoreCase = true)
        val pin = profile.pinnedCertSha256.trim().takeIf { it.isNotBlank() }
        val cookie = loginCookie(engine, profile)

        val listUrl = if (isQbt) "$base/api/v2/torrents/info" else "$base/api/status"
        val headers = if (cookie.isNotBlank()) listOf("Cookie" to cookie) else emptyList()
        val listResp = engine.remoteHttpRequest(
            url = listUrl,
            method = "GET",
            headers = headers,
            body = null,
            pinnedCertSha256 = pin,
            maxBytes = MAX_REMOTE_BYTES
        )
        if (listResp.status !in 200..299) {
            throw IllegalStateException("List failed: HTTP ${listResp.status}")
        }
        val text = String(listResp.body, Charsets.UTF_8)

        val out = mutableListOf<RemoteTorrentItem>()
        if (isQbt) {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    RemoteTorrentItem(
                        hash = o.optString("hash"),
                        name = o.optString("name"),
                        state = o.optString("state"),
                        progress = o.optDouble("progress", 0.0).toFloat(),
                        dlSpeed = o.optLong("dlspeed", 0L),
                        ulSpeed = o.optLong("upspeed", 0L)
                    )
                )
            }
        } else {
            val arr = JSONObject(text).optJSONArray("torrents") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    RemoteTorrentItem(
                        hash = o.optString("info_hash"),
                        name = o.optString("name"),
                        state = o.optString("state"),
                        progress = o.optDouble("progress", 0.0).toFloat(),
                        dlSpeed = o.optLong("download_speed_bps", 0L),
                        ulSpeed = o.optLong("upload_speed_bps", 0L)
                    )
                )
            }
        }
        out
    }

    /** Execute a remote torrent control action (`"pause"`, `"resume"`, or `"delete"`). */
    fun remoteAction(
        engine: EngineClient,
        profile: RemoteProfileEntity,
        hash: String,
        action: String
    ): Result<Unit> = runCatching {
        val base = profile.baseUrl.trimEnd('/')
        val isQbt = profile.apiFlavor.equals("QBT_V2", ignoreCase = true)
        val pin = profile.pinnedCertSha256.trim().takeIf { it.isNotBlank() }
        val cookie = loginCookie(engine, profile)
        val baseHeaders = if (cookie.isNotBlank()) listOf("Cookie" to cookie) else emptyList()

        val resp = if (isQbt) {
            val endpoint = when (action) {
                "pause" -> "$base/api/v2/torrents/pause"
                "resume" -> "$base/api/v2/torrents/resume"
                "delete" -> "$base/api/v2/torrents/delete"
                else -> error("Unsupported action: $action")
            }
            val form = if (action == "delete") {
                "hashes=${URLEncoder.encode(hash, "UTF-8")}&deleteFiles=false"
            } else {
                "hashes=${URLEncoder.encode(hash, "UTF-8")}"
            }
            engine.remoteHttpRequest(
                url = endpoint,
                method = "POST",
                headers = baseHeaders + ("Content-Type" to "application/x-www-form-urlencoded"),
                body = form.toByteArray(Charsets.UTF_8),
                pinnedCertSha256 = pin,
                maxBytes = 64L * 1024L
            )
        } else {
            val method: String
            val endpoint: String
            var reqHeaders = baseHeaders
            var reqBody: ByteArray? = null
            when (action) {
                "pause" -> {
                    method = "POST"
                    endpoint = "$base/api/torrents/$hash/pause"
                }
                "resume" -> {
                    method = "POST"
                    endpoint = "$base/api/torrents/$hash/resume"
                }
                "delete" -> {
                    method = "POST"
                    endpoint = "$base/api/torrents/$hash/delete"
                    reqHeaders = baseHeaders + ("Content-Type" to "application/json")
                    reqBody = """{"delete_files":false}""".toByteArray(Charsets.UTF_8)
                }
                else -> error("Unsupported action: $action")
            }
            engine.remoteHttpRequest(
                url = endpoint,
                method = method,
                headers = reqHeaders,
                body = reqBody,
                pinnedCertSha256 = pin,
                maxBytes = 64L * 1024L
            )
        }
        if (resp.status !in 200..299) {
            throw IllegalStateException("Action '$action' failed: HTTP ${resp.status}")
        }
    }
}
