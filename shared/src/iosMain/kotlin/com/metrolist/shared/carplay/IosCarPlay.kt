package com.metrolist.shared.carplay

import com.metrolist.shared.crash.IosCrashRecovery
import com.metrolist.shared.db.entities.toSongItem
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.albums
import com.metrolist.shared.generated.resources.artists
import com.metrolist.shared.generated.resources.downloaded
import com.metrolist.shared.generated.resources.error_occurred
import com.metrolist.shared.generated.resources.forgotten_favorites
import com.metrolist.shared.generated.resources.home
import com.metrolist.shared.generated.resources.keep_listening
import com.metrolist.shared.generated.resources.library
import com.metrolist.shared.generated.resources.liked_songs
import com.metrolist.shared.generated.resources.loading
import com.metrolist.shared.generated.resources.new_releases
import com.metrolist.shared.generated.resources.nothing_to_show
import com.metrolist.shared.generated.resources.play
import com.metrolist.shared.generated.resources.playlists
import com.metrolist.shared.generated.resources.quick_picks
import com.metrolist.shared.generated.resources.recap_playlists
import com.metrolist.shared.generated.resources.recently_played
import com.metrolist.shared.generated.resources.shuffle
import com.metrolist.shared.generated.resources.similar_to
import com.metrolist.shared.generated.resources.songs
import com.metrolist.shared.generated.resources.speed_dial
import com.metrolist.shared.generated.resources.up_next
import com.metrolist.shared.iosSystemContentLocale
import com.metrolist.shared.model.AlbumItem
import com.metrolist.shared.model.ArtistItem
import com.metrolist.shared.model.EpisodeItem
import com.metrolist.shared.model.PlaylistItem
import com.metrolist.shared.model.RepeatMode
import com.metrolist.shared.model.SearchFilter
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.YTItem
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.model.toSongItem
import com.metrolist.shared.playback.IosPlaybackSession
import com.metrolist.shared.playback.IosPlaybackSessions
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.GlobalYouTube
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.state.SongMetadataState
import com.metrolist.shared.utils.Logger
import com.metrolist.shared.viewmodels.HomeViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString
import org.koin.mp.KoinPlatform
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val HOME_ROW_ITEMS = 12
private const val LIBRARY_LIMIT = 200
private const val RECENTS_LIMIT = 60
private const val QUEUE_WINDOW = 50

enum class CarPlaySectionStyle { CARDS, ROW, LIST }

enum class CarPlayItemKind { SONG, ALBUM, PLAYLIST, ARTIST, LIKED, DOWNLOADED }

/** What a Siri request asked to play. */
enum class CarPlayVoiceKind { UNKNOWN, SONG, ALBUM, ARTIST, PLAYLIST }

class CarPlayItem(
    val key: String,
    val kind: CarPlayItemKind,
    val title: String,
    val subtitle: String?,
    val artworkUrl: String?,
    val isExplicit: Boolean,
    val songId: String? = null,
)

class CarPlaySection(
    val key: String,
    val title: String,
    val style: CarPlaySectionStyle,
    val items: List<CarPlayItem>,
)

class CarPlayCollection(
    val key: String,
    val title: String,
    val subtitle: String?,
    val artworkUrl: String?,
    val songs: List<CarPlayItem>,
)

class CarPlayNowPlaying(
    val songId: String?,
    val isPlaying: Boolean,
    val isShuffled: Boolean,
    val repeatMode: Int,
    val isLiked: Boolean,
    val queueSize: Int,
)

class CarPlayQueue(
    val title: String?,
    val items: List<CarPlayItem>,
    val currentIndex: Int,
    val firstIndex: Int,
)

class CarPlayLabels(
    val home: String,
    val recents: String,
    val library: String,
    val likedSongs: String,
    val downloaded: String,
    val playlists: String,
    val albums: String,
    val artists: String,
    val songs: String,
    val play: String,
    val shuffle: String,
    val upNext: String,
    val loading: String,
    val empty: String,
    val error: String,
)

// Feeds the native CarPlay templates in iosApp/CarPlay from the same playback session and data as the phone UI.
object IosCarPlay {
    private var scope: CoroutineScope? = null
    private var homeViewModel: HomeViewModel? = null
    private var homeJob: Job? = null
    private val items = mutableMapOf<String, YTItem>()
    private val queues = mutableMapOf<String, List<SongItem>>()
    private val collectionTitles = mutableMapOf<String, String>()
    private var labels: CarPlayLabels? = null

