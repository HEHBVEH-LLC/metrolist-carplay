import Accelerate
import AVFoundation

/// Receives engine events on the main queue.
protocol BufferedAudioEngineDelegate: AnyObject {
    /// The track became the one being heard: its crossfade finished, or the previous track ended.
    func bufferedAudioEngine(_ engine: BufferedAudioEngine, didStartTrack trackId: Int64)
    /// The last track played to its end and nothing was queued after it.
    func bufferedAudioEngine(_ engine: BufferedAudioEngine, didFinishTrack trackId: Int64)
    func bufferedAudioEngine(_ engine: BufferedAudioEngine, didFailTrack trackId: Int64, message: String)
}

/// Plays local audio files as one continuous stream through AVSampleBufferAudioRenderer.
///
/// Routes that render ahead (CarPlay, AirPlay) restart their buffer whenever an AVPlayer changes items, so a song
/// change or crossfade there stutters. Here the next track is decoded and mixed into the same stream instead, and the
/// route only ever sees one uninterrupted stream.
final class BufferedAudioEngine {
    static let sampleRate = 48_000.0
    static let channels = 2
    private static let chunkFrames = 4_096
    /// Chunks fed per pass before other work on the feed queue gets a turn; a route that renders far ahead would
    /// otherwise keep the queue busy for seconds.
    private static let chunksPerPass = 8
    /// Feeding is restarted when less than this much audio is queued ahead and more is due.
    private static let lowWaterSeconds = 5.0

    weak var delegate: BufferedAudioEngineDelegate?
    /// Diagnostic events; values are whole numbers so the app's log keeps them.
    var log: ((String, [String: String]) -> Void)?
    /// Detailed trace for debugging on a device: every logged event plus the feed state while playing.
    var trace: ((String, [String: String]) -> Void)?
    private var watchdogTicks = 0

    private let renderer = AVSampleBufferAudioRenderer()
    private let synchronizer = AVSampleBufferRenderSynchronizer()
    private let feedQueue = DispatchQueue(label: "BufferedAudioEngine.feed")
    private let format: CMAudioFormatDescription

    // Feed state: touched on feedQueue only, apart from setup while feeding is stopped.
    private var current: Track? {
        didSet { publishCurrent() }
    }
    private var next: Track?
    /// Stream frame where the next chunk will be enqueued.
    private var feedFrame: Int64 = 0
    /// Seconds before the current track's end where feeding waits for a next track, so a crossfade can still be
    /// mixed in. Zero once the app says nothing follows.
    private var holdSeconds = 0.0
    private var feeding = false
    private var playing = false
    private var boundaryObserver: Any?
    private var passScheduled = false
    private var watchdog: Timer?

    /// The current track as the main thread reads it, so position queries never wait for feeding.
    private let publishedLock = NSLock()
    private var publishedTrackId: Int64?
    private var publishedStreamStart: Int64 = 0
    private var publishedDurationFrames: Int64 = 0

    init() {
        var description = AudioStreamBasicDescription(
            mSampleRate: Self.sampleRate,
            mFormatID: kAudioFormatLinearPCM,
            mFormatFlags: kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked,
            mBytesPerPacket: UInt32(4 * Self.channels),
            mFramesPerPacket: 1,
            mBytesPerFrame: UInt32(4 * Self.channels),
            mChannelsPerFrame: UInt32(Self.channels),
            mBitsPerChannel: 32,
            mReserved: 0
        )
        var created: CMAudioFormatDescription?
        CMAudioFormatDescriptionCreate(
            allocator: nil, asbd: &description, layoutSize: 0, layout: nil, magicCookieSize: 0, magicCookie: nil,
            extensions: nil, formatDescriptionOut: &created
        )
        format = created!
        synchronizer.addRenderer(renderer)
        // A route change (CarPlay reconfiguring, Siri speaking) can discard queued audio; refill from that point.
        NotificationCenter.default.addObserver(
            forName: .AVSampleBufferAudioRendererWasFlushedAutomatically, object: renderer, queue: .main
        ) { [weak self] notification in
            let time = (notification.userInfo?[AVSampleBufferAudioRendererFlushTimeKey] as? NSValue)?.timeValue
            self?.refill(from: time)
        }
    }

    // MARK: Transport

