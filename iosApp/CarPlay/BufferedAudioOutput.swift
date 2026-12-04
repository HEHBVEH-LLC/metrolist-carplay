import Foundation
import Shared

/// Exposes BufferedAudioEngine to the shared player.
final class BufferedAudioOutput: NSObject, IosBufferedAudioOutput, BufferedAudioEngineDelegate {
    private let engine = BufferedAudioEngine()
    private var listener: IosBufferedAudioListener?

    override init() {
        super.init()
        engine.delegate = self
        engine.log = { [weak self] message, details in
            PlaybackEventLog.shared.info(
                kind: .player, message: message, videoId: nil, clientName: nil, profileId: nil, details: details
            )
            self?.writeTrace(message, details)
        }
        engine.trace = { [weak self] message, details in self?.writeTrace(message, details) }
    }

    // Library/Caches/engine-trace.log, read off a development device with devicectl.
    private let traceQueue = DispatchQueue(label: "BufferedAudioOutput.trace")
    private let traceURL = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("engine-trace.log")
    private let traceTime: DateFormatter = {
        let formatter = DateFormatter()
        formatter.dateFormat = "HH:mm:ss.SSS"
        return formatter
    }()

    private func writeTrace(_ message: String, _ details: [String: String]) {
        let line = "\(traceTime.string(from: Date())) \(message) "
            + details.sorted { $0.key < $1.key }.map { "\($0.key)=\($0.value)" }.joined(separator: " ") + "\n"
        traceQueue.async { [traceURL] in
            let size = (try? FileManager.default.attributesOfItem(atPath: traceURL.path)[.size] as? Int) ?? 0
            if size > 2_000_000 { try? FileManager.default.removeItem(at: traceURL) }
            if let handle = try? FileHandle(forWritingTo: traceURL) {
                handle.seekToEndOfFile()
                handle.write(Data(line.utf8))
                try? handle.close()
            } else {
                try? Data(line.utf8).write(to: traceURL)
            }
        }
    }

    func load(trackId: Int64, path: String, startSeconds: Double, gain: Float, holdSeconds: Double) -> String? {
        do {
            try engine.load(
                trackId: trackId, url: URL(fileURLWithPath: path), startSeconds: startSeconds, gain: gain,
                holdSeconds: holdSeconds
            )
            return nil
        } catch {
            return error.localizedDescription
        }
    }

    func queueNext(trackId: Int64, path: String, overlapSeconds: Double, gain: Float) -> Bool {
        (try? engine.queueNext(
            trackId: trackId, url: URL(fileURLWithPath: path), overlapSeconds: overlapSeconds, startSeconds: 0, gain: gain
        )) ?? false
    }

    func finishWithoutNext() {
        writeTrace("finishWithoutNext", [:])
        engine.finishWithoutNext()
    }

    func cancelNext() -> Bool {
        let dropped = engine.cancelNext()
        writeTrace("cancelNext", ["dropped": "\(dropped)"])
        return dropped
    }

    func play() {
        writeTrace("play", [:])
        engine.play()
    }

    func pause() {
        writeTrace("pause", [:])
        engine.pause()
    }

    func seek(seconds: Double) -> String? {
        do {
            try engine.seek(seconds: seconds)
            return nil
        } catch {
            return error.localizedDescription
        }
    }

    func stop() {
        writeTrace("stop", [:])
        engine.stop()
    }

    func setVolume(volume: Float) { engine.volume = volume }

    func currentTrackId() -> Int64 { engine.currentTrackId ?? -1 }

    func currentSeconds() -> Double { engine.currentSeconds }

    func durationSeconds() -> Double { engine.durationSeconds }

    func isPlaying() -> Bool { engine.isPlaying }

    func setListener(listener: IosBufferedAudioListener?) { self.listener = listener }

    func bufferedAudioEngine(_ engine: BufferedAudioEngine, didStartTrack trackId: Int64) {
        listener?.onTrackStarted(trackId: trackId)
    }

    func bufferedAudioEngine(_ engine: BufferedAudioEngine, didFinishTrack trackId: Int64) {
        listener?.onTrackFinished(trackId: trackId)
    }

    func bufferedAudioEngine(_ engine: BufferedAudioEngine, didFailTrack trackId: Int64, message: String) {
        listener?.onTrackFailed(trackId: trackId, message: message)
    }
}