    // Siri requests arrive whether or not CarPlay is connected.
    private val voiceScope = MainScope()

    val isAvailable: Boolean
        get() = KoinPlatform.getKoinOrNull() != null && !IosCrashRecovery.hasPendingReport

    @OptIn(ExperimentalCoroutinesApi::class)
    fun connect(
        onLabels: (CarPlayLabels) -> Unit,
        onHome: (List<CarPlaySection>, Boolean) -> Unit,
        onNowPlaying: (CarPlayNowPlaying) -> Unit,
    ) {
        disconnect()
        IosPlaybackSessions.setCarPlayConnected(true)
        val job = SupervisorJob()
        val carScope = CoroutineScope(Dispatchers.Main + job)
        scope = carScope
        carScope.launch {
            val loaded = loadLabels()
            labels = loaded
            onLabels(loaded)
        }
        carScope.launch {
            IosPlaybackSessions.session
                .filterNotNull()
                .flatMapLatest { session ->
                    combine(session.controller.state, SongLikeState.likedSongIds) { state, liked ->
                        val song = state.currentSong
                        CarPlayNowPlaying(
                            songId = song?.id,
                            isPlaying = state.isPlaying,
                            isShuffled = state.isShuffled,
                            repeatMode = state.repeatMode.ordinal,
                            isLiked = song?.id in liked,
                            queueSize = state.queue.size,
                        )
                    }
                }.distinctUntilChanged { old, new ->
                    old.songId == new.songId && old.isPlaying == new.isPlaying && old.isShuffled == new.isShuffled &&
                        old.repeatMode == new.repeatMode && old.isLiked == new.isLiked && old.queueSize == new.queueSize
                }.collect(onNowPlaying)
        }
        carScope.launch {
            IosPlaybackSessions.session.collect { session ->
                if (session == null) {
                    homeJob?.cancel()
                    homeViewModel = null
                } else if (homeViewModel == null) {
                    startHome(session, carScope, job, onHome)
                }
            }
        }
        IosPlaybackSessions.obtain()
    }

    // Strings for the unavailable screen, which has no playback session.
    fun loadLabels(callback: (CarPlayLabels) -> Unit) {
        MainScope().launch { callback(labels ?: loadLabels().also { labels = it }) }
    }

    fun disconnect() {
        scope?.coroutineContext?.get(Job)?.cancel()
        scope = null
        homeViewModel = null
        IosPlaybackSessions.setCarPlayConnected(false)
    }

    fun refreshHome() {
        homeViewModel?.refresh {}
    }

    fun loadRecents(callback: (List<CarPlayItem>) -> Unit) =
        launchLoad(callback, emptyList()) { session ->
            val songs =
                session.database
                    .dao()
                    .recentlyPlayedSongs(RECENTS_LIMIT)
                    .first()
                    .map { it.toSongItem() }
            queues[recentsQueueKey] = songs
            songs.map { song(it) }
        }

    fun loadLibrary(callback: (List<CarPlayItem>) -> Unit) =
        launchLoad(callback, emptyList()) { session ->
            val dao = session.database.dao()
            buildList {
                addAll(
                    dao
                        .playlistsByUpdatedDateAsc()
                        .first()
                        .asReversed()
                        .take(LIBRARY_LIMIT)
                        .map { playlist ->
                            val item =
                                PlaylistItem(
                                    id = playlist.id,
                                    title = playlist.title,
                                    thumbnail = playlist.thumbnailUrl,
                                    isLocal = true,
                                    songCount = playlist.songCount.toString(),
                                )
                            register(LOCAL_PLAYLIST_PREFIX + playlist.id, item)
                            CarPlayItem(
                                LOCAL_PLAYLIST_PREFIX + playlist.id,
                                CarPlayItemKind.PLAYLIST,
                                item.title,
                                null,
                                artwork(item.thumbnail),
                                false,
                            )
                        },
                )
            }
        }

