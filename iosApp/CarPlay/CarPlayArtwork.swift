import CarPlay
import UIKit

enum CarPlayArtworkShape {
    case square
    case circle
}

/// Downloads, downsizes and caches artwork for CarPlay templates, which need display-ready images.
@MainActor
final class CarPlayArtwork {
    static let shared = CarPlayArtwork()

    private let cache = NSCache<NSString, UIImage>()
    private var inFlight: [String: Task<UIImage?, Never>] = [:]
    private var placeholders: [String: UIImage] = [:]

    private init() {
        cache.countLimit = 400
    }

    func cached(_ url: String?, size: CGSize, shape: CarPlayArtworkShape = .square) -> UIImage? {
        guard let url else { return nil }
        return cache.object(forKey: cacheKey(url, size, shape))
    }

    func image(_ url: String?, size: CGSize, scale: CGFloat, shape: CarPlayArtworkShape = .square) async -> UIImage? {
        guard let url, !url.isEmpty else { return nil }
        let key = cacheKey(url, size, shape)
        if let hit = cache.object(forKey: key) { return hit }
        if let running = inFlight[key as String] { return await running.value }
        let task = Task<UIImage?, Never> { [size, scale, shape] in
            guard let data = await Self.data(for: url),
                  let decoded = UIImage(data: data) else { return nil }
            let pixels = CGSize(width: size.width * scale, height: size.height * scale)
            let prepared = await decoded.byPreparingThumbnail(ofSize: Self.fill(decoded.size, into: pixels)) ?? decoded
            return Self.render(prepared, size: size, scale: scale, shape: shape)
        }
        inFlight[key as String] = task
        let result = await task.value
        inFlight[key as String] = nil
        if let result { cache.setObject(result, forKey: key) }
        return result
    }

    /// A tinted tile shown until artwork arrives, or when an item has none.
    func placeholder(symbol: String, size: CGSize, scale: CGFloat, shape: CarPlayArtworkShape = .square) -> UIImage {
        let key = "\(symbol)|\(Int(size.width))x\(Int(size.height))|\(scale)|\(shape)"
        if let image = placeholders[key] { return image }
        let format = UIGraphicsImageRendererFormat()
        format.scale = scale
        let image = UIGraphicsImageRenderer(size: size, format: format).image { context in
            let rect = CGRect(origin: .zero, size: size)
            if shape == .circle {
                UIBezierPath(ovalIn: rect).addClip()
            }
            let colors = [
                UIColor(red: 0.20, green: 0.18, blue: 0.32, alpha: 1).cgColor,
                UIColor(red: 0.09, green: 0.09, blue: 0.14, alpha: 1).cgColor,
            ] as CFArray
            if let gradient = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors, locations: [0, 1]) {
                context.cgContext.drawLinearGradient(
                    gradient,
                    start: .zero,
                    end: CGPoint(x: size.width, y: size.height),
                    options: []
                )
            }
            let configuration = UIImage.SymbolConfiguration(pointSize: min(size.width, size.height) * 0.38, weight: .semibold)
            if let glyph = UIImage(systemName: symbol, withConfiguration: configuration)?
                .withTintColor(UIColor.white.withAlphaComponent(0.85), renderingMode: .alwaysOriginal) {
                let origin = CGPoint(x: (size.width - glyph.size.width) / 2, y: (size.height - glyph.size.height) / 2)
                glyph.draw(at: origin)
            }
        }
        placeholders[key] = image
        return image
    }

    /// A coloured symbol tile for library shortcuts such as Liked songs.
    func symbolTile(symbol: String, top: UIColor, bottom: UIColor, size: CGSize, scale: CGFloat) -> UIImage {
        let key = "tile|\(symbol)|\(top)|\(Int(size.width))|\(scale)"
        if let image = placeholders[key] { return image }
        let format = UIGraphicsImageRendererFormat()
        format.scale = scale
        let image = UIGraphicsImageRenderer(size: size, format: format).image { context in
            let colors = [top.cgColor, bottom.cgColor] as CFArray
            if let gradient = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors, locations: [0, 1]) {
                context.cgContext.drawLinearGradient(
                    gradient,
                    start: .zero,
                    end: CGPoint(x: size.width, y: size.height),
                    options: []
                )
            }
            let configuration = UIImage.SymbolConfiguration(pointSize: min(size.width, size.height) * 0.42, weight: .bold)
            if let glyph = UIImage(systemName: symbol, withConfiguration: configuration)?
                .withTintColor(.white, renderingMode: .alwaysOriginal) {
                glyph.draw(at: CGPoint(x: (size.width - glyph.size.width) / 2, y: (size.height - glyph.size.height) / 2))
            }
        }
        placeholders[key] = image
        return image
    }

    private func cacheKey(_ url: String, _ size: CGSize, _ shape: CarPlayArtworkShape) -> NSString {
        "\(url)|\(Int(size.width))x\(Int(size.height))|\(shape)" as NSString
    }

    nonisolated private static func data(for url: String) async -> Data? {
        if url.hasPrefix("/") {
            return FileManager.default.contents(atPath: url)
        }
        guard let resolved = URL(string: url) else { return nil }
        if resolved.isFileURL {
            return FileManager.default.contents(atPath: resolved.path)
        }
        var request = URLRequest(url: resolved)
        request.timeoutInterval = 15
        guard let (data, response) = try? await URLSession.shared.data(for: request),
              (response as? HTTPURLResponse).map({ (200..<300).contains($0.statusCode) }) ?? true else { return nil }
        return data
    }

    nonisolated private static func fill(_ source: CGSize, into target: CGSize) -> CGSize {
        guard source.width > 0, source.height > 0 else { return target }
        let ratio = max(target.width / source.width, target.height / source.height)
        return CGSize(width: (source.width * ratio).rounded(), height: (source.height * ratio).rounded())
    }

    nonisolated private static func render(_ image: UIImage, size: CGSize, scale: CGFloat, shape: CarPlayArtworkShape) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = scale
        format.opaque = false
        return UIGraphicsImageRenderer(size: size, format: format).image { _ in
            let rect = CGRect(origin: .zero, size: size)
            if shape == .circle {
                UIBezierPath(ovalIn: rect).addClip()
            }
            // Center-crop so wide video thumbnails fill square tiles.
            let drawSize = fill(image.size, into: size)
            image.draw(in: CGRect(
                x: (size.width - drawSize.width) / 2,
                y: (size.height - drawSize.height) / 2,
                width: drawSize.width,
                height: drawSize.height
            ))
        }
    }
}
