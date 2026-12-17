package com.calmcast.podcast.data.pocketcasts

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Minimal client for the (unofficial) Pocket Casts sync API.
 *
 * Endpoints and payloads mirror the open-source Pocket Casts Android app
 * (Automattic/pocket-casts-android, modules/services/servers):
 *  - api.pocketcasts.com      account, subscriptions and episode progress (JSON, bearer token)
 *  - refresh.pocketcasts.com  feed URL export (form encoded, wrapped in {status, result})
 *  - cache.pocketcasts.com    podcast episode metadata (public JSON)
 */
class PocketCastsApi(
    private val client: OkHttpClient = defaultClient()
) {

    class AuthException(message: String) : IOException(message)

    data class Tokens(
        val email: String?,
        val accessToken: String,
        val refreshToken: String,
        val expiresInSeconds: Long
    )

    data class RemotePodcast(val uuid: String, val title: String, val author: String)

    /** Per-episode progress from the user's account. Positions are in seconds. */
    data class RemoteProgress(
        val uuid: String,
        val playedUpToSeconds: Long,
        val durationSeconds: Long,
        val playingStatus: Int,
        val isArchived: Boolean
    )

    /** Episode metadata from the podcast cache server, used to match against the RSS feed. */
    data class RemoteEpisode(val uuid: String, val url: String, val title: String)

    suspend fun login(email: String, password: String): Tokens = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("email", email)
            .put("password", password)
            .put("scope", SCOPE)
        parseTokens(postJson("$API_URL/user/login_pocket_casts", body, token = null), email)
    }

    suspend fun refresh(refreshToken: String): Tokens = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("grant_type", "refresh_token")
            .put("refresh_token", refreshToken)
        parseTokens(postJson("$API_URL/user/token", body, token = null), null)
    }

    suspend fun subscribedPodcasts(token: String): List<RemotePodcast> = withContext(Dispatchers.IO) {
        val body = JSONObject().put("v", "1").put("m", MODEL)
        val json = postJson("$API_URL/user/podcast/list", body, token)
        val podcasts = json.optJSONArray("podcasts") ?: JSONArray()
        (0 until podcasts.length()).mapNotNull { i ->
            val p = podcasts.optJSONObject(i) ?: return@mapNotNull null
            val uuid = p.optString("uuid").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            RemotePodcast(uuid, p.optString("title"), p.optString("author"))
        }
    }

    /** Maps Pocket Casts podcast UUIDs to their RSS feed URLs. */
    suspend fun exportFeedUrls(uuids: List<String>): Map<String, String> = withContext(Dispatchers.IO) {
        if (uuids.isEmpty()) return@withContext emptyMap()
        val result = mutableMapOf<String, String>()
        uuids.chunked(100).forEach { chunk ->
            val form = FormBody.Builder()
                .add("uuids", chunk.joinToString(","))
                .add("v", "1.7")
                .add("dt", "2")
                .add("scope", SCOPE)
                .build()
            val request = Request.Builder()
                .url("$MAIN_URL/import/export_feed_urls")
                .header("User-Agent", USER_AGENT)
                .post(form)
                .build()
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw IOException("Feed export failed (${response.code})")
                val json = JSONObject(text)
                if (json.optString("status") != "ok") {
                    throw IOException(json.optString("message").ifBlank { "Feed export failed" })
                }
                // "result" is usually an object, but the Android client also accepts it as a JSON string.
                val data = json.optJSONObject("result")
                    ?: json.optString("result").takeIf { it.startsWith("{") }?.let { JSONObject(it) }
                    ?: JSONObject()
                data.keys().forEach { key ->
                    val url = data.optString(key)
                    if (url.isNotBlank() && url != "null") result[key] = url
                }
            }
        }
        result
    }

    suspend fun episodeProgress(token: String, podcastUuid: String): List<RemoteProgress> =
        withContext(Dispatchers.IO) {
            val json = postJson("$API_URL/user/podcast/episodes", JSONObject().put("uuid", podcastUuid), token)
            val episodes = json.optJSONArray("episodes") ?: JSONArray()
            (0 until episodes.length()).mapNotNull { i ->
                val e = episodes.optJSONObject(i) ?: return@mapNotNull null
                val uuid = e.optString("uuid").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                RemoteProgress(
                    uuid = uuid,
                    playedUpToSeconds = e.optLong("playedUpTo", 0L),
                    durationSeconds = e.optLong("duration", 0L),
                    playingStatus = e.optInt("playingStatus", STATUS_UNPLAYED),
                    // The API calls archived episodes "deleted".
                    isArchived = e.optBoolean("isDeleted", false)
                )
            }
        }

    suspend fun podcastEpisodes(podcastUuid: String): List<RemoteEpisode> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$CACHE_URL/mobile/podcast/full/$podcastUuid")
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Episode list failed (${response.code})")
            val json = JSONObject(response.body?.string().orEmpty())
            val episodes = json.optJSONObject("podcast")?.optJSONArray("episodes") ?: JSONArray()
            (0 until episodes.length()).mapNotNull { i ->
                val e = episodes.optJSONObject(i) ?: return@mapNotNull null
                val uuid = e.optString("uuid").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                RemoteEpisode(uuid, e.optString("url"), e.optString("title"))
            }
        }
    }

    /** Positions and duration in seconds, as the Pocket Casts apps send them. */
    suspend fun updateEpisode(
        token: String,
        episodeUuid: String,
        podcastUuid: String,
        positionSeconds: Long,
        durationSeconds: Long,
        status: Int
    ) = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("uuid", episodeUuid)
            .put("podcast", podcastUuid)
            .put("position", positionSeconds)
            .put("duration", durationSeconds)
            .put("status", status)
        postJson("$API_URL/sync/update_episode", body, token)
        Unit
    }

    /** One archive change to send: [modifiedAt] is when it was made in CalmCast (epoch ms). */
    data class ArchiveChange(
        val episodeUuid: String,
        val podcastUuid: String,
        val archived: Boolean,
        val modifiedAt: Long
    )

    /**
     * Sends archive changes. Pocket Casts only accepts these through its protobuf sync
     * endpoint (`/user/sync/update`, `SyncUpdateRequest` in the Pocket Casts apps'
     * sync_api.proto), so the request is encoded by hand here. The response, which lists
     * other changes on the account, is not needed and is ignored.
     */
    suspend fun updateArchived(token: String, deviceId: String, changes: List<ArchiveChange>) =
        withContext(Dispatchers.IO) {
            if (changes.isEmpty()) return@withContext
            val body = encodeArchiveRequest(deviceId, changes, System.currentTimeMillis())
            val httpRequest = Request.Builder()
                .url("$API_URL/user/sync/update")
                .header("User-Agent", USER_AGENT)
                .header("Authorization", "Bearer $token")
                .header("Accept", PROTOBUF_TYPE)
                .post(body.toRequestBody(PROTOBUF_TYPE.toMediaType()))
                .build()
            client.newCall(httpRequest).execute().use { response ->
                if (response.code == 401) throw AuthException("Pocket Casts sign-in expired")
                if (!response.isSuccessful) throw IOException("Archive sync failed (${response.code})")
            }
            Unit
        }

    private fun postJson(url: String, body: JSONObject, token: String?): JSONObject {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .post(body.toString().toRequestBody(JSON))
        if (token != null) builder.header("Authorization", "Bearer $token")
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val message = runCatching { JSONObject(text).optString("errorMessage") }.getOrNull()
                val isAuthCall = url.endsWith("/user/login_pocket_casts") || url.endsWith("/user/token")
                if (isAuthCall && response.code in 400..403) {
                    // e.g. 401 {"errorMessage":"Email not found"} for a wrong email.
                    throw AuthException(message?.ifBlank { null } ?: "Pocket Casts rejected the sign-in")
                }
                if (response.code == 401) throw AuthException("Pocket Casts sign-in expired")
                throw IOException(message?.ifBlank { null } ?: "Pocket Casts request failed (${response.code})")
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        }
    }

    private fun parseTokens(json: JSONObject, fallbackEmail: String?): Tokens {
        val access = json.optString("accessToken").ifBlank { json.optString("token") }
        if (access.isBlank()) throw AuthException("Pocket Casts did not return a sign-in token")
        return Tokens(
            email = json.optString("email").ifBlank { fallbackEmail },
            accessToken = access,
            refreshToken = json.optString("refreshToken"),
            expiresInSeconds = json.optLong("expiresIn", 3600L)
        )
    }

    companion object {
        /** Encodes a `SyncUpdateRequest` carrying one episode record per archive change. */
        internal fun encodeArchiveRequest(deviceId: String, changes: List<ArchiveChange>, now: Long): ByteArray {
            val request = ProtoWriter()
                .int64(1, now) // device_utc_time_ms
                .int64(2, now) // last_modified: only ask for changes from now on
                .string(4, deviceId)
            for (change in changes) {
                val episode = ProtoWriter()
                    .string(1, change.episodeUuid)
                    .string(2, change.podcastUuid)
                    .message(3, ProtoWriter().bool(1, change.archived)) // is_deleted (BoolValue)
                    .message(4, ProtoWriter().int64(1, change.modifiedAt)) // is_deleted_modified (Int64Value)
                request.message(5, ProtoWriter().message(2, episode)) // records: Record { episode }
            }
            return request.toByteArray()
        }

        const val STATUS_UNPLAYED = 1
        const val STATUS_IN_PROGRESS = 2
        const val STATUS_COMPLETE = 3

        private const val API_URL = "https://api.pocketcasts.com"
        private const val MAIN_URL = "https://refresh.pocketcasts.com"
        private const val CACHE_URL = "https://cache.pocketcasts.com"
        private const val SCOPE = "mobile"
        private const val MODEL = "mobile"
        private const val USER_AGENT = "CalmCast/1.0 (Android; Podcast Player)"
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private const val PROTOBUF_TYPE = "application/x-protobuf"

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