    fun loadAlbums(callback: (List<CarPlayItem>) -> Unit) =
        launchLoad(callback, emptyList()) { session ->
            session.database
                .dao()
                .albumsByCreateDateAsc()
                .first()
                .asReversed()
                .take(LIBRARY_LIMIT)
                .map { album ->
                    collection(
                        AlbumItem(
                            id = album.id,
                            title = album.title,
                            thumbnail = album.thumbnailUrl,
                            artists = emptyList(),
                            year = album.album.year?.toString(),
                        ),
                        subtitle = album.artists.joinToString { it.name }.ifBlank { null },
                    )
                }
        }

    fun loadArtists(callback: (List<CarPlayItem>) -> Unit) =
        launchLoad(callback, emptyList()) { session ->
            session.database
                .dao()
                .artistsByNameAsc(includeBookmarked = true)
                .first()
                .take(LIBRARY_LIMIT)
                .map { artist -> collection(ArtistItem(id = artist.id, title = artist.title, thumbnail = artist.thumbnailUrl)) }
        }

    fun likedSongsItem(): CarPlayItem {
        val liked = SongLikeState.likedSongs.value
        return CarPlayItem(
            LIKED_KEY,
            CarPlayItemKind.LIKED,
            labels?.likedSongs.orEmpty(),
            liked.size.toString(),
            artwork(liked.firstOrNull()?.thumbnail),
            false,
        )
    }

    fun downloadedItem(): CarPlayItem =
        CarPlayItem(DOWNLOADED_KEY, CarPlayItemKind.DOWNLOADED, labels?.downloaded.orEmpty(), null, null, false)

    fun openCollection(
        key: String,
        callback: (CarPlayCollection?) -> Unit,
    ) = launchLoad(callback, null) { session ->
        val songs = collectionSongs(session, key) ?: return@launchLoad null
        queues[key] = songs
        val item = items[key]
        val title =
            when (key) {
                LIKED_KEY -> labels?.likedSongs.orEmpty()
                DOWNLOADED_KEY -> labels?.downloaded.orEmpty()
                else -> item?.title ?: collectionTitles[key].orEmpty()
            }
        CarPlayCollection(
            key = key,
            title = title,
            subtitle = item?.let(::subtitle),
            artworkUrl = artwork(item?.thumbnail ?: songs.firstOrNull()?.thumbnail),
            songs = songs.map { song(it) },
        )
    }

    // Plays a song within the list it was picked from, so skipping continues through that list.
    fun playSong(
        key: String,
        queueKey: String?,
    ) {
        val session = IosPlaybackSessions.session.value ?: return
        val song = items[key] as? SongItem ?: return
        val queue = queueKey?.let(queues::get)?.takeIf { list -> list.any { it.id == song.id } }
        if (queue == null) {
            session.controller.play(song)
        } else {
            session.controller.playQueue(queue, queue.indexOfFirst { it.id == song.id }, collectionTitles[queueKey])
        }
    }

    fun playCollection(
        key: String,
        shuffle: Boolean,
    ) {
        val session = IosPlaybackSessions.session.value ?: return
        val loaded = queues[key]
        if (loaded != null) {
            startQueue(session, loaded, shuffle, collectionTitles[key])
            return
        }
        scope?.launch {
            val songs = runLoad(session) { collectionSongs(session, key) }.orEmpty()
            queues[key] = songs
            startQueue(session, songs, shuffle, items[key]?.title)
        }
    }

    fun queue(): CarPlayQueue? {
        val session = IosPlaybackSessions.session.value ?: return null
        val state = session.controller.state.value
        val first = (state.currentQueueIndex - 1).coerceAtLeast(0)
        val window = state.queue.drop(first).take(QUEUE_WINDOW)
        return CarPlayQueue(
            title = state.queueTitle,
            items = window.map { song(it) },
            currentIndex = state.currentQueueIndex,
            firstIndex = first,
        )
    }

    fun playQueueIndex(index: Int) {
        IosPlaybackSessions.session.value
            ?.controller
            ?.playQueueIndex(index)
    }

    // Repeat as 0 off, 1 all, 2 one, matching RepeatMode.
    fun setRepeatMode(mode: Int) {
        val controller = IosPlaybackSessions.session.value?.controller ?: return
        val target = RepeatMode.entries.getOrNull(mode) ?: return
        repeat(RepeatMode.entries.size) {
            if (controller.currentRepeatMode == target) return
            controller.toggleRepeat()
        }
    }

