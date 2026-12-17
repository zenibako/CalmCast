package com.calmcast.podcast.ui

import android.app.Application
import android.content.ComponentName
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.PlaybackParameters
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.calmcast.podcast.CalmCastApplication
import com.calmcast.podcast.PlaybackService
import com.calmcast.podcast.PlaybackError
import com.calmcast.podcast.api.FeedGoneException
import com.calmcast.podcast.api.FeedNotFoundException
import com.calmcast.podcast.data.EpisodeState
import com.calmcast.podcast.data.NowPlayingStorage
import com.calmcast.podcast.data.PodcastDatabase
import com.calmcast.podcast.data.PodcastSnapshot
import com.calmcast.podcast.data.PlaybackPosition
import com.calmcast.podcast.data.PlaybackPositionDao
import com.calmcast.podcast.data.Podcast
import com.calmcast.podcast.data.PodcastDao
import com.calmcast.podcast.data.PodcastRepository
import com.calmcast.podcast.data.PodcastRepository.Episode
import com.calmcast.podcast.data.PodcastRepository.PodcastWithEpisodes
import com.calmcast.podcast.data.SettingsManager
import com.calmcast.podcast.data.SubscriptionManager
import com.calmcast.podcast.data.DownloadLocation
import com.calmcast.podcast.data.download.Download
import com.calmcast.podcast.data.download.DownloadDao
import com.calmcast.podcast.data.download.DownloadManager
import com.calmcast.podcast.data.download.StorageManager
import com.calmcast.podcast.data.pocketcasts.PocketCastsAccount
import com.calmcast.podcast.data.pocketcasts.PocketCastsSyncManager
import com.calmcast.podcast.utils.DateTimeFormatter
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import java.io.File
import java.util.concurrent.TimeUnit

