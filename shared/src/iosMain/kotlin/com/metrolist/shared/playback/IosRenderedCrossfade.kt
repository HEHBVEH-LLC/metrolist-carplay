package com.metrolist.shared.playback

import com.metrolist.shared.storage.IosPlaybackCapture
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVAssetReader
import platform.AVFoundation.AVAssetReaderStatusReading
import platform.AVFoundation.AVAssetReaderTrackOutput
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.tracksWithMediaType
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import platform.CoreFoundation.CFRelease
import platform.CoreMedia.CMBlockBufferCopyDataBytes
import platform.CoreMedia.CMBlockBufferGetDataLength
import platform.CoreMedia.CMSampleBufferGetDataBuffer
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.UniformTypeIdentifiers.UTType
import kotlin.concurrent.Volatile
import kotlin.math.roundToLong

// Overlaps shorter than this change songs without mixing.
internal const val MINIMUM_RENDERED_CROSSFADE_MS = 1_000L

// Time for a route that renders ahead to render the mixed ending again before it is heard.
internal const val RENDERED_CROSSFADE_LEAD_SECONDS = 2.0

// How far the queued song may start from the end of the mixed opening before it is moved there.
internal const val RENDERED_CROSSFADE_START_TOLERANCE_SECONDS = 0.05

// How long after a handover a playback stall is still reported as caused by it.
internal const val RENDERED_CROSSFADE_STALL_WATCH_MS = 5_000L

private var nextCrossfadeMixerId = 0

// Diagnostic values are whole milliseconds; the event log redacts decimal numbers.
internal fun crossfadeLogMs(seconds: Double): String = if (seconds.isFinite()) (seconds * 1000).roundToLong().toString() else "none"

// The opening of the next song, placed at startFrame of the current song's timeline.
internal class IosCrossfadeMix(
    val startFrame: Long,
    val frames: Int,
    val sampleRate: Int,
    val channels: Int,
    val samples: FloatArray,
)

// Shared between the main thread and an item's audio tap. Routes that render ahead carry one stream, so the
// current song's tap mixes in the next song's opening instead of a second player overlapping it.
internal class IosCrossfadeMixer {
    // Tells apart the taps of the current and queued items in diagnostics.
    val id = ++nextCrossfadeMixerId

    @Volatile var sampleRate = 0
        private set

    @Volatile var channelCount = 0
        private set

    @Volatile var mix: IosCrossfadeMix? = null

    @Volatile var incomingGain = 1f

    // End of the latest audio the tap processed, in seconds of the item's timeline.
    @Volatile var renderedEndSeconds = Double.NaN
        private set

    fun configure(
        sampleRate: Int,
        channels: Int,
    ) {
        this.sampleRate = sampleRate
        channelCount = channels
        renderedEndSeconds = Double.NaN
    }

    fun apply(
        samples: FloatArray,
        frames: Int,
        channels: Int,
        startSeconds: Double,
    ) {
        val rate = sampleRate
        if (!startSeconds.isFinite() || rate <= 0 || frames <= 0) return
        renderedEndSeconds = startSeconds + frames.toDouble() / rate
        val mix = mix ?: return
        if (mix.channels != channels || mix.sampleRate != rate) return
        val offset = (startSeconds * rate).roundToLong() - mix.startFrame
        if (offset + frames <= 0L) return
        val first = (-offset).coerceIn(0L, frames.toLong()).toInt()
        val last = (mix.frames - offset).coerceIn(0L, frames.toLong()).toInt()
        if (last > first) {
            // Gains change slowly, so interpolating the shared curve across one buffer matches it closely.
            val (outgoingStart, incomingStart) = playbackCrossfadeGains((offset + first).toFloat() / mix.frames)
            val (outgoingEnd, incomingEnd) = playbackCrossfadeGains((offset + last).toFloat() / mix.frames)
            val gain = incomingGain
            val span = (last - first).toFloat()
            for (frame in first until last) {
                val position = (frame - first) / span
                val outgoing = outgoingStart + (outgoingEnd - outgoingStart) * position
                val incoming = (incomingStart + (incomingEnd - incomingStart) * position) * gain
                val source = ((offset + frame) * channels).toInt()
                val target = frame * channels
                for (channel in 0 until channels) {
                    samples[target + channel] = samples[target + channel] * outgoing + mix.samples[source + channel] * incoming
                }
            }
        }
        // The current song has faded out completely past the end of the mix.
        for (index in maxOf(first, last) * channels until frames * channels) samples[index] = 0f
    }
}