    /// Replaces everything with one track starting at `startSeconds`.
    func load(trackId: Int64, url: URL, startSeconds: Double, gain: Float, holdSeconds: Double) throws {
        let track = try Track(id: trackId, url: url, startSeconds: startSeconds, gain: gain)
        resetStream { engine, streamFrame in
            track.streamStart = streamFrame - track.startFrame
            engine.current = track
            engine.next = nil
            engine.holdSeconds = holdSeconds
        }
        watchCurrentEnd()
        trace?("load", ["track": "\(trackId)", "startMs": "\(Int(startSeconds * 1000))", "holdMs": "\(Int(holdSeconds * 1000))"])
    }

    /// Mixes `trackId` in so it starts `overlapSeconds` before the current track ends, from `startSeconds`.
    /// Returns false when the current track's end is already fed further than the overlap allows.
    @discardableResult
    func queueNext(trackId: Int64, url: URL, overlapSeconds: Double, startSeconds: Double, gain: Float) throws -> Bool {
        let track = try Track(id: trackId, url: url, startSeconds: startSeconds, gain: gain)
        let queued: Bool = feedQueue.sync {
            guard let current, next == nil else { return false }
            let overlap = min(Int64(overlapSeconds * Self.sampleRate), current.remainingFrames(from: current.streamStart + current.startFrame))
            let start = current.streamEnd - max(0, overlap)
            guard start >= feedFrame else { return false }
            track.streamStart = start - track.startFrame
            track.fadeInStart = start
            track.fadeIn = overlap
            current.fadeOutStart = start
            next = track
            return true
        }
        if queued { kickFeed() }
        trace?("queueNext", ["track": "\(trackId)", "queued": "\(queued)", "overlapMs": "\(Int(overlapSeconds * 1000))"])
        return queued
    }

    /// Stops waiting for a next track; the current one plays out to its end.
    func finishWithoutNext() {
        feedQueue.async { self.holdSeconds = 0 }
        kickFeed()
    }

    /// The renderer only asks for data again when it changes state; after feeding paused at a limit, resume here.
    private func kickFeed() {
        feedQueue.async { [weak self] in
            guard let self, self.feeding else { return }
            self.feed()
        }
    }

    /// Drops the queued track. Returns false when its audio is already fed, so it will still play.
    @discardableResult
    func cancelNext() -> Bool {
        feedQueue.sync {
            guard let queued = next else { return true }
            guard queued.streamStart + queued.startFrame >= feedFrame else { return false }
            next = nil
            current?.fadeOutStart = nil
            return true
        }
    }

    func play() {
        playing = true
        startFeeding()
        synchronizer.rate = 1
        startWatchdog()
    }

    func pause() {
        playing = false
        synchronizer.rate = 0
        watchdog?.invalidate()
        watchdog = nil
    }

    /// Moves within the current track. The queued next track is dropped; the app queues it again.
    func seek(seconds: Double) throws {
        guard let currentTrack = feedQueue.sync(execute: { current }) else { return }
        let track = try Track(id: currentTrack.id, url: currentTrack.url, startSeconds: seconds, gain: currentTrack.gain)
        let hold = feedQueue.sync { holdSeconds }
        resetStream { engine, streamFrame in
            track.streamStart = streamFrame - track.startFrame
            engine.current = track
            engine.next = nil
            engine.holdSeconds = hold
        }
        watchCurrentEnd()
        log?("Engine seek", ["targetMs": "\(Int(seconds * 1000))", "status": "\(renderer.status.rawValue)"])
        DispatchQueue.main.asyncAfter(deadline: .now() + 2) { [weak self] in
            guard let self else { return }
            self.log?("Engine after seek", self.stateDetails())
        }
    }

    func stop() {
        watchdog?.invalidate()
        watchdog = nil
        stopFeeding()
        synchronizer.rate = 0
        feedQueue.sync {
            renderer.flush()
            current = nil
            next = nil
        }
        removeBoundaryObserver()
    }

    var volume: Float {
        get { renderer.volume }
        set { renderer.volume = newValue }
    }

    var isPlaying: Bool { playing }

    var currentTrackId: Int64? {
        publishedLock.lock()
        defer { publishedLock.unlock() }
        return publishedTrackId
    }

