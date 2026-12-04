import Intents
import Shared

/// Handles "Play … on Metrolist" from Siri, in the car or on the phone, by searching YouTube Music.
final class PlayMediaIntentHandler: NSObject, INPlayMediaIntentHandling {
    func resolveMediaItems(for intent: INPlayMediaIntent, with completion: @escaping ([INPlayMediaMediaItemResolutionResult]) -> Void) {
        // The search runs when the request is handled; Siri only needs to know there is something to play.
        let search = intent.mediaSearch
        let item = INMediaItem(
            identifier: search?.mediaIdentifier ?? search?.mediaName ?? "",
            title: search?.mediaName ?? search?.artistName,
            type: search?.mediaType ?? .unknown,
            artwork: nil
        )
        completion([.success(with: item)])
    }

    func handle(intent: INPlayMediaIntent, completion: @escaping (INPlayMediaIntentResponse) -> Void) {
        let search = intent.mediaSearch
        let query = [search?.mediaName, search?.albumName, search?.artistName]
            .compactMap { $0?.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }
            .reduce(into: [String]()) { names, name in
                if !names.contains(where: { $0.caseInsensitiveCompare(name) == .orderedSame }) { names.append(name) }
            }
            .joined(separator: " ")
        let kind: CarPlayVoiceKind
        switch search?.mediaType ?? .unknown {
        case .song, .music: kind = search?.mediaName == nil && search?.artistName != nil ? .artist : .song
        case .album: kind = .album
        case .artist: kind = .artist
        case .playlist: kind = .playlist
        default: kind = search?.mediaName == nil && search?.artistName != nil ? .artist : .unknown
        }
        IosCarPlay.shared.playVoiceRequest(query: query, kind: kind, shuffle: intent.playShuffled ?? false) { played in
            completion(INPlayMediaIntentResponse(code: played.boolValue ? .success : .failureUnknownMediaType, userActivity: nil))
        }
    }
}
