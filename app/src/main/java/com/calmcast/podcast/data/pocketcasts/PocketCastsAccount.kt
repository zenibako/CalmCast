package com.calmcast.podcast.data.pocketcasts

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * Stores the Pocket Casts session and the ID mappings sync needs.
 * The password is never stored: only the access and refresh tokens.
 */
class PocketCastsAccount(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()
    private val mapType = object : TypeToken<Map<String, String>>() {}.type

    val isSignedIn: Boolean get() = !accessToken.isNullOrBlank()

    val email: String? get() = prefs.getString(KEY_EMAIL, null)
    val accessToken: String? get() = prefs.getString(KEY_ACCESS_TOKEN, null)
    val refreshToken: String? get() = prefs.getString(KEY_REFRESH_TOKEN, null)
    val accessTokenExpiresAt: Long get() = prefs.getLong(KEY_EXPIRES_AT, 0L)

    var lastSyncAt: Long
        get() = prefs.getLong(KEY_LAST_SYNC_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_SYNC_AT, value).apply()

    /** Random ID Pocket Casts uses to tell this phone's changes apart from other devices'. */
    val deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, null) ?: java.util.UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_DEVICE_ID, it).apply()
        }

    fun saveTokens(tokens: PocketCastsApi.Tokens) {
        prefs.edit()
            .apply { tokens.email?.let { putString(KEY_EMAIL, it) } }
            .putString(KEY_ACCESS_TOKEN, tokens.accessToken)
            .apply {
                if (tokens.refreshToken.isNotBlank()) putString(KEY_REFRESH_TOKEN, tokens.refreshToken)
            }
            // Refresh a minute early so a request never goes out with a token about to expire.
            .putLong(KEY_EXPIRES_AT, System.currentTimeMillis() + (tokens.expiresInSeconds - 60).coerceAtLeast(0) * 1000)
            .apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    /** CalmCast podcast ID -> Pocket Casts podcast UUID. */
    fun podcastMap(): Map<String, String> = readMap(KEY_PODCAST_MAP)

    fun savePodcastMap(map: Map<String, String>) = writeMap(KEY_PODCAST_MAP, map)

    /** CalmCast episode ID -> "episodeUuid|podcastUuid" in Pocket Casts. */
    fun episodeMap(): Map<String, String> = readMap(KEY_EPISODE_MAP)

    fun putEpisodeMappings(entries: Map<String, String>) {
        if (entries.isEmpty()) return
        writeMap(KEY_EPISODE_MAP, episodeMap() + entries)
    }

    /** CalmCast episode ID -> the local `lastPlayed` Pocket Casts last received or supplied. */
    fun episodeAcks(): Map<String, Long> =
        readMap(KEY_EPISODE_ACKS).mapNotNull { (k, v) -> v.toLongOrNull()?.let { k to it } }.toMap()

    fun putEpisodeAcks(entries: Map<String, Long>) {
        if (entries.isEmpty()) return
        synchronized(this) {
            writeMap(KEY_EPISODE_ACKS, readMap(KEY_EPISODE_ACKS) + entries.mapValues { it.value.toString() })
        }
    }

    /** When positions for a Pocket Casts podcast last synced without errors (0 = never). */
    fun podcastSyncedAt(podcastUuid: String): Long =
        readMap(KEY_PODCAST_SYNCED_AT)[podcastUuid]?.toLongOrNull() ?: 0L

    fun setPodcastSyncedAt(podcastUuid: String, time: Long) {
        synchronized(this) {
            writeMap(KEY_PODCAST_SYNCED_AT, readMap(KEY_PODCAST_SYNCED_AT) + (podcastUuid to time.toString()))
        }
    }

    private fun readMap(key: String): Map<String, String> = try {
        prefs.getString(key, null)?.let { gson.fromJson<Map<String, String>>(it, mapType) } ?: emptyMap()
    } catch (e: Exception) {
        emptyMap()
    }

    private fun writeMap(key: String, map: Map<String, String>) {
        prefs.edit().putString(key, gson.toJson(map)).apply()
    }

    companion object {
        private const val PREFS_NAME = "calmcast_pocketcasts"
        private const val KEY_EMAIL = "email"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_EXPIRES_AT = "access_token_expires_at"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_PODCAST_MAP = "podcast_map"
        private const val KEY_EPISODE_MAP = "episode_map"
        private const val KEY_EPISODE_ACKS = "episode_acks"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_PODCAST_SYNCED_AT = "podcast_synced_at"
    }
}