    /// Position in the current track's own timeline.
    var currentSeconds: Double {
        let streamFrame = Int64(CMTimeGetSeconds(synchronizer.currentTime()) * Self.sampleRate)
        publishedLock.lock()
        defer { publishedLock.unlock() }
        guard publishedTrackId != nil else { return 0 }
        let frame = min(max(0, streamFrame - publishedStreamStart), publishedDurationFrames)
        return Double(frame) / Self.sampleRate
    }

    var durationSeconds: Double {
        publishedLock.lock()
        defer { publishedLock.unlock() }
        return publishedTrackId == nil ? 0 : Double(publishedDurationFrames) / Self.sampleRate
    }

    private func publishCurrent() {
        publishedLock.lock()
        publishedTrackId = current?.id
        publishedStreamStart = current?.streamStart ?? 0
        publishedDurationFrames = current?.durationFrames ?? 0
        publishedLock.unlock()
    }

    // MARK: Stream

    /// Flushes the renderer and lets `configure` place tracks at a fresh stream frame, keeping the clock monotonic.
    private func resetStream(_ configure: @escaping (BufferedAudioEngine, Int64) -> Void) {
        stopFeeding()
        let time = synchronizer.currentTime()
        let streamFrame = max(0, Int64(CMTimeGetSeconds(time) * Self.sampleRate))
        synchronizer.setRate(0, time: CMTime(value: streamFrame, timescale: CMTimeScale(Self.sampleRate)))
        // Flush on the feed queue, after any pass that was already enqueuing; audio from before the reset would
        // otherwise land after the flush with timestamps running backwards, and the renderer goes silent.
        feedQueue.sync {
            renderer.flush()
            feedFrame = streamFrame
            configure(self, streamFrame)
        }
        if renderer.status == .failed { renderer.flush() }
        startFeeding()
        if playing {
            synchronizer.setRate(1, time: CMTime(value: streamFrame, timescale: CMTimeScale(Self.sampleRate)))
        }
    }

    private func stateDetails() -> [String: String] {
        let clock = Int64(CMTimeGetSeconds(synchronizer.currentTime()) * Self.sampleRate)
        let (fed, trackStart) = feedQueue.sync { (feedFrame, current.map { $0.streamStart } ?? 0) }
        var details = [
            "positionMs": "\((clock - trackStart) * 1000 / Int64(Self.sampleRate))",
            "aheadMs": "\((fed - clock) * 1000 / Int64(Self.sampleRate))",
            "rate": "\(Int(synchronizer.rate))",
            "status": "\(renderer.status.rawValue)",
            "feeding": "\(feeding)",
            "ready": "\(renderer.isReadyForMoreMediaData)",
            "error": renderer.error?.localizedDescription ?? "none",
            "volumePct": "\(Int(renderer.volume * 100))",
            "muted": "\(renderer.isMuted)",
        ]
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        details["output"] = session.currentRoute.outputs.map { $0.portType.rawValue }.joined(separator: ",")
        details["otherAudio"] = "\(session.isOtherAudioPlaying)"
        #endif
        return details
    }

    /// Restarts feeding when playback has used up everything fed although more audio is due, and recovers a
    /// failed renderer.
    private func startWatchdog() {
        guard watchdog == nil else { return }
        watchdog = Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { [weak self] _ in
            guard let self, self.playing else { return }
            self.watchdogTicks += 1
            if self.watchdogTicks % 2 == 0 { self.trace?("state", self.stateDetails()) }
            if self.renderer.status == .failed {
                self.log?("Engine renderer failed", self.stateDetails())
                self.refill(from: nil)
                return
            }
            let clock = Int64(CMTimeGetSeconds(self.synchronizer.currentTime()) * Self.sampleRate)
            let starved: Bool = self.feedQueue.sync {
                guard let current = self.current else { return false }
                var limit = current.streamEnd
                if self.next == nil, self.holdSeconds > 0 {
                    limit = min(limit, current.streamEnd - Int64(self.holdSeconds * Self.sampleRate))
                }
                if let next = self.next { limit = max(limit, next.streamEnd) }
                return self.feedFrame < limit && self.feedFrame < clock + Int64(Self.lowWaterSeconds * Self.sampleRate)
            }
            if starved, !self.feeding || self.renderer.isReadyForMoreMediaData {
                // The renderer wants data but stopped asking for it; a route that renders ahead drains without it.
                self.trace?("Engine low", self.stateDetails())
                if !self.feeding { self.startFeeding() }
                self.kickFeed()
            }
        }
    }