// Decodes the start of a song to interleaved float samples. AVAssetReader reads only local files, so a captured
// stream is copied to a temporary file first; streams without a local copy cannot be mixed.
@OptIn(ExperimentalForeignApi::class)
/** A local copy of a song's audio. [isTemporary] copies belong to the caller, which deletes them with [discard]. */
internal class IosLocalAudioFile(
    val path: String,
    private val isTemporary: Boolean,
) {
    fun discard() {
        if (isTemporary) NSFileManager.defaultManager.removeItemAtPath(path, error = null)
    }
}

/** The song as a local file: a downloaded file directly, otherwise a copy of the fully downloaded capture. */
internal suspend fun iosLocalAudioFile(
    resource: PlaybackResource,
    capture: IosPlaybackCapture?,
): IosLocalAudioFile? {
    NSURL
        .URLWithString(resource.url)
        ?.takeIf { it.isFileURL() }
        ?.path
        ?.let { return IosLocalAudioFile(it, isTemporary = false) }
    if (capture == null) return null
    return try {
        val mimeType = capture.playbackInformation().first?.substringBefore(';') ?: return null
        val extension = UTType.typeWithMIMEType(mimeType)?.preferredFilenameExtension ?: return null
        val path = "${NSTemporaryDirectory()}crossfade-${NSUUID().UUIDString}.$extension"
        val file = IosLocalAudioFile(path, isTemporary = true)
        try {
            capture.copyCompleted(path)
        } catch (error: Throwable) {
            file.discard()
            throw error
        }
        file
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }
}

internal suspend fun decodeIosAudioOpening(
    resource: PlaybackResource,
    capture: IosPlaybackCapture?,
    frames: Int,
    sampleRate: Int,
    channels: Int,
): FloatArray? {
    val file = iosLocalAudioFile(resource, capture) ?: return null
    return try {
        decodeIosAudioFile(NSURL.fileURLWithPath(file.path), frames, sampleRate, channels)
    } finally {
        file.discard()
    }
}

@OptIn(ExperimentalForeignApi::class)
private suspend fun decodeIosAudioFile(
    url: NSURL,
    frames: Int,
    sampleRate: Int,
    channels: Int,
): FloatArray? =
    withContext(Dispatchers.Default) {
        val asset = AVURLAsset(uRL = url, options = null)
        val track = asset.tracksWithMediaType(AVMediaTypeAudio).firstOrNull() as? AVAssetTrack ?: return@withContext null
        val reader = AVAssetReader(asset = asset, error = null)
        val output =
            AVAssetReaderTrackOutput(
                track = track,
                outputSettings =
                    mapOf(
                        "AVFormatIDKey" to kAudioFormatLinearPCM,
                        "AVSampleRateKey" to sampleRate,
                        "AVNumberOfChannelsKey" to channels,
                        "AVLinearPCMBitDepthKey" to 32,
                        "AVLinearPCMIsBigEndianKey" to false,
                        "AVLinearPCMIsFloatKey" to true,
                        "AVLinearPCMIsNonInterleaved" to false,
                    ),
            )
        if (!reader.canAddOutput(output)) return@withContext null
        reader.addOutput(output)
        if (!reader.startReading()) return@withContext null
        val samples = FloatArray(frames * channels)
        var filled = 0
        try {
            while (filled < samples.size && reader.status == AVAssetReaderStatusReading) {
                currentCoroutineContext().ensureActive()
                val sampleBuffer = output.copyNextSampleBuffer() ?: break
                try {
                    val blockBuffer = CMSampleBufferGetDataBuffer(sampleBuffer) ?: continue
                    val count = minOf(CMBlockBufferGetDataLength(blockBuffer).toInt() / Float.SIZE_BYTES, samples.size - filled)
                    if (count <= 0) continue
                    val status =
                        samples.usePinned { pinned ->
                            CMBlockBufferCopyDataBytes(blockBuffer, 0uL, (count * Float.SIZE_BYTES).toULong(), pinned.addressOf(filled))
                        }
                    if (status != 0) return@withContext null
                    filled += count
                } finally {
                    CFRelease(sampleBuffer)
                }
            }
        } finally {
            reader.cancelReading()
        }
        samples.takeIf { filled == it.size }
    }