    fun setShuffle(enabled: Boolean) {
        val controller = IosPlaybackSessions.session.value?.controller ?: return
        if (controller.currentShuffle != enabled) controller.toggleShuffle()
    }

    fun toggleLike() {
        val song =
            IosPlaybackSessions.session.value
                ?.controller
                ?.state
                ?.value
                ?.currentSong ?: return
        SongLikeState.toggleLike(song)
    }

    /**
     * Plays the best YouTube Music match for a Siri request; an empty query resumes playback.
     * Calls back with false when nothing could be played.
     */
    fun playVoiceRequest(
        query: String,
        kind: CarPlayVoiceKind,
        shuffle: Boolean,
        callback: (Boolean) -> Unit,
    ) {
        voiceScope.launch {
            val session = IosPlaybackSessions.session.value ?: IosPlaybackSessions.obtain()
            if (query.isBlank()) {
                if (session.controller.state.value.currentSong == null) return@launch callback(false)
                if (!session.controller.state.value.isPlaying) session.controller.togglePlayPause()
                return@launch callback(true)
            }
            val match = runLoad(session) { voiceMatch(query, kind) }
            val played =
                when (match) {
                    is SongItem -> {
                        session.controller.play(match)
                        true
                    }

                    is AlbumItem, is PlaylistItem, is ArtistItem -> {
                        val key = collection(match).key
                        val songs = runLoad(session) { collectionSongs(session, key) }.orEmpty()
                        queues[key] = songs
                        startQueue(session, songs, shuffle || match is ArtistItem, match.title)
                        songs.isNotEmpty()
                    }

                    else -> {
                        false
                    }
                }
            Logger.i("CarPlay", "Siri request ${kind.name.lowercase()} played=$played")
            callback(played)
        }
    }

    private suspend fun voiceMatch(
        query: String,
        kind: CarPlayVoiceKind,
    ): YTItem? {
        val repository = GlobalYouTubeRepository.instance
        val filter =
            when (kind) {
                CarPlayVoiceKind.UNKNOWN -> null
                CarPlayVoiceKind.SONG -> SearchFilter.SONG
                CarPlayVoiceKind.ALBUM -> SearchFilter.ALBUM
                CarPlayVoiceKind.ARTIST -> SearchFilter.ARTIST
                CarPlayVoiceKind.PLAYLIST -> SearchFilter.FEATURED_PLAYLIST
            }
        val results = if (filter == null) repository.search(query) else repository.searchFiltered(query, filter).items
        return results.firstNotNullOfOrNull(::playable)?.takeUnless { it is SongItem && it.isUnavailable }
    }

    fun startRadio() {
        val controller = IosPlaybackSessions.session.value?.controller ?: return
        controller.state.value.currentSong
            ?.let(controller::startRadio)
    }

    @OptIn(FlowPreview::class)
    private suspend fun startHome(
        session: IosPlaybackSession,
        carScope: CoroutineScope,
        job: Job,
        onHome: (List<CarPlaySection>, Boolean) -> Unit,
    ) {
        val text = labels ?: loadLabels().also { labels = it }
        val (systemLanguage, systemCountry) = iosSystemContentLocale()
        GlobalYouTube.applyContentRegion(
            contentCountry = Settings.shared.contentCountry,
            contentLanguage = Settings.shared.contentLanguage,
            systemCountry = systemCountry,
            systemLanguage = systemLanguage,
        )
        val homeScope = CoroutineScope(carScope.coroutineContext + SupervisorJob(job))
        homeJob = homeScope.coroutineContext[Job]
        val viewModel = HomeViewModel(session.database, homeScope, likedSongsName = text.likedSongs)
        homeViewModel = viewModel
        homeScope.launch {
            viewModel.uiState
                .debounce(250.milliseconds)
                .map { state -> buildHome(state) to state.showLoadingPlaceholder }
                .collect { (sections, loading) -> onHome(sections, loading) }
        }
    }