    /// Feeds again from `time` after the renderer lost its queued audio, keeping both tracks where they were.
    private func refill(from time: CMTime?) {
        guard feedQueue.sync(execute: { current != nil }) else { return }
        log?("Engine refill", ["fromMs": "\(Int(CMTimeGetSeconds(time ?? .zero) * 1000))", "status": "\(renderer.status.rawValue)"])
        stopFeeding()
        let seconds = CMTimeGetSeconds(time ?? synchronizer.currentTime())
        let streamFrame = Int64((seconds.isFinite ? seconds : 0) * Self.sampleRate)
        let failure: (Int64, String)? = feedQueue.sync {
            renderer.flush()
            do {
                current = try current?.restarted(at: streamFrame)
                next = try next?.restarted(at: streamFrame)
                feedFrame = max(0, streamFrame)
                return nil
            } catch {
                return (current?.id ?? -1, error.localizedDescription)
            }
        }
        if renderer.status == .failed { renderer.flush() }
        startFeeding()
        if let failure { delegate?.bufferedAudioEngine(self, didFailTrack: failure.0, message: failure.1) }
    }

    private func startFeeding() {
        guard !feeding else { return }
        feeding = true
        renderer.requestMediaDataWhenReady(on: feedQueue) { [weak self] in self?.feed() }
    }

    private func stopFeeding() {
        guard feeding else { return }
        feeding = false
        renderer.stopRequestingMediaData()
    }

    private func feed() {
        if renderer.status == .failed {
            DispatchQueue.main.async { self.refill(from: nil) }
            return
        }
        var chunks = 0
        while feeding, renderer.isReadyForMoreMediaData {
            if chunks == Self.chunksPerPass {
                // Let queued calls from the main thread run, then continue.
                if !passScheduled {
                    passScheduled = true
                    feedQueue.async { [weak self] in
                        guard let self else { return }
                        self.passScheduled = false
                        self.feed()
                    }
                }
                return
            }
            chunks += 1
            guard let current else { return }
            var limit = current.streamEnd
            if next == nil, holdSeconds > 0 {
                limit = min(limit, current.streamEnd - Int64(holdSeconds * Self.sampleRate))
            }
            if let next { limit = max(limit, next.streamEnd) }
            let count = Int(min(Int64(Self.chunkFrames), limit - feedFrame))
            guard count > 0 else { return }
            var mixed = [Float](repeating: 0, count: count * Self.channels)
            mixed.withUnsafeMutableBufferPointer { buffer in
                let base = buffer.baseAddress!
                current.mix(into: base, at: feedFrame, frames: count)
                next?.mix(into: base, at: feedFrame, frames: count)
                var low: Float = -1, high: Float = 1
                vDSP_vclip(base, 1, &low, &high, base, 1, vDSP_Length(buffer.count))
            }
            if let failed = [current, next].compactMap({ $0 }).first(where: { $0.error != nil && !$0.errorReported }) {
                failed.errorReported = true
                let id = failed.id, message = failed.error ?? ""
                DispatchQueue.main.async { self.delegate?.bufferedAudioEngine(self, didFailTrack: id, message: message) }
            }
            guard let sampleBuffer = makeSampleBuffer(&mixed, frames: count, at: feedFrame) else { return }
            renderer.enqueue(sampleBuffer)
            feedFrame += Int64(count)
        }
    }

