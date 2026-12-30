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
    private val HEX_HASH_REGEX = Regex("^[0-9a-fA-F]{40}$|^[0-9a-fA-F]{64}$")

    fun validateBaseUrlSecurity(baseUrl: String, pinnedCertSha256: String): String? {
        val base = baseUrl.trim()
        val pin = pinnedCertSha256.trim()
        if (!base.startsWith("https://", ignoreCase = true) && !base.startsWith("http://", ignoreCase = true)) {
            return "Remote URL must use https:// or http://"
        }
        if (base.startsWith("http://", ignoreCase = true) && pin.isNotEmpty()) {
            return "TLS certificate pinning requires https://"
        }
        return null
    }

    private fun requireValidEndpoint(profile: RemoteProfileEntity): Pair<String, String?> {
        val base = profile.baseUrl.trim().trimEnd('/')
        val pin = profile.pinnedCertSha256.trim().takeIf { it.isNotBlank() }
        validateBaseUrlSecurity(base, pin.orEmpty())?.let { throw IllegalArgumentException(it) }
        return base to pin
    }

    private fun loginCookie(
        engine: EngineClient,
        profile: RemoteProfileEntity,
        onReencrypted: ((oldEnc: String, newEnc: String) -> Unit)? = null
    ): String {
        val (base, pin) = requireValidEndpoint(profile)
        val password = if (profile.passwordEnc.isNotBlank()) {
            val outcome = KeystoreCrypto.decryptWithLegacyFlag(profile.passwordEnc, aad = "remote_profile_password").getOrThrow()
            if (outcome.usedLegacyFallback && outcome.plaintext.isNotEmpty() && onReencrypted != null) {
                runCatching {
                    val upgraded = KeystoreCrypto.encryptResult(outcome.plaintext, aad = "remote_profile_password").getOrThrow()
                    onReencrypted(profile.passwordEnc, upgraded)
                }
            }
            outcome.plaintext
        } else {
            ""
        }
        val isQbt = profile.apiFlavor.equals("QBT_V2", ignoreCase = true)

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

    fun listTorrents(
        engine: EngineClient,
        profile: RemoteProfileEntity,
        onReencrypted: ((oldEnc: String, newEnc: String) -> Unit)? = null
    ): Result<List<RemoteTorrentItem>> = runCatching {
        val (base, pin) = requireValidEndpoint(profile)
        val isQbt = profile.apiFlavor.equals("QBT_V2", ignoreCase = true)
        val cookie = loginCookie(engine, profile, onReencrypted = onReencrypted)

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
        action: String,
        onReencrypted: ((oldEnc: String, newEnc: String) -> Unit)? = null
    ): Result<Unit> = runCatching {
        val cleanHash = hash.trim()
        if (!HEX_HASH_REGEX.matches(cleanHash)) {
            throw IllegalArgumentException("Invalid torrent info hash")
        }
        val (base, pin) = requireValidEndpoint(profile)
        val isQbt = profile.apiFlavor.equals("QBT_V2", ignoreCase = true)
        val cookie = loginCookie(engine, profile, onReencrypted = onReencrypted)
        val baseHeaders = if (cookie.isNotBlank()) listOf("Cookie" to cookie) else emptyList()

        val resp = if (isQbt) {
            val form = if (action == "delete") {
                "hashes=${URLEncoder.encode(cleanHash, "UTF-8")}&deleteFiles=false"
            } else {
                "hashes=${URLEncoder.encode(cleanHash, "UTF-8")}"
            }
            val (primary, fallback) = when (action) {
                "pause" -> "$base/api/v2/torrents/stop" to "$base/api/v2/torrents/pause"
                "resume" -> "$base/api/v2/torrents/start" to "$base/api/v2/torrents/resume"
                "delete" -> "$base/api/v2/torrents/delete" to null
                else -> error("Unsupported action: $action")
            }
            var r = engine.remoteHttpRequest(
                url = primary,
                method = "POST",
                headers = baseHeaders + ("Content-Type" to "application/x-www-form-urlencoded"),
                body = form.toByteArray(Charsets.UTF_8),
                pinnedCertSha256 = pin,
                maxBytes = 64L * 1024L
            )
            if (r.status == 404 && fallback != null) {
                r = engine.remoteHttpRequest(
                    url = fallback,
                    method = "POST",
                    headers = baseHeaders + ("Content-Type" to "application/x-www-form-urlencoded"),
                    body = form.toByteArray(Charsets.UTF_8),
                    pinnedCertSha256 = pin,
                    maxBytes = 64L * 1024L
                )
            }
            r
        } else {
            val endpoint: String
            var reqHeaders = baseHeaders
            var reqBody: ByteArray? = null
            when (action) {
                "pause" -> endpoint = "$base/api/torrents/$cleanHash/pause"
                "resume" -> endpoint = "$base/api/torrents/$cleanHash/resume"
                "delete" -> {
                    endpoint = "$base/api/torrents/$cleanHash/delete"
                    reqHeaders = baseHeaders + ("Content-Type" to "application/json")
                    reqBody = """{"delete_files":false}""".toByteArray(Charsets.UTF_8)
                }
                else -> error("Unsupported action: $action")
            }
            engine.remoteHttpRequest(
                url = endpoint,
                method = "POST",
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
