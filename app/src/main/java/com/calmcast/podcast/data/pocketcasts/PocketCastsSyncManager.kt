package com.calmcast.podcast.data.pocketcasts

import android.util.Log
import com.calmcast.podcast.data.EpisodeState
import com.calmcast.podcast.data.EpisodeStateDao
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
 *  - Played and archived: two-way. A change made in CalmCast and not yet sent wins;
 *    otherwise the Pocket Casts state is applied locally. Changes are also sent right away.
 */
class PocketCastsSyncManager(
    private val account: PocketCastsAccount,
    private val repository: PodcastRepository,
    private val subscriptionManager: SubscriptionManager,
    private val playbackPositionDao: PlaybackPositionDao,
    private val episodeStateDao: EpisodeStateDao,
    private val api: PocketCastsApi = PocketCastsApi()
) {

    data class SyncSummary(
        val podcastsImported: Int,
        val podcastsMatched: Int,
        val positionsPulled: Int,
        val positionsPushed: Int,
        val statesPulled: Int,
        val statesPushed: Int,
        val failures: Int
    ) {
        fun describe(): String {
            val parts = mutableListOf<String>()
            if (podcastsImported > 0) parts += "$podcastsImported new ${plural(podcastsImported, "podcast")}"
            if (positionsPulled > 0) parts += "$positionsPulled ${plural(positionsPulled, "position")} updated"
            if (statesPulled > 0) parts += "$statesPulled played/archived ${plural(statesPulled, "change")}"
            val sent = positionsPushed + statesPushed
            if (sent > 0) parts += "$sent sent to Pocket Casts"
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
        sessionGeneration++
        account.clear()
        account.saveTokens(tokens.copy(email = tokens.email ?: email.trim()))
    }

    suspend fun signOut() {
        sessionGeneration++
        account.clear()
        // Unsent played/archived changes belong to the account they were made under.
        episodeStateDao.clearAllPending()
    }

    /** Bumped on sign-out so a token refresh that was already in flight can't sign the account back in. */
    @Volatile
    private var sessionGeneration = 0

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
                    val sentLastPlayed = playbackPositionDao.getPlaybackPosition(episodeId)?.lastPlayed
                    api.updateEpisode(
                        token = token,
                        episodeUuid = episodeUuid,
                        podcastUuid = podcastUuid,
                        positionSeconds = if (completed) durationSeconds else positionMs / 1000,
                        durationSeconds = durationSeconds,
                        status = if (completed) PocketCastsApi.STATUS_COMPLETE else PocketCastsApi.STATUS_IN_PROGRESS
                    )
                    // Pocket Casts now has this position: only later local changes count as unsent.
                    if (sentLastPlayed != null) account.putEpisodeAcks(mapOf(episodeId to sentLastPlayed))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not send position for $episodeId", e)
            }
        }
    }

    private suspend fun doSync(token: String, onProgress: (String) -> Unit): SyncSummary {
        val syncStartedAt = System.currentTimeMillis()
        var imported = 0
        var failures = 0
        var counts = Counts()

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
            onProgress("Syncing episodes (${++done} of ${toSync.size})")
            try {
                counts += syncPodcastPositions(token, localPodcastId, podcastUuid, syncStartedAt)
            } catch (e: PocketCastsApi.AuthException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not sync positions for $localPodcastId", e)
                failures++
            }
        }

        account.lastSyncAt = syncStartedAt
        return SyncSummary(
            podcastsImported = imported,
            podcastsMatched = podcastMap.size,
            positionsPulled = counts.positionsPulled,
            positionsPushed = counts.positionsPushed,
            statesPulled = counts.statesPulled,
            statesPushed = counts.statesPushed,
            failures = failures + counts.failures
        )
    }

    private data class Counts(
        val positionsPulled: Int = 0,
        val positionsPushed: Int = 0,
        val statesPulled: Int = 0,
        val statesPushed: Int = 0,
        val failures: Int = 0
    ) {
        operator fun plus(o: Counts) = Counts(
            positionsPulled + o.positionsPulled,
            positionsPushed + o.positionsPushed,
            statesPulled + o.statesPulled,
            statesPushed + o.statesPushed,
            failures + o.failures
        )
    }

    /** Syncs played/archived state and then playback positions for one podcast. */
    private suspend fun syncPodcastPositions(
        token: String,
        localPodcastId: String,
        podcastUuid: String,
        syncStartedAt: Long
    ): Counts {
        // When this podcast last synced completely. A failed run leaves it unchanged, so unsent
        // local changes are still treated as unsent next time.
        val podcastSyncedAt = account.podcastSyncedAt(podcastUuid)
        val localEpisodes = repository.getPodcastDetails(localPodcastId).first().getOrNull()?.episodes
            ?: return Counts()
        if (localEpisodes.isEmpty()) return Counts()

        val remoteEpisodes = api.podcastEpisodes(podcastUuid)
        val withUrl = remoteEpisodes.filter { it.url.isNotBlank() }
        val byUrl = withUrl.groupBy { normalizeUrl(it.url) }
        val byUrlNoQuery = withUrl.groupBy { normalizeUrl(it.url, keepQuery = false) }
        val byTitle = remoteEpisodes.filter { it.title.isNotBlank() }.groupBy { normalizeTitle(it.title) }

        val matches = mutableMapOf<String, String>() // local episode id -> remote episode uuid
        for (episode in localEpisodes) {
            val title = normalizeTitle(episode.title)
            val remote = pickUnique(byUrl[normalizeUrl(episode.audioUrl)], title)
                ?: pickUnique(byUrlNoQuery[normalizeUrl(episode.audioUrl, keepQuery = false)], title)
                ?: byTitle[title]?.singleOrNull()
                ?: continue
            matches[episode.id] = remote.uuid
        }
        account.putEpisodeMappings(matches.mapValues { (_, uuid) -> "$uuid|$podcastUuid" })
        if (matches.isEmpty()) {
            account.setPodcastSyncedAt(podcastUuid, syncStartedAt)
            return Counts()
        }

        val progress = api.episodeProgress(token, podcastUuid).associateByTo(mutableMapOf()) { it.uuid }
        val episodesById = localEpisodes.associateBy { it.id }
        // Played/archived first: a pending "unplayed" is sent and reflected in [progress], so the
        // position pass below doesn't pull back the old finished state.
        // A failure here is counted but doesn't stop the position pass for this podcast.
        val stateCounts = try {
            syncEpisodeStates(token, podcastUuid, matches, progress) { episodeId, remote ->
                durationMs(episodesById[episodeId]?.duration, remote)
            }
        } catch (e: PocketCastsApi.AuthException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not sync played/archived state for $localPodcastId", e)
            Counts(failures = 1)
        }
        val localPositions = playbackPositionDao.getPlaybackPositions(matches.keys.toList()).associateBy { it.episodeId }
        val acks = account.episodeAcks()
        val newAcks = mutableMapOf<String, Long>()

        var pulled = 0
        var pushed = 0
        for ((episodeId, remoteUuid) in matches) {
            val local = localPositions[episodeId]
            val remote = progress[remoteUuid]
            val remoteStatus = remote?.playingStatus ?: PocketCastsApi.STATUS_UNPLAYED
            val remoteMs = (remote?.playedUpToSeconds ?: 0L) * 1000
            val durationMs = durationMs(episodesById[episodeId]?.duration, remote)

            // A local position is unsent if it changed after the last value Pocket Casts
            // acknowledged for this episode (or, failing that, after this podcast last synced).
            val baseline = acks[episodeId] ?: podcastSyncedAt
            val localChanged = local != null && local.position > 0 && local.lastPlayed > baseline
            // With no common baseline yet, Pocket Casts wins unless it has nothing for this episode.
            val hasBaseline = acks.containsKey(episodeId) || podcastSyncedAt > 0
            val pushLocal = localChanged && (hasBaseline || remoteStatus == PocketCastsApi.STATUS_UNPLAYED)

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
                newAcks[episodeId] = local.lastPlayed
                pushed++
                continue
            }

            val targetMs = when {
                // CalmCast treats >99% as finished and restarts from the top, so store the full duration.
                remoteStatus == PocketCastsApi.STATUS_COMPLETE -> durationMs.takeIf { it > 0 }
                remoteStatus == PocketCastsApi.STATUS_IN_PROGRESS -> remoteMs.takeIf { it > 0 }
                // Explicitly marked unplayed in Pocket Casts: reset here too. No entry at all
                // means Pocket Casts has nothing for it, which leaves the local position alone.
                remote != null && remoteStatus == PocketCastsApi.STATUS_UNPLAYED &&
                    local != null && local.position > 0 -> 0L
                else -> null
            } ?: continue

            if (local == null || abs(local.position - targetMs) > POSITION_TOLERANCE_MS) {
                // Playback may have saved a newer position while this sync was running;
                // if so, keep it so the next sync sends it.
                val latest = playbackPositionDao.getPlaybackPosition(episodeId)
                if (latest?.lastPlayed != local?.lastPlayed) continue
                // Stamp just before this sync so the pulled value is not sent back next time.
                playbackPositionDao.insert(PlaybackPosition(episodeId, targetMs, syncStartedAt - 1))
                newAcks[episodeId] = syncStartedAt - 1
                pulled++
            }
        }
        account.putEpisodeAcks(newAcks)
        account.setPodcastSyncedAt(podcastUuid, syncStartedAt)
        return stateCounts + Counts(positionsPulled = pulled, positionsPushed = pushed)
    }

    /**
     * Two-way played/archived sync for the matched episodes of one podcast. A change made in
     * CalmCast and not yet sent is sent; otherwise the Pocket Casts state is applied. An episode
     * Pocket Casts has no entry for keeps its local state.
     */
    private suspend fun syncEpisodeStates(
        token: String,
        podcastUuid: String,
        matches: Map<String, String>,
        progress: MutableMap<String, PocketCastsApi.RemoteProgress>,
        durationOf: (String, PocketCastsApi.RemoteProgress?) -> Long
    ): Counts {
        val states = episodeStateDao.getAll(matches.keys.toList()).associateBy { it.episodeId }
        val archiveChanges = mutableListOf<Pair<EpisodeState, PocketCastsApi.ArchiveChange>>()
        var pulled = 0
        var pushed = 0
        for ((episodeId, remoteUuid) in matches) {
            val local = states[episodeId]
            val remote = progress[remoteUuid]
            var played = local?.played ?: false
            var archived = local?.archived ?: false

            if (local?.playedModified != null) {
                val durationMs = durationOf(episodeId, remote)
                sendPlayed(token, episodeId, remoteUuid, podcastUuid, local.played, local.playedModified, durationMs)
                if (episodeStateDao.clearPlayedModified(episodeId, local.playedModified) > 0) {
                    progress[remoteUuid] = PocketCastsApi.RemoteProgress(
                        uuid = remoteUuid,
                        playingStatus = if (local.played) PocketCastsApi.STATUS_COMPLETE else PocketCastsApi.STATUS_UNPLAYED,
                        playedUpToSeconds = if (local.played) durationMs / 1000 else 0L,
                        durationSeconds = durationMs / 1000,
                        isArchived = remote?.isArchived ?: local.archived
                    )
                } else {
                    // Changed again in CalmCast while this was being sent: leave the position
                    // alone this time; the newer change is sent next.
                    progress.remove(remoteUuid)
                }
                pushed++
            } else if (remote != null) {
                played = remote.playingStatus == PocketCastsApi.STATUS_COMPLETE
            }

            if (local?.archivedModified != null) {
                archiveChanges += local to PocketCastsApi.ArchiveChange(
                    episodeUuid = remoteUuid,
                    podcastUuid = podcastUuid,
                    archived = local.archived,
                    modifiedAt = local.archivedModified
                )
            } else if (remote != null) {
                archived = remote.isArchived
            }

            val pulledPlayed = local?.playedModified == null && played != (local?.played ?: false)
            val pulledArchived = local?.archivedModified == null && archived != (local?.archived ?: false)
            if (pulledPlayed || pulledArchived) {
                episodeStateDao.insertIfMissing(EpisodeState(episodeId))
                var changed = 0
                if (pulledPlayed) changed += episodeStateDao.pullPlayed(episodeId, played)
                if (pulledArchived) changed += episodeStateDao.pullArchived(episodeId, archived)
                if (changed > 0) pulled++
            }
        }
        if (archiveChanges.isNotEmpty()) {
            api.updateArchived(token, account.deviceId, archiveChanges.map { it.second })
            for ((state, change) in archiveChanges) clearArchivedModified(state.episodeId, change.modifiedAt)
            pushed += archiveChanges.size
        }
        return Counts(statesPulled = pulled, statesPushed = pushed)
    }

    /**
     * Sends a played or archived change made in CalmCast right away, if the episode is already
     * matched. Anything that can't be sent now stays pending for the next full sync.
     */
    suspend fun pushEpisodeState(episodeId: String, durationMs: Long) {
        if (!account.isSignedIn) return
        val mapping = account.episodeMap()[episodeId] ?: return
        val (episodeUuid, podcastUuid) = mapping.split("|").takeIf { it.size == 2 } ?: return
        // Shares the full sync's lock, so a sync can't apply a Pocket Casts state it read
        // before this change was sent.
        withContext(Dispatchers.IO) {
            syncMutex.withLock {
                try {
                    withAuth { token ->
                        val state = episodeStateDao.get(episodeId) ?: return@withAuth
                        state.playedModified?.let { modified ->
                            sendPlayed(token, episodeId, episodeUuid, podcastUuid, state.played, modified, durationMs)
                            episodeStateDao.clearPlayedModified(episodeId, modified)
                        }
                        state.archivedModified?.let { modified ->
                            api.updateArchived(
                                token,
                                account.deviceId,
                                listOf(PocketCastsApi.ArchiveChange(episodeUuid, podcastUuid, state.archived, modified))
                            )
                            clearArchivedModified(episodeId, modified)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Could not send played/archived state for $episodeId", e)
                }
            }
        }
    }

    /**
     * Sends a played/unplayed change. The position it supersedes is acknowledged with it, so the
     * position pass doesn't then send an older partial position that would undo it. A position
     * saved after the change (newer listening) is left unacknowledged and still gets sent.
     */
    private suspend fun sendPlayed(
        token: String,
        episodeId: String,
        episodeUuid: String,
        podcastUuid: String,
        played: Boolean,
        modifiedAt: Long,
        durationMs: Long
    ) {
        val saved = playbackPositionDao.getPlaybackPosition(episodeId)
        val savedLastPlayed = saved?.lastPlayed?.takeIf {
            // Unplayed saves position 0 just after stamping the change, so match on the reset itself.
            if (played) it <= modifiedAt else saved.position == 0L
        }
        val durationSeconds = (durationMs / 1000).coerceAtLeast(0)
        api.updateEpisode(
            token = token,
            episodeUuid = episodeUuid,
            podcastUuid = podcastUuid,
            positionSeconds = if (played) durationSeconds else 0L,
            durationSeconds = durationSeconds,
            status = if (played) PocketCastsApi.STATUS_COMPLETE else PocketCastsApi.STATUS_UNPLAYED
        )
        if (savedLastPlayed != null) account.putEpisodeAcks(mapOf(episodeId to savedLastPlayed))
    }

    private suspend fun clearArchivedModified(episodeId: String, sent: Long) =
        episodeStateDao.clearArchivedModified(episodeId, sent)

    private fun durationMs(localDuration: String?, remote: PocketCastsApi.RemoteProgress?): Long {
        val localMs = (DateTimeFormatter.parseDuration(localDuration) ?: 0L) * 1000
        return localMs.takeIf { it > 0 } ?: ((remote?.durationSeconds ?: 0L) * 1000)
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
        val generation = sessionGeneration
        val refresh = account.refreshToken?.takeIf { account.isSignedIn }
            ?: throw PocketCastsApi.AuthException("Pocket Casts sign-in expired. Sign in again.")
        val tokens = try {
            api.refresh(refresh)
        } catch (e: PocketCastsApi.AuthException) {
            throw PocketCastsApi.AuthException("Pocket Casts sign-in expired. Sign in again.")
        }
        if (generation != sessionGeneration || !account.isSignedIn) {
            throw PocketCastsApi.AuthException("Signed out of Pocket Casts")
        }
        account.saveTokens(tokens)
        return tokens.accessToken
    }

    companion object {
        private const val TAG = "PocketCastsSync"
        private const val POSITION_TOLERANCE_MS = 5_000L

        /**
         * Normalizes a feed or enclosure URL for matching. Scheme and host are case-insensitive,
         * so they are lowercased (and http/https and "www." are ignored); the path and query are
         * case-sensitive and kept as-is.
         */
        internal fun normalizeUrl(url: String, keepQuery: Boolean = true): String {
            var u = url.trim()
            val schemeEnd = u.indexOf("://")
            if (schemeEnd in 1..10) u = u.substring(schemeEnd + 3)
            val hostEnd = u.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) u.length else it }
            val host = u.substring(0, hostEnd).lowercase().removePrefix("www.")
            var rest = u.substring(hostEnd).substringBefore('#')
            if (!keepQuery) rest = rest.substringBefore('?')
            val path = rest.substringBefore('?').trimEnd('/')
            val query = rest.substringAfter('?', missingDelimiterValue = "")
            return host + path + if (query.isNotEmpty()) "?$query" else ""
        }

        /** One candidate wins outright; several are narrowed by title; still ambiguous means no match. */
        internal fun pickUnique(
            candidates: List<PocketCastsApi.RemoteEpisode>?,
            normalizedTitle: String
        ): PocketCastsApi.RemoteEpisode? {
            if (candidates.isNullOrEmpty()) return null
            candidates.singleOrNull()?.let { return it }
            return candidates.filter { normalizeTitle(it.title) == normalizedTitle }.singleOrNull()
        }

        internal fun normalizeTitle(title: String): String =
            title.trim().lowercase().replace(Regex("\\s+"), " ")
    }
}