    private suspend fun buildHome(state: HomeViewModel.HomeUiState): List<CarPlaySection> =
        buildList {
            songSection("quick_picks", getString(Res.string.quick_picks), state.quickPicks, CarPlaySectionStyle.ROW)?.let(::add)
            itemSection("speed_dial", getString(Res.string.speed_dial), state.speedDialItems, CarPlaySectionStyle.CARDS)?.let(::add)
            songSection("keep_listening", getString(Res.string.keep_listening), state.keepListening, CarPlaySectionStyle.ROW)?.let(::add)
            state.data.orEmpty().forEachIndexed { index, section ->
                val style = if (section.items.all { it is SongItem }) CarPlaySectionStyle.ROW else CarPlaySectionStyle.CARDS
                itemSection("data:$index", section.title, section.items, style)?.let(::add)
            }
            itemSection("new_releases", getString(Res.string.new_releases), state.newReleases, CarPlaySectionStyle.CARDS)?.let(::add)
            songSection(
                "forgotten_favorites",
                getString(Res.string.forgotten_favorites),
                state.forgottenFavorites,
                CarPlaySectionStyle.ROW,
            )?.let(::add)
            itemSection("recap", getString(Res.string.recap_playlists), state.recapPlaylists, CarPlaySectionStyle.CARDS)?.let(::add)
            state.similarRecommendations.forEachIndexed { index, recommendation ->
                itemSection(
                    "similar:$index",
                    "${getString(Res.string.similar_to)} ${recommendation.artist.title}",
                    recommendation.items,
                    CarPlaySectionStyle.CARDS,
                )?.let(::add)
            }
            state.sections.forEachIndexed { index, section ->
                itemSection("sections:$index", section.title, section.items, CarPlaySectionStyle.CARDS)?.let(::add)
            }
        }

    private fun songSection(
        key: String,
        title: String,
        songs: List<SongItem>,
        style: CarPlaySectionStyle,
    ): CarPlaySection? = itemSection(key, title, songs, style)

    private fun itemSection(
        key: String,
        title: String,
        source: List<YTItem>,
        style: CarPlaySectionStyle,
    ): CarPlaySection? {
        val playable = source.mapNotNull(::playable).filterNot { it is SongItem && (it.isUnavailable || it.isPodcast) }
        if (playable.isEmpty() || title.isBlank()) return null
        val queueKey = HOME_QUEUE_PREFIX + key
        queues[queueKey] = playable.filterIsInstance<SongItem>()
        collectionTitles[queueKey] = title
        return CarPlaySection(
            queueKey,
            title,
            style,
            playable.take(HOME_ROW_ITEMS).map { item ->
                if (item is SongItem) song(item) else collection(item)
            },
        )
    }

    private fun playable(item: YTItem): YTItem? =
        when (item) {
            is SongItem, is AlbumItem, is PlaylistItem, is ArtistItem -> item
            is EpisodeItem -> item.toSongItem()
            else -> null
        }

    private fun song(item: SongItem): CarPlayItem {
        val shown = SongMetadataState.apply(item)
        val key = SONG_PREFIX + item.id
        items[key] = item
        return CarPlayItem(
            key,
            CarPlayItemKind.SONG,
            shown.title,
            shown.artists.joinToString { it.name }.ifBlank { null },
            artwork(shown.thumbnail),
            shown.isExplicit,
            songId = item.id,
        )
    }

    private fun collection(
        item: YTItem,
        subtitle: String? = subtitle(item),
    ): CarPlayItem {
        val (prefix, kind) =
            when (item) {
                is AlbumItem -> ALBUM_PREFIX to CarPlayItemKind.ALBUM
                is ArtistItem -> ARTIST_PREFIX to CarPlayItemKind.ARTIST
                else -> PLAYLIST_PREFIX to CarPlayItemKind.PLAYLIST
            }
        val key = prefix + item.id
        register(key, item)
        return CarPlayItem(key, kind, item.title, subtitle, artwork(item.thumbnail), (item as? AlbumItem)?.isExplicit == true)
    }

    private fun register(
        key: String,
        item: YTItem,
    ) {
        items[key] = item
        collectionTitles[key] = item.title
    }

    private fun subtitle(item: YTItem): String? =
        when (item) {
            is SongItem -> item.artists.joinToString { it.name }
            is AlbumItem -> listOfNotNull(item.artists.joinToString { it.name }.ifBlank { null }, item.year).joinToString(" · ")
            is PlaylistItem -> item.author ?: item.subtitle
            else -> null
        }?.ifBlank { null }

