package com.metrolist.shared.playback

/**
 * Plays local files as one continuous stream, implemented by the app with AVSampleBufferAudioRenderer.
 *
 * Routes that render ahead (CarPlay) restart their buffer whenever an AVPlayer changes items, so song changes and
 * crossfades there stutter. This output mixes the next song into the same stream instead.
 */
interface IosBufferedAudioOutput {
    /** Replaces everything with [path] from [startSeconds]. Returns an error message, or null. */
    fun load(
        trackId: Long,
        path: String,
        startSeconds: Double,
        gain: Float,
        holdSeconds: Double,
    ): String?

    /** Mixes [path] in so it starts [overlapSeconds] before the current track ends. False if that point already passed. */
    fun queueNext(
        trackId: Long,
        path: String,
        overlapSeconds: Double,
        gain: Float,
    ): Boolean

    fun finishWithoutNext()

    /** Drops the queued track. False when its audio is already fed, so it will still play. */
    fun cancelNext(): Boolean

    fun play()

    fun pause()

    /** Seeks within the current track and drops the queued next track. Returns an error message, or null. */
    fun seek(seconds: Double): String?

    fun stop()

    fun setVolume(volume: Float)

    /** The track being heard, or -1. */
    fun currentTrackId(): Long

    fun currentSeconds(): Double

    fun durationSeconds(): Double

    fun isPlaying(): Boolean

    fun setListener(listener: IosBufferedAudioListener?)
}

/** Receives output events on the main thread. */
interface IosBufferedAudioListener {
    fun onTrackStarted(trackId: Long)

    fun onTrackFinished(trackId: Long)

    fun onTrackFailed(
        trackId: Long,
        message: String,
    )
}

object IosBufferedAudio {
    var output: IosBufferedAudioOutput? = null
        private set

    fun register(output: IosBufferedAudioOutput) {
        this.output = output
    }
}
