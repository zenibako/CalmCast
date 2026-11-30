package com.calmcast.podcast.data.pocketcasts

import android.util.Log
import com.calmcast.podcast.data.PlaybackPosition
import com.calmcast.podcast.data.PlaybackPositionDao
import com.calmcast.podcast.data.PodcastRepository
import com.calmcast.podcast.data.SubscriptionManager
import com.calmcast.podcast.utils.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Syncs CalmCast with a Pocket Casts account:
 *  - Subscriptions: podcasts followed in Pocket Casts are added to CalmCast (by RSS feed URL).
 *    Nothing is removed on either side, and CalmCast-only podcasts stay local.
 *  - Playback position: two-way. A position changed in CalmCast since the last sync is sent
 *    to Pocket Casts; otherwise the Pocket Casts position (or played state) is applied locally.
 *    Pauses and finished episodes are also sent right away once an episode is matched.
 */
class PocketCastsSyncManager(
    private val account: PocketCastsAccount,
    private val repository: PodcastRepository,
    private val subscriptionManager: SubscriptionManager,
    private val playbackPositionDao: PlaybackPositionDao,
    private val api: PocketCastsApi = PocketCastsApi()
) {

    data class SyncSummary(
        val podcastsImported: Int,
        val podcastsMatched: Int,
        val positionsPulled: Int,
        val positionsPushed: Int,
        val failures: Int
    ) {
        fun describe(): String {
            val parts = mutableListOf<String>()
            if (podcastsImported > 0) parts += "$podcastsImported new ${plural(podcastsImported, "podcast")}"
            if (positionsPulled > 0) parts += "$positionsPulled ${plural(positionsPulled, "position")} updated"
            if (positionsPushed > 0) parts += "$positionsPushed sent to Pocket Casts"
            val main = if (parts.isEmpty()) "Everything is up to date" else parts.joinToString(", ")
            return if (failures > 0) "$main ($failures could not sync)" else main
        }

        private fun plural(n: Int, word: String) = if (n == 1) word else "${word}s"
    }

    private val syncMutex = Mutex()

    val isSignedIn: Boolean get() = account.isSignedIn
    val email: String? get() = account.email
    val lastSyncAt: Long get() = account.lastSyncAt

    suspend fun signIn(email: String, password: String): Result<Unit> = runCatching {
        val tokens = api.login(email.trim(), password)
        account.clear()
        account.saveTokens(tokens.copy(email = tokens.email ?: email.trim()))
    }

    fun signOut() {
        account.clear()
    }

    /** [onProgress] gets short status lines such as "Adding podcasts (3 of 12)". */
    suspend fun sync(onProgress: (String) -> Unit = {}): Result<SyncSummary> = withContext(Dispatchers.IO) {
        if (!account.isSignedIn) return@withContext Result.failure(IllegalStateException("Not signed in to Pocket Casts"))
        syncMutex.withLock { runCatching { withAuth { token -> doSync(token, onProgress) } } }
    }

    /**
     * Sends one position to Pocket Casts right away, if the episode is already matched.
     * Unmatched episodes are picked up by the next full sync.
     */
    suspend fun pushPosition(episodeId: String, positionMs: Long, durationMs: Long, completed: Boolean) {
        if (!account.isSignedIn) return
        val mapping = account.episodeMap()[episodeId] ?: return
        val (episodeUuid, podcastUuid) = mapping.split("|").takeIf { it.size == 2 } ?: return
        withContext(Dispatchers.IO) {
            try {
                withAuth { token ->
                    val durationSeconds = (durationMs / 1000).coerceAtLeast(0)
                    api.updateEpisode(
                        token = token,
                        episodeUuid = episodeUuid,
                        podcastUuid = podcastUuid,
                        positionSeconds = if (completed) durationSeconds else positionMs / 1000,
                        durationSeconds = durationSeconds,
                        status = if (completed) PocketCastsApi.STATUS_COMPLETE else PocketCastsApi.STATUS_IN_PROGRESS
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not send position for $episodeId", e)
            }
        }
    }

    private suspend fun doSync(token: String, onProgress: (String) -> Unit): SyncSummary {
        val syncStartedAt = System.currentTimeMillis()
        val lastSync = account.lastSyncAt
        var imported = 0
        var failures = 0
        var pulled = 0
        var pushed = 0

        // 1. Subscriptions: match Pocket Casts podcasts to CalmCast ones by feed URL, import the rest.
        onProgress("Getting your Pocket Casts podcasts…")
        val remotePodcasts = api.subscribedPodcasts(token)
        Log.i(TAG, "Pocket Casts has ${remotePodcasts.size} subscriptions")
        val feedUrls = api.exportFeedUrls(remotePodcasts.map { it.uuid })
        Log.i(TAG, "Got ${feedUrls.size} feed URLs")
        val localByFeed = subscriptionManager.getSubscriptions()
            .filter { !it.feedUrl.isNullOrBlank() }
            .associateBy { normalizeUrl(it.feedUrl!!) }

        val podcastMap = account.podcastMap().toMutableMap()
        val toImport = mutableListOf<Pair<PocketCastsApi.RemotePodcast, String>>()
        for (remote in remotePodcasts) {
            val feedUrl = feedUrls[remote.uuid] ?: continue
            val local = localByFeed[normalizeUrl(feedUrl)]
            if (local != null) podcastMap[local.id] = remote.uuid else toImport += remote to feedUrl
        }
        toImport.forEachIndexed { index, (remote, feedUrl) ->
            onProgress("Adding podcasts (${index + 1} of ${toImport.size})")
            repository.subscribeToRSSUrl(feedUrl)
                .onSuccess { podcast ->
                    podcastMap[podcast.id] = remote.uuid
                    imported++
                }
                .onFailure { e ->
                    Log.w(TAG, "Could not import ${remote.title} ($feedUrl)", e)
                    failures++
                }
        }
        account.savePodcastMap(podcastMap)

        // 2. Playback positions for every matched podcast that is still subscribed in CalmCast.
        val subscribedIds = subscriptionManager.getSubscribedPodcastIds().toSet()
        val toSync = podcastMap.filterKeys { it in subscribedIds }
        var done = 0
        for ((localPodcastId, podcastUuid) in toSync) {
            onProgress("Syncing positions (${++done} of ${toSync.size})")
            try {
                val (p, s) = syncPodcastPositions(token, localPodcastId, podcastUuid, lastSync, syncStartedAt)
                pulled += p
                pushed += s
            } catch (e: PocketCastsApi.AuthException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not sync positions for $localPodcastId", e)
                failures++
            }
        }

        account.lastSyncAt = syncStartedAt
        return SyncSummary(imported, podcastMap.size, pulled, pushed, failures)
    }

    /** Returns (positions pulled, positions pushed). */
    private suspend fun syncPodcastPositions(
        token: String,
        localPodcastId: String,
        podcastUuid: String,
        lastSync: Long,
        syncStartedAt: Long
    ): Pair<Int, Int> {
        val localEpisodes = repository.getPodcastDetails(localPodcastId).first().getOrNull()?.episodes
            ?: return 0 to 0
        if (localEpisodes.isEmpty()) return 0 to 0

        val remoteEpisodes = api.podcastEpisodes(podcastUuid)
        val byUrl = remoteEpisodes.filter { it.url.isNotBlank() }.associateBy { normalizeUrl(it.url) }
        val byUrlNoQuery = remoteEpisodes.filter { it.url.isNotBlank() }.associateBy { normalizeUrl(it.url, keepQuery = false) }
        val byTitle = remoteEpisodes.filter { it.title.isNotBlank() }.associateBy { normalizeTitle(it.title) }

        val matches = mutableMapOf<String, String>() // local episode id -> remote episode uuid
        for (episode in localEpisodes) {
            val remote = byUrl[normalizeUrl(episode.audioUrl)]
                ?: byUrlNoQuery[normalizeUrl(episode.audioUrl, keepQuery = false)]
                ?: byTitle[normalizeTitle(episode.title)]
                ?: continue
            matches[episode.id] = remote.uuid
        }
        account.putEpisodeMappings(matches.mapValues { (_, uuid) -> "$uuid|$podcastUuid" })
        if (matches.isEmpty()) return 0 to 0

        val progress = api.episodeProgress(token, podcastUuid).associateBy { it.uuid }
        val localPositions = playbackPositionDao.getPlaybackPositions(matches.keys.toList()).associateBy { it.episodeId }
        val episodesById = localEpisodes.associateBy { it.id }

        var pulled = 0
        var pushed = 0
        for ((episodeId, remoteUuid) in matches) {
            val local = localPositions[episodeId]
            val remote = progress[remoteUuid]
            val remoteStatus = remote?.playingStatus ?: PocketCastsApi.STATUS_UNPLAYED
            val remoteMs = (remote?.playedUpToSeconds ?: 0L) * 1000
            val localDurationMs = (DateTimeFormatter.parseDuration(episodesById[episodeId]?.duration) ?: 0L) * 1000
            val durationMs = localDurationMs.takeIf { it > 0 } ?: ((remote?.durationSeconds ?: 0L) * 1000)

            val localChanged = local != null && local.position > 0 && local.lastPlayed > lastSync
            // On the very first sync there is no common baseline, so Pocket Casts wins
            // unless it has nothing for this episode.
            val pushLocal = localChanged && (lastSync > 0 || remoteStatus == PocketCastsApi.STATUS_UNPLAYED)

            if (pushLocal) {
                val completed = durationMs > 0 && local!!.position.toDouble() / durationMs > 0.99
                api.updateEpisode(
                    token = token,
                    episodeUuid = remoteUuid,
                    podcastUuid = podcastUuid,
                    positionSeconds = local!!.position / 1000,
                    durationSeconds = durationMs / 1000,
                    status = if (completed) PocketCastsApi.STATUS_COMPLETE else PocketCastsApi.STATUS_IN_PROGRESS
                )
                pushed++
                continue
            }

            val targetMs = when (remoteStatus) {
                // CalmCast treats >99% as finished and restarts from the top, so store the full duration.
                PocketCastsApi.STATUS_COMPLETE -> durationMs.takeIf { it > 0 }
                PocketCastsApi.STATUS_IN_PROGRESS -> remoteMs.takeIf { it > 0 }
                else -> null
            } ?: continue

            if (local == null || abs(local.position - targetMs) > POSITION_TOLERANCE_MS) {
                // Stamp just before this sync so the pulled value is not sent back next time.
                playbackPositionDao.insert(PlaybackPosition(episodeId, targetMs, syncStartedAt - 1))
                pulled++
            }
        }
        return pulled to pushed
    }

    /** Runs [block] with a valid access token, refreshing it once if it has expired. */
    private suspend fun <T> withAuth(block: suspend (String) -> T): T {
        val needsRefresh = System.currentTimeMillis() >= account.accessTokenExpiresAt
        val token = if (needsRefresh) refreshTokens() else account.accessToken!!
        return try {
            block(token)
        } catch (e: PocketCastsApi.AuthException) {
            if (needsRefresh) throw e
            block(refreshTokens())
        }
    }

    private suspend fun refreshTokens(): String {
        val refresh = account.refreshToken
            ?: throw PocketCastsApi.AuthException("Pocket Casts sign-in expired. Sign in again.")
        val tokens = try {
            api.refresh(refresh)
        } catch (e: PocketCastsApi.AuthException) {
            throw PocketCastsApi.AuthException("Pocket Casts sign-in expired. Sign in again.")
        }
        account.saveTokens(tokens)
        return tokens.accessToken
    }

    companion object {
        private const val TAG = "PocketCastsSync"
        private const val POSITION_TOLERANCE_MS = 5_000L

        internal fun normalizeUrl(url: String, keepQuery: Boolean = true): String {
            var u = url.trim().lowercase()
            u = u.removePrefix("https://").removePrefix("http://").removePrefix("www.")
            if (!keepQuery) u = u.substringBefore('?')
            return u.substringBefore('#').trimEnd('/')
        }

        internal fun normalizeTitle(title: String): String =
            title.trim().lowercase().replace(Regex("\\s+"), " ")
    }
}