    private suspend fun collectionSongs(
        session: IosPlaybackSession,
        key: String,
    ): List<SongItem>? {
        val dao = session.database.dao()
        val repository = GlobalYouTubeRepository.instance
        val songs =
            when {
                key == LIKED_KEY -> {
                    SongLikeState.likedSongs.value
                }

                key == DOWNLOADED_KEY -> {
                    dao
                        .downloadedSongsByCreateDateAsc()
                        .first()
                        .asReversed()
                        .map { it.toSongItem() }
                }

                key.startsWith(LOCAL_PLAYLIST_PREFIX) -> {
                    dao.playlistSongs(key.removePrefix(LOCAL_PLAYLIST_PREFIX)).first().map { it.song.toSongItem() }
                }

                key.startsWith(ALBUM_PREFIX) -> {
                    val id = key.removePrefix(ALBUM_PREFIX)
                    dao.albumSongs(id).first().map { it.toSongItem() }.ifEmpty {
                        repository.getAlbumPlaybackPage(id)?.songs.orEmpty()
                    }
                }

                key.startsWith(PLAYLIST_PREFIX) -> {
                    repository.getPlaylistPlaybackPage(key.removePrefix(PLAYLIST_PREFIX)).songs
                }

                key.startsWith(ARTIST_PREFIX) -> {
                    val id = key.removePrefix(ARTIST_PREFIX)
                    dao.artistSongsByNameAsc(id).first().map { it.toSongItem() }.ifEmpty {
                        withTimeoutOrNull(20.seconds) { repository.getArtistSongs(id) }.orEmpty()
                    }
                }

                else -> {
                    return null
                }
            }
        return songs.filterNot { it.isUnavailable }
    }

    private fun startQueue(
        session: IosPlaybackSession,
        songs: List<SongItem>,
        shuffle: Boolean,
        title: String?,
    ) {
        if (songs.isEmpty()) return
        if (shuffle) session.controller.shuffleQueue(songs, title) else session.controller.playQueue(songs, 0, title)
    }

    private fun <T> launchLoad(
        callback: (T) -> Unit,
        fallback: T,
        load: suspend (IosPlaybackSession) -> T,
    ) {
        val carScope = scope ?: return callback(fallback)
        carScope.launch {
            val session = IosPlaybackSessions.session.value ?: IosPlaybackSessions.obtain()
            callback(runLoad(session) { load(session) } ?: fallback)
        }
    }

    private suspend fun <T> runLoad(
        session: IosPlaybackSession,
        load: suspend (IosPlaybackSession) -> T,
    ): T? =
        try {
            load(session)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Logger.w("CarPlay", "Load failed: ${error::class.simpleName}")
            null
        }

    private suspend fun loadLabels(): CarPlayLabels =
        CarPlayLabels(
            home = getString(Res.string.home),
            recents = getString(Res.string.recently_played),
            library = getString(Res.string.library),
            likedSongs = getString(Res.string.liked_songs),
            downloaded = getString(Res.string.downloaded),
            playlists = getString(Res.string.playlists),
            albums = getString(Res.string.albums),
            artists = getString(Res.string.artists),
            songs = getString(Res.string.songs),
            play = getString(Res.string.play),
            shuffle = getString(Res.string.shuffle),
            upNext = getString(Res.string.up_next),
            loading = getString(Res.string.loading),
            empty = getString(Res.string.nothing_to_show),
            error = getString(Res.string.error_occurred),
        )

    private const val SONG_PREFIX = "song:"
    private const val ALBUM_PREFIX = "album:"
    private const val PLAYLIST_PREFIX = "playlist:"
    private const val LOCAL_PLAYLIST_PREFIX = "local-playlist:"
    private const val ARTIST_PREFIX = "artist:"
    private const val HOME_QUEUE_PREFIX = "home:"
    private const val LIKED_KEY = "liked"
    private const val DOWNLOADED_KEY = "downloaded"

    val recentsQueueKey = "recents"
}

// YouTube artwork URLs carry their size; ask for one sharp enough for car displays.
private val sizedArtwork = Regex("=w\\d+-h\\d+[^/]*$")

private fun artwork(url: String?): String? {
    val value = url?.takeIf(String::isNotBlank) ?: return null
    return if (sizedArtwork.containsMatchIn(value)) value.replace(sizedArtwork, "=w544-h544-l90-rj") else value
}