class PodcastViewModel(
    private val application: Application,
    private val podcastDao: PodcastDao,
    private val playbackPositionDao: PlaybackPositionDao,
    private val downloadDao: DownloadDao,
    private val downloadManager: DownloadManager,
    private val settingsManager: SettingsManager
) : ViewModel() {

    companion object {
        private const val TAG = "PodcastViewModel"
        private const val SEARCH_DEBOUNCE_MS = 500L
        private const val POCKET_CASTS_AUTO_SYNC_INTERVAL_MS = 15 * 60 * 1000L
    }

    private val subscriptionManager = SubscriptionManager(application, podcastDao)
    private val episodeStateDao = PodcastDatabase.getDatabase(application).episodeStateDao()
    private val repository = PodcastRepository(
        com.calmcast.podcast.api.ItunesApiService(createCachedHttpClient()),
        subscriptionManager,
        podcastDao,
        playbackPositionDao
    )

    private val pocketCasts = PocketCastsSyncManager(
        PocketCastsAccount(application),
        repository,
        subscriptionManager,
        playbackPositionDao,
        episodeStateDao
    )

    /** Played/archived flags for episodes that have any, by episode id. */
    private val _episodeStates = mutableStateOf<Map<String, EpisodeState>>(emptyMap())
    val episodeStates: State<Map<String, EpisodeState>> = _episodeStates

    private val _pocketCastsEmail = mutableStateOf(pocketCasts.email.takeIf { pocketCasts.isSignedIn })
    val pocketCastsEmail: State<String?> = _pocketCastsEmail
    private val _isPocketCastsBusy = mutableStateOf(false)
    val isPocketCastsBusy: State<Boolean> = _isPocketCastsBusy
    private val _pocketCastsStatus = mutableStateOf<String?>(null)
    val pocketCastsStatus: State<String?> = _pocketCastsStatus
    private val _pocketCastsLastSyncAt = mutableLongStateOf(pocketCasts.lastSyncAt)
    val pocketCastsLastSyncAt: State<Long> = _pocketCastsLastSyncAt

    private val nowPlayingStorage: NowPlayingStorage by lazy {
        (application as CalmCastApplication).nowPlayingStorage
    }

    private val _subscriptions = mutableStateOf<List<Podcast>>(emptyList())
    val subscriptions: State<List<Podcast>> = _subscriptions

    private val _searchResults = mutableStateOf<List<Podcast>>(emptyList())
    val searchResults: State<List<Podcast>> = _searchResults

    private val _searchQuery = mutableStateOf("")
    val searchQuery: State<String> = _searchQuery

    private val _isLoading = mutableStateOf(false)
    val isLoading: State<Boolean> = _isLoading

    private val _errorMessage = mutableStateOf<String?>(null)

    private val _currentPodcastDetails = mutableStateOf<PodcastWithEpisodes?>(null)
    val currentPodcastDetails: State<PodcastWithEpisodes?> = _currentPodcastDetails

    private val _metadataLoading = mutableStateOf(false)

    private val _episodesLoading = mutableStateOf(false)
    val episodesLoading: State<Boolean> = _episodesLoading

    private val _detailError = mutableStateOf<Pair<Int, String>?>(null)
    val detailError: State<Pair<Int, String>?> = _detailError

    private val _downloads = mutableStateOf<List<Download>>(emptyList())
    val downloads: State<List<Download>> = _downloads

    private val _playbackPositions = mutableStateOf<Map<String, PlaybackPosition>>(emptyMap())
    val playbackPositions: State<Map<String, PlaybackPosition>> = _playbackPositions

    // Playback state
    private val _currentEpisode = mutableStateOf<Episode?>(null)
    val currentEpisode: State<Episode?> = _currentEpisode

    private val _currentArtworkUri = mutableStateOf<Uri?>(null)
    val currentArtworkUri: State<Uri?> = _currentArtworkUri

    private val _isPlaying = mutableStateOf(false)
    val isPlaying: State<Boolean> = _isPlaying

    private val _currentPosition = mutableLongStateOf(0L)
    val currentPosition: State<Long> = _currentPosition

    private val _duration = mutableLongStateOf(0L)
    val duration: State<Long> = _duration

    private val _isPlayerReady = mutableStateOf(false)

    private val _isBuffering = mutableStateOf(false)
    val isBuffering: State<Boolean> = _isBuffering

    private val _showFullPlayer = mutableStateOf(false)
    val showFullPlayer: State<Boolean> = _showFullPlayer

    private val _playbackError = mutableStateOf<PlaybackError?>(null)
    val playbackError: State<PlaybackError?> = _playbackError

    private var mediaController: MediaController? = null
    private lateinit var playerListener: Player.Listener
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var positionUpdateJob: Job? = null

    // Settings
    private val _isPictureInPictureEnabled = mutableStateOf(false)
    val isPictureInPictureEnabled: State<Boolean> = _isPictureInPictureEnabled

    private val _isAutoDownloadEnabled = mutableStateOf(false)
    val isAutoDownloadEnabled: State<Boolean> = _isAutoDownloadEnabled

    private val _skipSeconds = mutableIntStateOf(10)
    val skipSeconds: State<Int> = _skipSeconds

    private val _isKeepScreenOnEnabled = mutableStateOf(false)
    val isKeepScreenOnEnabled: State<Boolean> = _isKeepScreenOnEnabled

    private val _removeHorizontalDividers = mutableStateOf(false)
    val removeHorizontalDividers: State<Boolean> = _removeHorizontalDividers

    private val _sleepTimerEnabled = mutableStateOf(false)
    val sleepTimerEnabled: State<Boolean> = _sleepTimerEnabled

    private val _sleepTimerMinutes = mutableIntStateOf(0)
    val sleepTimerMinutes: State<Int> = _sleepTimerMinutes

    private val _isSleepTimerActive = mutableStateOf(false)
    val isSleepTimerActive: State<Boolean> = _isSleepTimerActive

    private val _sleepTimerRemainingSeconds = mutableLongStateOf(0L)
    val sleepTimerRemainingSeconds: State<Long> = _sleepTimerRemainingSeconds

    private val _downloadLocation = mutableStateOf(DownloadLocation.INTERNAL)
    val downloadLocation: State<DownloadLocation> = _downloadLocation

    private val _isExternalStorageAvailable = mutableStateOf(false)
    val isExternalStorageAvailable: State<Boolean> = _isExternalStorageAvailable

    private val _isAddingRSSFeed = mutableStateOf(false)
    val isAddingRSSFeed: State<Boolean> = _isAddingRSSFeed

    private val _playbackSpeed = mutableStateOf(1f)
    val playbackSpeed: State<Float> = _playbackSpeed

    private val _isAutoPlayNextEpisodeEnabled = mutableStateOf(false)
    val isAutoPlayNextEpisodeEnabled: State<Boolean> = _isAutoPlayNextEpisodeEnabled

    private val _isWiFiOnlyDownloadsEnabled = mutableStateOf(false)
    val isWiFiOnlyDownloadsEnabled: State<Boolean> = _isWiFiOnlyDownloadsEnabled

    private val _isFetchingLatestEpisodes = mutableStateOf(false)
    val isFetchingLatestEpisodes: State<Boolean> = _isFetchingLatestEpisodes

    private var searchJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var lastSaveTime: Long = 0L
    private val SAVE_INTERVAL_MS = 10000L // 10 seconds

    private enum class AutoplayContext {
        PODCAST,
        DOWNLOADS
    }

    private var lastAutoplayContext: AutoplayContext = AutoplayContext.PODCAST

    private fun createCachedHttpClient(): OkHttpClient {
        val cacheDir = File(application.cacheDir, "http_rss_cache")
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val cache = Cache(cacheDir, 50L * 1024 * 1024) // 50MB

        return OkHttpClient.Builder()
            .cache(cache)
            .addInterceptor(Interceptor { chain ->
                val requestWithUserAgent = chain.request().newBuilder()
                    .header("User-Agent", "CalmCast/1.0 (Android; Podcast Player)")
                    .build()
                chain.proceed(requestWithUserAgent)
            })
            .addInterceptor(HttpLoggingInterceptor { message ->

            }.apply {
                level = HttpLoggingInterceptor.Level.BODY
            })
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    init {
        cleanupInvalidDownloads()
        loadInitialData()
        restoreState() // Restore playback state on cold start
        observeDownloads()
        observeEpisodeStates()
        initializeMediaController()
        registerPlaybackServiceErrorCallback()
        loadSettings()
    }

    private fun cleanupInvalidDownloads() {
        viewModelScope.launch {
            try {
                downloadDao.deleteInvalidDownloads()
            } catch (e: Exception) {
                Log.e(TAG, "Error cleaning up invalid downloads", e)
            }
        }
    }

    private fun loadSettings() {
        _isPictureInPictureEnabled.value = settingsManager.isPictureInPictureEnabledSync()
        _skipSeconds.intValue = settingsManager.getSkipSecondsSync()
        _isAutoDownloadEnabled.value = settingsManager.isAutoDownloadEnabled()
        _isKeepScreenOnEnabled.value = settingsManager.isKeepScreenOnEnabledSync()
        _removeHorizontalDividers.value = settingsManager.removeHorizontalDividersSync()
        _sleepTimerEnabled.value = settingsManager.isSleepTimerEnabledSync()
        _sleepTimerMinutes.intValue = settingsManager.getSleepTimerMinutesSync()
        _isSleepTimerActive.value = settingsManager.isSleepTimerActiveSync()
        _downloadLocation.value = settingsManager.getDownloadLocationSync()
        _playbackSpeed.value = settingsManager.getPlaybackSpeedSync()
        _isExternalStorageAvailable.value = StorageManager.isExternalStorageAvailable(application)
        _isWiFiOnlyDownloadsEnabled.value = settingsManager.isWiFiOnlyDownloadsEnabledSync()

        viewModelScope.launch {
            settingsManager.isPictureInPictureEnabled.collect {
                _isPictureInPictureEnabled.value = it
            }
        }
        viewModelScope.launch {
            settingsManager.skipSeconds.collect {
                _skipSeconds.intValue = it
            }
        }
        viewModelScope.launch {
            settingsManager.autoDownloadEnabled.collect {
                _isAutoDownloadEnabled.value = it
            }
        }
        viewModelScope.launch {
            settingsManager.isKeepScreenOnEnabled.collect {
                _isKeepScreenOnEnabled.value = it
            }
        }
        viewModelScope.launch {
            settingsManager.removeHorizontalDividers.collect {
                _removeHorizontalDividers.value = it
            }
        }
        viewModelScope.launch {
            settingsManager.sleepTimerEnabled.collect {
                _sleepTimerEnabled.value = it
                if (!it) {
                    stopSleepTimer()
                }
            }
        }
        viewModelScope.launch {
            settingsManager.sleepTimerMinutes.collect {
                _sleepTimerMinutes.intValue = it
            }
        }
        viewModelScope.launch {
            settingsManager.isSleepTimerActive.collect {
                _isSleepTimerActive.value = it
                if (!it) {
                    stopSleepTimer()
                }
            }
        }
        viewModelScope.launch {
            settingsManager.playbackSpeed.collect {
                _playbackSpeed.value = it
                applyPlaybackSpeed(it)
            }
        }
        viewModelScope.launch {
            settingsManager.isAutoPlayNextEpisodeEnabled.collect {
                _isAutoPlayNextEpisodeEnabled.value = it
            }
        }
        viewModelScope.launch {
            settingsManager.isWiFiOnlyDownloadsEnabled.collect {
                _isWiFiOnlyDownloadsEnabled.value = it
            }
        }
    }

    private fun restoreState() {
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                nowPlayingStorage.load()
            } ?: return@launch

            val episode = snapshot.episode
            val contextType = snapshot.contextType
            val positionMs = snapshot.positionMs
            val speed = snapshot.playbackSpeed
            val artworkUrl = snapshot.artworkUrl

            _currentEpisode.value = episode
            _currentPosition.longValue = positionMs
            _duration.longValue = DateTimeFormatter.parseDuration(episode.duration)?.times(1000L) ?: 0L
            setPlaybackSpeed(speed)

            if (artworkUrl != null) {
                _currentArtworkUri.value = artworkUrl.toUri()
            }

            if (contextType == AutoplayContext.PODCAST.name) {
                lastAutoplayContext = AutoplayContext.PODCAST
                launch {
                    val details = repository.getPodcastDetails(episode.podcastId).first().getOrNull()
                    if (details != null) {
                        _currentPodcastDetails.value = details
                        if (_currentArtworkUri.value == null) {
                            _currentArtworkUri.value = details.podcast.imageUrl?.toUri()
                        }
                    }
                }
            } else {
                lastAutoplayContext = AutoplayContext.DOWNLOADS
            }
        }
    }

    private fun persistSnapshot() {
        val episode = _currentEpisode.value ?: return
        val position = _currentPosition.longValue
        val speed = _playbackSpeed.value
        val context = lastAutoplayContext.name
        val artwork = _currentArtworkUri.value?.toString()

        viewModelScope.launch(Dispatchers.IO) {
            nowPlayingStorage.save(
                PodcastSnapshot(
                    episode = episode,
                    contextType = context,
                    positionMs = position,
                    playbackSpeed = speed,
                    artworkUrl = artwork
                )
            )
        }
    }

    private inner class PlayerListener : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _isPlaying.value = isPlaying
            if (isPlaying) {
                startPositionUpdates()
            } else {
                stopPositionUpdates()
                persistSnapshot()
                pushCurrentPositionToPocketCasts(completed = false)
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            _isPlayerReady.value = playbackState == Player.STATE_READY
            _isBuffering.value = playbackState == Player.STATE_BUFFERING
            if (playbackState == Player.STATE_ENDED) {
                _currentEpisode.value?.let { setEpisodePlayed(it, played = true) }
            }
            if (playbackState == Player.STATE_ENDED && settingsManager.isAutoPlayNextEpisodeEnabledSync()) {
                var handled = false
                when (lastAutoplayContext) {
                    AutoplayContext.PODCAST -> {
                        val episodes = _currentPodcastDetails.value?.episodes
                        val currentId = _currentEpisode.value?.id
                        val currentIndex = episodes?.indexOfFirst { it.id == currentId } ?: -1
                        val nextEpisode = if (currentIndex > 0) episodes?.get(currentIndex - 1) else null
                        if (nextEpisode != null) {
                            playEpisode(nextEpisode, restart = true, context = AutoplayContext.PODCAST)
                            handled = true
                        }
                    }
                    AutoplayContext.DOWNLOADS -> {
                        val downloadsOrdered = _downloads.value
                            .filter { download ->
                                download.status.name != "DELETED" &&
                                        download.episode.id.isNotBlank() &&
                                        download.episode.title.isNotBlank() &&
                                        download.episode.audioUrl.isNotBlank()
                            }
                            .sortedByDescending { it.episode.publishDateMillis }

                        val currentId = _currentEpisode.value?.id
                        val currentIndex = downloadsOrdered.indexOfFirst { it.episode.id == currentId }
                        val nextDownload = if (currentIndex > 0) downloadsOrdered.getOrNull(currentIndex - 1) else null
                        if (nextDownload != null) {
                            playEpisode(nextDownload.episode, restart = true, context = AutoplayContext.DOWNLOADS)
                            handled = true
                        }
                    }
                }
                if (handled) {
                    return
                }
            }

            if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
                _currentEpisode.value = null
                stopPositionUpdates()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            handleMediaItemChange(mediaItem)
        }
    }

    private fun handleMediaItemChange(mediaItem: MediaItem?) {
        val controller = mediaController ?: return
        if (mediaItem == null) {
            if (_currentEpisode.value != null && controller.playbackState == Player.STATE_IDLE) {
                val restoredEp = _currentEpisode.value!!
                val restoredPos = _currentPosition.longValue
                preparePlayerForRestoredItem(restoredEp, restoredPos)
                return
            }
            return
        }

        val mediaId = mediaItem.mediaId

        // 1) Prefer a fully populated episode from downloads
        val fromDownload = _downloads.value.find { it.episode.id == mediaId }?.episode
        if (fromDownload != null) {
            _currentEpisode.value = fromDownload
            return
        }

        // 2) Fall back to the currently loaded podcast details, if present
        val fromCurrentPodcast = _currentPodcastDetails.value?.episodes?.find { it.id == mediaId }
        if (fromCurrentPodcast != null) {
            _currentEpisode.value = fromCurrentPodcast
            return
        }

        val extras = mediaItem.mediaMetadata.extras
        if (extras != null && extras.containsKey("episodeId")) {
            val reconstructedEpisode = Episode(
                id = extras.getString("episodeId") ?: "",
                podcastId = extras.getString("podcastId") ?: "",
                podcastTitle = extras.getString("podcastTitle") ?: "",
                title = mediaItem.mediaMetadata.title.toString(),
                description = extras.getString("description"),
                publishDate = extras.getString("publishDate") ?: "",
                publishDateMillis = extras.getLong("publishDateMillis"),
                duration = extras.getString("duration") ?: "",
                audioUrl = extras.getString("audioUrl") ?: "",
                downloadedPath = extras.getString("downloadedPath")
            )
            _currentEpisode.value = reconstructedEpisode
            _currentArtworkUri.value = mediaItem.mediaMetadata.artworkUri
            return
        }

        // 4) If we still can't map this media item to a known episode, stop playback
        controller.stop()
        _isPlaying.value = false
        _currentEpisode.value = null
        stopPositionUpdates()
    }

    private fun preparePlayerForRestoredItem(episode: Episode, startPositionMs: Long) {
        val controller = mediaController ?: return

        // Ensure we have correct URL (downloaded or stream)
        var episodeToPlay = episode
        val download = _downloads.value.find { it.episode.id == episode.id }
        if (download?.downloadUri != null) {
            episodeToPlay = episode.copy(audioUrl = download.downloadUri)
        } else if (episode.downloadedPath != null) {
            episodeToPlay = episode.copy(audioUrl = episode.downloadedPath)
        }

        val artworkUri = _currentArtworkUri.value

        val mediaMetadata = MediaMetadata.Builder()
            .setTitle(episode.title)
            .setArtist(episode.podcastTitle)
            .setArtworkUri(artworkUri)
            .setExtras(android.os.Bundle().apply {
                putString("episodeId", episode.id)
                putString("podcastId", episode.podcastId)
                putString("podcastTitle", episode.podcastTitle)
                putString("description", episode.description)
                putString("publishDate", episode.publishDate)
                putLong("publishDateMillis", episode.publishDateMillis)
                putString("duration", episode.duration)
                putString("audioUrl", episode.audioUrl)
                putString("downloadedPath", episode.downloadedPath)
            })
            .build()

        val mediaItem = MediaItem.Builder()
            .setUri(episodeToPlay.audioUrl)
            .setMediaId(episode.id)
            .setMediaMetadata(mediaMetadata)
            .build()

        controller.setMediaItem(mediaItem, startPositionMs)
        controller.prepare()
        controller.pause() // Start paused on restore

        // Restore speed
        val params = PlaybackParameters(_playbackSpeed.value)
        controller.playbackParameters = params
    }

    private fun initializeMediaController() {
        playerListener = PlayerListener()
        val sessionToken = SessionToken(application, ComponentName(application, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(application, sessionToken).buildAsync()
        controllerFuture?.addListener({
            val controller = controllerFuture?.get() ?: return@addListener
            mediaController = controller
            controller.addListener(playerListener)

            if (controller.playbackState != Player.STATE_IDLE && controller.currentMediaItem != null) {
                // Player is already alive (service running), sync UI to it
                _currentPosition.longValue = controller.currentPosition
                _duration.longValue = controller.duration
                _isPlaying.value = controller.isPlaying
                _isBuffering.value = controller.playbackState == Player.STATE_BUFFERING
                handleMediaItemChange(controller.currentMediaItem)
            } else {
                // Player is fresh/idle. If we restored state, push it to player now.
                val restoredEp = _currentEpisode.value
                if (restoredEp != null) {
                    preparePlayerForRestoredItem(restoredEp, _currentPosition.longValue)
                }
            }

            if (controller.isPlaying) {
                startPositionUpdates()
            } else {
                stopPositionUpdates()
            }
        }, MoreExecutors.directExecutor())
    }

    private fun observeDownloads() {
        var lastLoadedIds: Set<String> = emptySet()
        downloadManager.downloads.onEach { downloadList ->
            _downloads.value = downloadList

            val currentIds = downloadList.map { it.episode.id }.toSet()
            if (currentIds != lastLoadedIds && currentIds.isNotEmpty()) {
                lastLoadedIds = currentIds
                try {
                    val positions = playbackPositionDao.getPlaybackPositions(currentIds.toList())
                    val newPositions = positions.associateBy { it.episodeId }
                    _playbackPositions.value = newPositions + _playbackPositions.value
                } catch (e: Exception) {
                    Log.e(TAG, "Error loading playback positions for downloads", e)
                }
            }
        }.launchIn(viewModelScope)
    }

    private fun startPositionUpdates() {
        positionUpdateJob?.cancel()
        positionUpdateJob = viewModelScope.launch {
            while (_isPlaying.value) {
                _currentPosition.longValue = mediaController?.currentPosition ?: 0L
                _duration.longValue = mediaController?.duration ?: 0L

                if (_currentEpisode.value != null && _currentPosition.longValue > 0) {
                    val currentTime = System.currentTimeMillis()
                    if (currentTime - lastSaveTime >= SAVE_INTERVAL_MS) {
                        lastSaveTime = currentTime
                        val episodeId = _currentEpisode.value!!.id
                        val position = _currentPosition.longValue
                        repository.savePlaybackPosition(
                            episodeId = episodeId,
                            position = position
                        )
                        val updatedPosition = PlaybackPosition(
                            episodeId = episodeId,
                            position = position,
                            lastPlayed = currentTime
                        )
                        _playbackPositions.value = _playbackPositions.value + (episodeId to updatedPosition)

                        // Persist snapshot periodically
                        persistSnapshot()
                    }
                }
                delay(500)
            }
        }
    }

    private fun stopPositionUpdates() {
        positionUpdateJob?.cancel()
        positionUpdateJob = null
    }

    private fun loadInitialData() {
        _isLoading.value = true
        viewModelScope.launch {
            try {
                // Load from database immediately
                val cachedPodcasts = subscriptionManager.getSubscriptions()
                _subscriptions.value = cachedPodcasts.sortedBy { it.title }
                _isLoading.value = false

                // Run refresh in background
                _isFetchingLatestEpisodes.value = true
                val refreshedPodcasts = refreshSubscribedPodcastEpisodes()
                _subscriptions.value = refreshedPodcasts.sortedBy { it.title }

                if (pocketCasts.isSignedIn &&
                    System.currentTimeMillis() - pocketCasts.lastSyncAt > POCKET_CASTS_AUTO_SYNC_INTERVAL_MS
                ) {
                    syncPocketCasts()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error loading initial data", e)
                _errorMessage.value = e.message
            } finally {
                _isFetchingLatestEpisodes.value = false
            }
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query

        searchJob?.cancel()

        if (query.isBlank()) {
            _searchResults.value = emptyList()
            _isLoading.value = false
        } else {
            searchJob = viewModelScope.launch {
                delay(SEARCH_DEBOUNCE_MS)
                _isLoading.value = true
                repository.searchPodcasts(query).collect { result ->
                    result.onSuccess { podcasts ->
                        _searchResults.value = podcasts
                        _isLoading.value = false
                    }.onFailure { exception ->
                        _errorMessage.value = exception.message
                        _isLoading.value = false
                    }
                }
            }
        }
    }

    fun subscribeToPodcast(podcast: Podcast) {
        viewModelScope.launch {
            repository.subscribeToPodcast(podcast).onSuccess {
                if (!_subscriptions.value.any { it.id == podcast.id }) {
                    val updatedList = (_subscriptions.value + podcast).sortedBy { it.title }
                    _subscriptions.value = updatedList
                }
            }.onFailure { _errorMessage.value = it.message }
        }
    }

    fun unsubscribeFromPodcast(podcastId: String) {
        viewModelScope.launch {
            repository.unsubscribeFromPodcast(podcastId).onSuccess {
                _subscriptions.value = _subscriptions.value.filter { it.id != podcastId }
            }.onFailure { error ->
                Log.e(TAG, "unsubscribeFromPodcast failed for $podcastId", error)
                _errorMessage.value = error.message
            }
        }
    }

    fun subscribeToRSSUrl(feedUrl: String, onResult: (Result<Podcast>) -> Unit = {}) {
        if (_isAddingRSSFeed.value) return
        _isAddingRSSFeed.value = true
        viewModelScope.launch {
            try {
                val result = repository.subscribeToRSSUrl(feedUrl)
                result.onSuccess { podcast ->
                    if (!_subscriptions.value.any { it.id == podcast.id }) {
                        val updatedList = (_subscriptions.value + podcast).sortedBy { it.title }
                        _subscriptions.value = updatedList
                    }
                }.onFailure {
                    _errorMessage.value = it.message
                }
                onResult(result)
            } finally {
                _isAddingRSSFeed.value = false
            }
        }
    }

    fun isSubscribed(podcastId: String): Boolean = _subscriptions.value.any { it.id == podcastId }

    fun fetchPodcastDetails(podcastId: String) {
        _metadataLoading.value = true
        _episodesLoading.value = true
        _detailError.value = null
        viewModelScope.launch {
            var podcast = podcastDao.getPodcast(podcastId)

            if (podcast == null) {
                val searchResult = _searchResults.value.find { it.id == podcastId }
                if (searchResult != null) {
                    podcastDao.insertPodcast(searchResult)
                    podcast = searchResult
                } else {
                    Log.e(TAG, "Podcast not found in search results either")
                }
            }

            _currentPodcastDetails.value = PodcastWithEpisodes(podcast, emptyList())
            _metadataLoading.value = false

            try {
                repository.getPodcastDetails(podcastId).collect { result ->
                    result.onSuccess { podcastWithEpisodes ->
                        if (podcastWithEpisodes != null) {
                            _currentPodcastDetails.value = podcastWithEpisodes

                            val episodeIds = podcastWithEpisodes.episodes.map { it.id }
                            val positions = playbackPositionDao.getPlaybackPositions(episodeIds)
                            _playbackPositions.value =
                                _playbackPositions.value + positions.associateBy { it.episodeId }

                            if (podcastWithEpisodes.episodes.isNotEmpty()) {
                                podcastDao.updateLastSeenEpisodeId(
                                    podcast.id,
                                    podcastWithEpisodes.episodes[0].id
                                )
                            }

                            if (podcast.newEpisodeCount > 0) {
                                podcastDao.updateNewEpisodeCount(podcast.id, 0)

                                val index = _subscriptions.value.indexOf(podcast)
                                if (index != -1) {
                                    // get updated podcast from database
                                    val updatedPod = podcastDao.getPodcast(podcast.id)

                                    _subscriptions.value =
                                        _subscriptions.value.toMutableList().apply {
                                            set(index, updatedPod)
                                        }
                                }
                            }
                        }
                        _episodesLoading.value = false
                    }.onFailure { exception ->
                        Log.e(TAG, "Error fetching episodes", exception)
                        when (exception) {
                            is FeedNotFoundException -> _detailError.value = 404 to "Podcast feed not found"
                            is FeedGoneException -> {
                                // Check if it's a 403 error
                                val errorCode = if (exception.message?.contains("403") == true) 403 else 410
                                val message = exception.message ?: "Podcast feed unavailable"
                                _detailError.value = errorCode to message
                            }
                            else -> _errorMessage.value = exception.message
                        }
                        _episodesLoading.value = false
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Exception in fetchPodcastDetails", e)
                _errorMessage.value = e.message
                _episodesLoading.value = false
            }
        }
    }

    fun refreshPodcastEpisodes(podcastId: String) {
        _episodesLoading.value = true
        viewModelScope.launch {
            try {
                // Invalidate cache for this specific podcast (refresh button clicked)
                repository.invalidatePodcastEpisodeCache(podcastId)
                repository.getPodcastDetails(podcastId).collect { result ->
                    result.onSuccess { podcastWithEpisodes ->
                        if (podcastWithEpisodes != null) {
                            _currentPodcastDetails.value = podcastWithEpisodes
                            // Load playback positions for the refreshed episodes
                            val episodeIds = podcastWithEpisodes.episodes.map { it.id }
                            val positions = playbackPositionDao.getPlaybackPositions(episodeIds)
                            _playbackPositions.value = _playbackPositions.value + positions.associateBy { it.episodeId }
                        }
                        _episodesLoading.value = false
                    }.onFailure { exception ->
                        _errorMessage.value = "Failed to refresh episodes: ${exception.message}"
                        _episodesLoading.value = false
                    }
                }
            } catch (e: Exception) {
                _errorMessage.value = "Error refreshing episodes: ${e.message}"
                _episodesLoading.value = false
            }
        }
    }

    fun reloadData() {
        loadInitialData()
    }

    private suspend fun refreshSubscribedPodcastEpisodes(): List<Podcast> {
        return try {
            // Invalidate cache for all podcasts (app init/foreground)
            repository.invalidateAllEpisodeCache()
            var subscribedPodcasts = repository.getSubscribedPodcasts().first().getOrNull() ?: emptyList()

            // Fetch all podcast details concurrently
            coroutineScope {
                subscribedPodcasts.map { podcast ->
                    async {
                        try {
                            val episodes = repository.getPodcastDetails(podcast.id).first().getOrNull()?.episodes

                            episodes?.let {
                                var index = 0
                                val lastSeenEpisode = it.find { ep -> ep.id == podcast.lastSeenEpisodeId }
                                if (lastSeenEpisode != null) {
                                    index = it.indexOf(lastSeenEpisode)
                                    podcastDao.updateNewEpisodeCount(podcast.id, index)
                                }

                                if (settingsManager.isAutoDownloadEnabled() && index > 0) {
                                    // Check WiFi requirement if enabled
                                    val shouldDownload = if (settingsManager.isWiFiOnlyDownloadsEnabledSync()) {
                                        com.calmcast.podcast.util.NetworkUtil.isConnectedToWiFi(application)
                                    } else {
                                        true
                                    }

                                    if (shouldDownload) {
                                        val newEpisodes = it.slice(0 until index)

                                        newEpisodes.forEach { episode ->
                                            val existingDownload = _downloads.value.find { dl -> dl.episode.id == episode.id }
                                            // Only auto-download if:
                                            // 1. No record exists (never attempted)
                                            // 2. Status is not DELETED (user didn't explicitly delete it)
                                            if (existingDownload == null || existingDownload.status.name != "DELETED") {
                                                if (existingDownload?.status?.name !in listOf("DOWNLOADING", "DOWNLOADED", "PAUSED")) {
                                                    downloadManager.startDownload(episode)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Exception refreshing episodes for ${podcast.title}", e)
                        }
                    }
                }.awaitAll()
            }
            // After updating newEpisodeCount in database, refetch podcasts to get fresh data
            subscribedPodcasts = repository.getSubscribedPodcasts().first().getOrNull() ?: emptyList()
            subscribedPodcasts
        } catch (e: Exception) {
            Log.e(TAG, "Error refreshing all podcast episodes", e)
            emptyList()
        }
    }

    fun playEpisodeFromPodcast(episode: Episode, restart: Boolean = false) {
        playEpisode(episode, restart, AutoplayContext.PODCAST)
    }

    fun playEpisodeFromDownloads(episode: Episode, restart: Boolean = false) {
        playEpisode(episode, restart, AutoplayContext.DOWNLOADS)
    }

    private fun playEpisode(
        episode: Episode,
        restart: Boolean = false,
        context: AutoplayContext,
        autoPlay: Boolean = true,
        showFullPlayer: Boolean = true
    ) {
        lastAutoplayContext = context

        viewModelScope.launch {
            if (_currentEpisode.value != null && _currentPosition.longValue > 0) {
                repository.savePlaybackPosition(
                    episodeId = _currentEpisode.value!!.id,
                    position = _currentPosition.longValue
                )
            }

            var episodeToPlay = episode

            val download = _downloads.value.find { it.episode.id == episode.id }
            if (download?.downloadUri != null) {
                episodeToPlay = episode.copy(audioUrl = download.downloadUri)
            } else if (episode.downloadedPath != null) {
                episodeToPlay = episode.copy(audioUrl = episode.downloadedPath)
            }

            var details = currentPodcastDetails.value
            if (details == null || details.podcast.id != episode.podcastId) {
                // Fetch podcast details if not available
                details = repository.getPodcastDetails(episode.podcastId).first().getOrNull()
                if (details != null && context == AutoplayContext.PODCAST) {
                    _currentPodcastDetails.value = details
                }
            }

            var lastPosition = 0L
            if (!restart) {
                lastPosition = repository.getPlaybackPosition(episode.id)?.position ?: 0L
                val durationInSeconds = DateTimeFormatter.parseDuration(episode.duration)
                if (durationInSeconds != null && lastPosition > 0) {
                    val durationInMilliseconds = durationInSeconds * 1000
                    if (lastPosition.toDouble() / durationInMilliseconds > 0.99) {
                        lastPosition = 0L
                    }
                }
            }

            val artworkUri = details?.podcast?.imageUrl?.toUri()
            _currentArtworkUri.value = artworkUri

            val mediaMetadata = MediaMetadata.Builder()
                .setTitle(episode.title)
                .setArtist(details?.podcast?.title)
                .setArtworkUri(artworkUri)
                .setExtras(android.os.Bundle().apply {
                    putString("episodeId", episode.id)
                    putString("podcastId", episode.podcastId)
                    putString("podcastTitle", details?.podcast?.title ?: episode.podcastTitle)
                    putString("description", episode.description)
                    putString("publishDate", episode.publishDate)
                    putLong("publishDateMillis", episode.publishDateMillis)
                    putString("duration", episode.duration)
                    putString("audioUrl", episode.audioUrl)
                    putString("downloadedPath", episode.downloadedPath)
                })
                .build()

            val mediaItem = MediaItem.Builder()
                .setUri(episodeToPlay.audioUrl)
                .setMediaId(episode.id)
                .setMediaMetadata(mediaMetadata)
                .build()

            mediaController?.setMediaItem(mediaItem, lastPosition)
            mediaController?.prepare()

            if (autoPlay) {
                mediaController?.play()
                if (settingsManager.isSleepTimerEnabledSync() && settingsManager.getSleepTimerMinutesSync() > 0) {
                    startSleepTimer()
                }
            } else {
                mediaController?.pause()
            }

            _currentEpisode.value = episodeToPlay
            _showFullPlayer.value = showFullPlayer
            persistSnapshot()
        }
    }

    fun togglePlayPause() {
        if (_isPlaying.value) {
            mediaController?.pause()
        } else {
            mediaController?.play()
        }
        if (!_isPlaying.value && _currentEpisode.value != null && _currentPosition.longValue > 0) {
            viewModelScope.launch {
                repository.savePlaybackPosition(
                    episodeId = _currentEpisode.value!!.id,
                    position = _currentPosition.longValue
                )
                persistSnapshot()
            }
        }
    }

    fun seekForward() {
        val newPosition = (mediaController?.currentPosition ?: 0L) + (_skipSeconds.intValue * 1000L)
        mediaController?.seekTo(newPosition)
        saveCurrentPosition()
    }

    fun seekBackward() {
        val newPosition = (mediaController?.currentPosition ?: 0L) - (_skipSeconds.intValue * 1000L)
        mediaController?.seekTo(newPosition)
        saveCurrentPosition()
    }

    private fun saveCurrentPosition() {
        if (_currentEpisode.value != null && _currentPosition.longValue > 0) {
            viewModelScope.launch {
                repository.savePlaybackPosition(
                    episodeId = _currentEpisode.value!!.id,
                    position = _currentPosition.longValue
                )
                persistSnapshot()
            }
        }
    }

    fun seekTo(positionMs: Long) {
        mediaController?.seekTo(positionMs)
        saveCurrentPosition()
    }

    fun showFullPlayer() {
        _showFullPlayer.value = true
    }

    fun minimizePlayer() {
        _showFullPlayer.value = false
    }

    fun downloadEpisode(episode: Episode) {
        downloadManager.startDownload(episode)
    }

    fun pauseDownload(episodeId: String) {
        downloadManager.pauseDownload(episodeId)
    }

    fun cancelDownload(episodeId: String) {
        downloadManager.cancelDownload(episodeId)
    }

    fun resumeDownload(episodeId: String) {
        downloadManager.resumeDownload(episodeId)
    }

    fun deleteEpisode(episode: Episode) {
        downloadManager.deleteDownload(episode)
    }

    fun clearPlaybackError() {
        _playbackError.value = null
    }

    fun clearPodcastDetails() {
        _currentPodcastDetails.value = null
        _detailError.value = null
    }

    fun setPictureInPictureEnabled(enabled: Boolean) {
        settingsManager.setPictureInPictureEnabled(enabled)
    }

    fun setAutoDownloadEnabled(enabled: Boolean) {
        settingsManager.setAutoDownloadEnabled(enabled)
    }

    fun setSkipSeconds(seconds: Int) {
        settingsManager.setSkipSeconds(seconds)
    }

    fun setKeepScreenOnEnabled(enabled: Boolean) {
        settingsManager.setKeepScreenOnEnabled(enabled)
    }

    fun setRemoveHorizontalDividers(enabled: Boolean) {
        settingsManager.setRemoveHorizontalDividers(enabled)
    }

    fun setSleepTimerEnabled(enabled: Boolean) {
        settingsManager.setSleepTimerEnabled(enabled)
    }

    fun setSleepTimerMinutes(minutes: Int) {
        settingsManager.setSleepTimerMinutes(minutes)
        _sleepTimerMinutes.intValue = minutes
    }

    fun setDownloadLocation(location: DownloadLocation) {
        settingsManager.setDownloadLocation(location)
        _downloadLocation.value = location
    }

    fun setPlaybackSpeed(speed: Float) {
        settingsManager.setPlaybackSpeed(speed)
        _playbackSpeed.value = speed
        applyPlaybackSpeed(speed)
    }

    fun cyclePlaybackSpeed() {
        val speeds = SettingsManager.PLAYBACK_SPEEDS
        val currentIndex = speeds.indexOf(_playbackSpeed.value)
        val nextIndex = if (currentIndex >= 0 && currentIndex < speeds.size - 1) currentIndex + 1 else 0
        val nextSpeed = speeds[nextIndex]
        setPlaybackSpeed(nextSpeed)
    }

    private fun applyPlaybackSpeed(speed: Float) {
        if (mediaController != null) {
            val params = PlaybackParameters(speed)
            mediaController?.setPlaybackParameters(params)
        }
    }

    fun startSleepTimer() {
        if (_sleepTimerMinutes.intValue <= 0) return

        _isSleepTimerActive.value = true
        settingsManager.setSleepTimerActive(true)
        _sleepTimerRemainingSeconds.longValue = (_sleepTimerMinutes.intValue * 60).toLong()

        sleepTimerJob?.cancel()
        sleepTimerJob = viewModelScope.launch {
            while (_sleepTimerRemainingSeconds.longValue > 0) {
                delay(1000)
                _sleepTimerRemainingSeconds.longValue -= 1
            }

            if (_sleepTimerRemainingSeconds.longValue <= 0) {
                mediaController?.pause()
                _isSleepTimerActive.value = false
                settingsManager.setSleepTimerActive(false)
                _sleepTimerRemainingSeconds.longValue = 0L
            }
        }
    }

    fun stopSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        _isSleepTimerActive.value = false
        settingsManager.setSleepTimerActive(false)
        _sleepTimerRemainingSeconds.longValue = 0L
    }

    fun setAutoPlayEpisodeEnabled(enabled: Boolean) {
        settingsManager.setAutoPlayNextEpisodeEnabled(enabled)
    }

    fun setWiFiOnlyDownloadsEnabled(enabled: Boolean) {
        settingsManager.setWiFiOnlyDownloadsEnabled(enabled)
    }


    fun signInToPocketCasts(email: String, password: String) {
        if (_isPocketCastsBusy.value) return
        _isPocketCastsBusy.value = true
        _pocketCastsStatus.value = "Signing in…"
        viewModelScope.launch {
            val result = pocketCasts.signIn(email, password)
            _isPocketCastsBusy.value = false
            result.onSuccess {
                _pocketCastsEmail.value = pocketCasts.email
                syncPocketCasts()
            }.onFailure { e ->
                Log.w(TAG, "Pocket Casts sign-in failed", e)
                _pocketCastsStatus.value = e.message ?: "Could not sign in"
            }
        }
    }

    fun signOutOfPocketCasts() {
        viewModelScope.launch { pocketCasts.signOut() }
        _pocketCastsEmail.value = null
        _pocketCastsLastSyncAt.longValue = 0L
        _pocketCastsStatus.value = null
    }

    fun syncPocketCasts() {
        if (_isPocketCastsBusy.value || !pocketCasts.isSignedIn) return
        _isPocketCastsBusy.value = true
        _pocketCastsStatus.value = "Syncing…"
        viewModelScope.launch {
            // If something is playing, save where it is so the sync sees the latest position.
            // A paused or restored episode is left alone: re-saving it would stamp it as a new
            // local change and overwrite newer progress from Pocket Casts.
            val current = _currentEpisode.value
            if (current != null && _isPlaying.value) {
                val position = mediaController?.currentPosition ?: _currentPosition.longValue
                if (position > 0) repository.savePlaybackPosition(current.id, position)
            }
            val result = pocketCasts.sync { progress ->
                viewModelScope.launch { _pocketCastsStatus.value = progress }
            }
            _isPocketCastsBusy.value = false
            result.onSuccess { summary ->
                _pocketCastsStatus.value = summary.describe()
                _pocketCastsLastSyncAt.longValue = pocketCasts.lastSyncAt
                _subscriptions.value = subscriptionManager.getSubscriptions().sortedBy { it.title }
                val episodeIds = _currentPodcastDetails.value?.episodes?.map { it.id }.orEmpty()
                if (episodeIds.isNotEmpty()) {
                    val positions = playbackPositionDao.getPlaybackPositions(episodeIds)
                    _playbackPositions.value = _playbackPositions.value + positions.associateBy { it.episodeId }
                }
                applySyncedPositionToPausedEpisode()
            }.onFailure { e ->
                Log.w(TAG, "Pocket Casts sync failed", e)
                _pocketCastsStatus.value = e.message ?: "Sync failed"
                if (!pocketCasts.isSignedIn) _pocketCastsEmail.value = null
            }
        }
    }

    /**
     * Marks an episode played or unplayed, here and in Pocket Casts. Unplayed also starts it
     * over from the beginning.
     */
    fun setEpisodePlayed(episode: Episode, played: Boolean) {
        // Read before suspending: when playback has just ended the player moves on right after.
        val durationMs = episodeDurationMs(episode)
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            episodeStateDao.insertIfMissing(EpisodeState(episode.id))
            // Unplayed: reset the position before flagging, so an interruption can't leave an
            // unplayed episode that still resumes part-way.
            if (!played) {
                // If it's loaded in the player, move the player back too, or the next position
                // save would put the old position back.
                if (_currentEpisode.value?.id == episode.id) {
                    mediaController?.seekTo(0L)
                    _currentPosition.longValue = 0L
                }
                repository.savePlaybackPosition(episode.id, 0L)
                _playbackPositions.value = _playbackPositions.value + (episode.id to PlaybackPosition(episode.id, 0L, now))
                if (_currentEpisode.value?.id == episode.id) persistSnapshot()
            }
            episodeStateDao.setPlayedLocally(episode.id, played, now)
            pocketCasts.pushEpisodeState(episode.id, durationMs)
        }
    }

    /** Archives or unarchives an episode, here and in Pocket Casts. */
    fun setEpisodeArchived(episode: Episode, archived: Boolean) {
        val durationMs = episodeDurationMs(episode)
        viewModelScope.launch {
            episodeStateDao.insertIfMissing(EpisodeState(episode.id))
            episodeStateDao.setArchivedLocally(episode.id, archived, System.currentTimeMillis())
            pocketCasts.pushEpisodeState(episode.id, durationMs)
        }
    }

    private fun episodeDurationMs(episode: Episode): Long {
        val playerDuration = if (_currentEpisode.value?.id == episode.id) {
            (mediaController?.duration ?: 0L).takeIf { it > 0 } ?: _duration.longValue
        } else 0L
        return playerDuration.takeIf { it > 0 }
            ?: ((com.calmcast.podcast.utils.DateTimeFormatter.parseDuration(episode.duration) ?: 0L) * 1000)
    }

    private fun observeEpisodeStates() {
        episodeStateDao.observeMarked()
            .onEach { states -> _episodeStates.value = states.associateBy { it.episodeId } }
            .launchIn(viewModelScope)
    }

    private fun pushCurrentPositionToPocketCasts(completed: Boolean) {
        if (!pocketCasts.isSignedIn) return
        val episode = _currentEpisode.value ?: return
        val position = mediaController?.currentPosition ?: _currentPosition.longValue
        val duration = (mediaController?.duration ?: 0L).takeIf { it > 0 } ?: _duration.longValue
        if (!completed && position <= 0) return
        viewModelScope.launch {
            if (!completed) {
                // Re-save only if the position moved, so an unchanged position keeps its timestamp.
                val saved = repository.getPlaybackPosition(episode.id)?.position
                if (saved == null || kotlin.math.abs(saved - position) >= 1_000L) {
                    repository.savePlaybackPosition(episode.id, position)
                }
            }
            pocketCasts.pushPosition(episode.id, position, duration, completed)
        }
    }

    /**
     * If the loaded episode is paused and sync brought a different position from Pocket Casts,
     * move the player there so resuming continues from the synced point.
     */
    private suspend fun applySyncedPositionToPausedEpisode() {
        val episode = _currentEpisode.value ?: return
        if (_isPlaying.value) return
        val synced = repository.getPlaybackPosition(episode.id)?.position ?: return
        val current = mediaController?.currentPosition ?: _currentPosition.longValue
        if (kotlin.math.abs(synced - current) < 5_000L) return
        val duration = (mediaController?.duration ?: 0L).takeIf { it > 0 } ?: _duration.longValue
        // Finished elsewhere: start from the top, as playEpisode() does for >99% positions.
        val target = if (duration > 0 && synced.toDouble() / duration > 0.99) 0L else synced
        mediaController?.seekTo(target)
        _currentPosition.longValue = target
        persistSnapshot()
    }

    private fun registerPlaybackServiceErrorCallback() {
        PlaybackService.setErrorCallback { error ->
            val message = when (error.errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> {
                    _playbackError.value = PlaybackError.NetworkError("No internet connection")
                    null
                }
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "Server returned an error. Try again later."
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FAILED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED -> "Unsupported or corrupted audio file."
                else -> "Playback error occurred."
            }
            if (message != null) {
                _playbackError.value = PlaybackError.GeneralError(message)
            }
            _isPlaying.value = false
            _isBuffering.value = false
        }
    }

    override fun onCleared() {
        super.onCleared()
        mediaController?.removeListener(playerListener)
        PlaybackService.setErrorCallback(null)
        sleepTimerJob?.cancel()
        viewModelScope.launch {
            if (_currentEpisode.value != null && _currentPosition.longValue > 0) {
                repository.savePlaybackPosition(
                    episodeId = _currentEpisode.value!!.id,
                    position = _currentPosition.longValue
                )
                persistSnapshot()
            }
        }
        controllerFuture?.let {
            MediaController.releaseFuture(it)
        }
        positionUpdateJob?.cancel()
    }
}