    private func makeSampleBuffer(_ samples: inout [Float], frames: Int, at streamFrame: Int64) -> CMSampleBuffer? {
        let bytes = samples.count * MemoryLayout<Float>.size
        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(
            allocator: nil, memoryBlock: nil, blockLength: bytes, blockAllocator: nil, customBlockSource: nil,
            offsetToData: 0, dataLength: bytes, flags: 0, blockBufferOut: &block
        ) == noErr, let block else { return nil }
        guard samples.withUnsafeBytes({
            CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block, offsetIntoDestination: 0, dataLength: bytes)
        }) == noErr else { return nil }
        var sampleBuffer: CMSampleBuffer?
        CMAudioSampleBufferCreateReadyWithPacketDescriptions(
            allocator: nil, dataBuffer: block, formatDescription: format, sampleCount: frames,
            presentationTimeStamp: CMTime(value: streamFrame, timescale: CMTimeScale(Self.sampleRate)),
            packetDescriptions: nil, sampleBufferOut: &sampleBuffer
        )
        return sampleBuffer
    }

    // MARK: Track changes

    /// Fires when playback reaches the end of the current track: the queued track then becomes current.
    private func watchCurrentEnd() {
        removeBoundaryObserver()
        guard let end = feedQueue.sync(execute: { current?.streamEnd }) else { return }
        let time = NSValue(time: CMTime(value: end, timescale: CMTimeScale(Self.sampleRate)))
        boundaryObserver = synchronizer.addBoundaryTimeObserver(forTimes: [time], queue: .main) { [weak self] in
            self?.currentEnded()
        }
    }

    private func removeBoundaryObserver() {
        if let boundaryObserver { synchronizer.removeTimeObserver(boundaryObserver) }
        boundaryObserver = nil
    }

    private func currentEnded() {
        let (ended, started): (Int64?, Int64?) = feedQueue.sync {
            let ended = current?.id
            current = next
            next = nil
            return (ended, current?.id)
        }
        trace?("trackEnded", ["ended": "\(ended ?? -1)", "started": "\(started ?? -1)"])
        if let started {
            watchCurrentEnd()
            delegate?.bufferedAudioEngine(self, didStartTrack: started)
        } else if let ended {
            removeBoundaryObserver()
            playing = false
            synchronizer.rate = 0
            delegate?.bufferedAudioEngine(self, didFinishTrack: ended)
        }
    }
}

/// One decoded file placed on the stream timeline.
private final class Track {
    let id: Int64
    let url: URL
    let gain: Float
    /// Frame of the file where playback starts.
    let startFrame: Int64
    let durationFrames: Int64
    /// Stream frame that corresponds to frame 0 of the file.
    var streamStart: Int64 = 0
    /// Stream frame where the fade-in starts, and its length in frames.
    var fadeInStart: Int64 = 0
    var fadeIn: Int64 = 0
    /// Stream frame where the fade-out towards the next track begins.
    var fadeOutStart: Int64?
    private(set) var error: String?
    var errorReported = false

    private let reader: AVAssetReader
    private let output: AVAssetReaderTrackOutput
    /// Decoded interleaved samples not yet mixed, starting at file frame `pendingFrame`.
    private var pending: [Float] = []
    private var pendingOffset = 0
    private var pendingFrame: Int64

    var streamEnd: Int64 { streamStart + durationFrames }

    init(id: Int64, url: URL, startSeconds: Double, gain: Float) throws {
        self.id = id
        self.url = url
        self.gain = gain
        let asset = AVURLAsset(url: url)
        guard let track = asset.tracks(withMediaType: .audio).first else {
            throw NSError(domain: "BufferedAudioEngine", code: 1, userInfo: [NSLocalizedDescriptionKey: "No audio track"])
        }
        durationFrames = Int64(CMTimeGetSeconds(asset.duration) * BufferedAudioEngine.sampleRate)
        startFrame = min(max(0, Int64(startSeconds * BufferedAudioEngine.sampleRate)), durationFrames)
        pendingFrame = startFrame
        reader = try AVAssetReader(asset: asset)
        reader.timeRange = CMTimeRange(
            start: CMTime(value: startFrame, timescale: CMTimeScale(BufferedAudioEngine.sampleRate)),
            duration: .positiveInfinity
        )
        output = AVAssetReaderTrackOutput(track: track, outputSettings: [
            AVFormatIDKey: kAudioFormatLinearPCM,
            AVSampleRateKey: BufferedAudioEngine.sampleRate,
            AVNumberOfChannelsKey: BufferedAudioEngine.channels,
            AVLinearPCMBitDepthKey: 32,
            AVLinearPCMIsFloatKey: true,
            AVLinearPCMIsBigEndianKey: false,
            AVLinearPCMIsNonInterleaved: false,
        ])
        output.alwaysCopiesSampleData = false
        reader.add(output)
        guard reader.startReading() else {
            throw reader.error ?? NSError(domain: "BufferedAudioEngine", code: 2, userInfo: [NSLocalizedDescriptionKey: "Could not read audio"])
        }
    }

