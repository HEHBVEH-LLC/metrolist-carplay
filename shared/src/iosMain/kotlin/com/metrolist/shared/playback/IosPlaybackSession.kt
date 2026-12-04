package com.metrolist.shared.playback

import com.metrolist.shared.configureIosImageLoader
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.playlist.PendingPlaylistAdds
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.state.SongMetadataState
import com.metrolist.shared.storage.IosAudioDownloadManager
import com.metrolist.shared.widget.IosNowPlayingWidget
import com.metrolist.shared.youtube.playback.IosPlaybackNetworkMonitor
import com.metrolist.shared.youtube.playback.StreamResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.koin.mp.KoinPlatform

internal class IosPlaybackSession(
    val database: MusicDatabase,
    val player: MusicPlayer,
    val job: Job,
    val scope: CoroutineScope,
    val downloadManager: IosAudioDownloadManager,
    val controller: IosPlaybackController,
)

// Playback outlives the phone UI: CarPlay can launch the app without a window scene, and keeps it playing after the window closes.
internal object IosPlaybackSessions {
    private val current = MutableStateFlow<IosPlaybackSession?>(null)
    val session: StateFlow<IosPlaybackSession?> = current.asStateFlow()

    private var networkMonitor: IosPlaybackNetworkMonitor? = null
    private var carPlayConnected = false

    fun obtain(): IosPlaybackSession {
        current.value?.let { return it }
        // Now Playing artwork needs the app's loader, which the phone UI would otherwise configure only when it opens.
        configureIosImageLoader()
        val koin = KoinPlatform.getKoin()
        val database = koin.get<MusicDatabase>()
        val player = koin.get<MusicPlayer>()
        val job = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.Main + job)
        scope.launch {
            SongLikeState.recoverDatabaseLikes(database)
            SongMetadataState.bind(database, scope)
            PendingPlaylistAdds.bind(database, scope)
        }
        val downloadManager = IosAudioDownloadManager(database, scope)
        val controller =
            IosPlaybackController(
                player,
                koin.get<StreamResolver>(),
                database,
                scope,
                audioStorage = downloadManager,
                musicVideoResolver = koin.get(),
            )
        IosNowPlayingWidget.bind(controller, player, scope)
        if (networkMonitor == null) {
            networkMonitor = IosPlaybackNetworkMonitor().also { it.start() }
        }
        return IosPlaybackSession(database, player, job, scope, downloadManager, controller).also { current.value = it }
    }

    fun setCarPlayConnected(connected: Boolean) {
        carPlayConnected = connected
    }

    // The phone UI went away; CarPlay keeps using the session while it is connected.
    fun releaseFromUi(session: IosPlaybackSession) {
        if (carPlayConnected || current.value !== session) return
        release(session)
        session.player.release()
    }

    suspend fun closeForRestore(session: IosPlaybackSession): Throwable? {
        var failure: Throwable? = null
        runCatching { session.downloadManager.pauseAll() }.onFailure { failure = it }
        current.value = null
        IosNowPlayingWidget.unbind()
        session.downloadManager.close()
        session.player.stop()
        session.controller.releaseMusicVideoSurfacePlayer()
        session.job.cancelAndJoin()
        session.player.release()
        session.database.close()
        return failure
    }

    private fun release(session: IosPlaybackSession) {
        current.value = null
        IosNowPlayingWidget.unbind()
        session.downloadManager.close()
        session.controller.releaseMusicVideoSurfacePlayer()
        session.job.cancel()
    }
}