    func remainingFrames(from streamFrame: Int64) -> Int64 { max(0, streamEnd - streamFrame) }

    /// The same track at the same place on the stream, decoding again from `streamFrame`.
    func restarted(at streamFrame: Int64) throws -> Track {
        let fileFrame = max(startFrame, streamFrame - streamStart)
        let track = try Track(id: id, url: url, startSeconds: Double(fileFrame) / BufferedAudioEngine.sampleRate, gain: gain)
        track.streamStart = streamStart + (fileFrame - track.startFrame)
        track.fadeInStart = fadeInStart
        track.fadeIn = fadeIn
        track.fadeOutStart = fadeOutStart
        return track
    }

    /// Adds this track's audio for stream frames `[at, at + frames)` into `buffer`, with gain and fades applied.
    func mix(into buffer: UnsafeMutablePointer<Float>, at streamFrame: Int64, frames: Int) {
        let channels = BufferedAudioEngine.channels
        let first = max(streamFrame, streamStart + startFrame)
        let last = min(streamFrame + Int64(frames), streamEnd)
        guard last > first else { return }
        let fileFrame = first - streamStart
        // Frames before the read position were already mixed; the stream only moves forward between resets.
        guard fill(through: fileFrame + (last - first)) else { return }
        let fadeInEnd = fadeInStart + fadeIn
        let fadeOutBegin = fadeOutStart ?? Int64.max
        pending.withUnsafeBufferPointer { source in
            guard let samples = source.baseAddress else { return }
            var frame = first
            while frame < last {
                let from = pendingOffset + Int(frame - streamStart - pendingFrame) * channels
                let to = Int(frame - streamFrame) * channels
                if frame >= fadeInEnd, frame < fadeOutBegin {
                    // Constant gain until the fade-out: one vector multiply-add.
                    let spanEnd = min(last, fadeOutBegin)
                    let count = Int(spanEnd - frame) * channels
                    guard from + count <= source.count else { return }
                    var g = gain
                    vDSP_vsma(samples + from, 1, &g, buffer + to, 1, buffer + to, 1, vDSP_Length(count))
                    frame = spanEnd
                    continue
                }
                guard from + channels <= source.count else { return }
                var g = gain
                if frame < fadeInEnd {
                    g *= sin(Float(max(0, frame - fadeInStart)) / Float(fadeIn) * .pi / 2)
                }
                if frame >= fadeOutBegin {
                    let length = max(1, streamEnd - fadeOutBegin)
                    g *= cos(Float(frame - fadeOutBegin) / Float(length) * .pi / 2)
                }
                for channel in 0..<channels {
                    buffer[to + channel] += samples[from + channel] * g
                }
                frame += 1
            }
        }
        // Drop what is mixed now: the stream never asks for earlier frames again until a reset.
        let consumed = Int(last - streamStart - pendingFrame) * channels
        pendingOffset += consumed
        pendingFrame = last - streamStart
        if pendingOffset > 1 << 18 {
            pending.removeFirst(pendingOffset)
            pendingOffset = 0
        }
    }

    /// Decodes until file frame `endFrame` is available or the file ends.
    private func fill(through endFrame: Int64) -> Bool {
        let channels = BufferedAudioEngine.channels
        while pendingFrame + Int64((pending.count - pendingOffset) / channels) < endFrame {
            guard reader.status == .reading, let sampleBuffer = output.copyNextSampleBuffer(),
                  let block = CMSampleBufferGetDataBuffer(sampleBuffer)
            else {
                if reader.status == .failed { error = reader.error?.localizedDescription ?? "Decoding failed" }
                // The file ended early: pad with silence so the timeline stays intact.
                let missing = Int(endFrame - pendingFrame) * channels - (pending.count - pendingOffset)
                if missing > 0 { pending += [Float](repeating: 0, count: missing) }
                return true
            }
            let count = CMBlockBufferGetDataLength(block) / MemoryLayout<Float>.size
            let start = pending.count
            pending += [Float](repeating: 0, count: count)
            pending.withUnsafeMutableBytes { bytes in
                _ = CMBlockBufferCopyDataBytes(
                    block, atOffset: 0, dataLength: count * MemoryLayout<Float>.size,
                    destination: bytes.baseAddress! + start * MemoryLayout<Float>.size
                )
            }
        }
        return true
    }
}
