import CarPlay
import MediaPlayer
import Shared
import UIKit

@MainActor
final class CarPlaySceneDelegate: UIResponder, CPTemplateApplicationSceneDelegate {
    private var dashboard: CarPlayDashboard?

    func templateApplicationScene(
        _ templateApplicationScene: CPTemplateApplicationScene,
        didConnect interfaceController: CPInterfaceController
    ) {
        let dashboard = CarPlayDashboard(interface: interfaceController)
        self.dashboard = dashboard
        dashboard.start()
    }

    func templateApplicationScene(
        _ templateApplicationScene: CPTemplateApplicationScene,
        didDisconnectInterfaceController interfaceController: CPInterfaceController
    ) {
        dashboard?.stop()
        dashboard = nil
    }
}

/// Builds the CarPlay templates: Home, Recently played and Library tabs, collections and Now Playing.
@MainActor
final class CarPlayDashboard: NSObject {
    private let interface: CPInterfaceController
    private let bridge = IosCarPlay.shared
    private let artwork = CarPlayArtwork.shared

    private var labels: CarPlayLabels?
    private var nowPlaying: CarPlayNowPlaying?
    private var homeSignature = ""
    private var homeTask: Task<Void, Never>?
    private var recentsLoaded = false

    private let homeTemplate = CPListTemplate(title: nil, sections: [])
    private let recentsTemplate = CPListTemplate(title: nil, sections: [])
    private let libraryTemplate = CPListTemplate(title: nil, sections: [])
    private let playingItems = NSHashTable<CPListItem>.weakObjects()
    private var remoteTargets: [(MPRemoteCommand, Any)] = []

    init(interface: CPInterfaceController) {
        self.interface = interface
    }

    private var scale: CGFloat {
        max(interface.carTraitCollection.displayScale, 2)
    }

    // MARK: Lifecycle

    func start() {
        guard bridge.isAvailable else {
            showUnavailable()
            return
        }
        homeTemplate.tabImage = UIImage(systemName: "house.fill")
        recentsTemplate.tabImage = UIImage(systemName: "clock.fill")
        libraryTemplate.tabImage = UIImage(systemName: "square.stack.fill")
        for template in [homeTemplate, recentsTemplate, libraryTemplate] {
            if #available(iOS 18.4, *) {
                template.showsSpinnerWhileEmpty = true
            }
        }
        let tabBar = CPTabBarTemplate(templates: [homeTemplate, recentsTemplate, libraryTemplate])
        tabBar.delegate = self
        interface.setRootTemplate(tabBar, animated: false, completion: nil)
        configureNowPlaying()

        bridge.connect(
            onLabels: { [weak self] labels in
                MainActor.assumeIsolated { self?.apply(labels: labels) }
            },
            onHome: { [weak self] sections, loading in
                MainActor.assumeIsolated { self?.renderHome(sections, loading: loading.boolValue) }
            },
            onNowPlaying: { [weak self] state in
                MainActor.assumeIsolated { self?.apply(nowPlaying: state) }
            }
        )
    }

    func stop() {
        homeTask?.cancel()
        CPNowPlayingTemplate.shared.remove(self)
        for (command, target) in remoteTargets {
            command.removeTarget(target)
            command.isEnabled = false
        }
        remoteTargets = []
        bridge.disconnect()
    }

    private func showUnavailable() {
        let template = CPListTemplate(title: nil, sections: [])
        interface.setRootTemplate(template, animated: false, completion: nil)
        bridge.loadLabels { labels in
            MainActor.assumeIsolated {
                template.emptyViewTitleVariants = [labels.error]
            }
        }
    }

    private func apply(labels: CarPlayLabels) {
        self.labels = labels
        homeTemplate.tabTitle = labels.home
        recentsTemplate.tabTitle = labels.recents
        libraryTemplate.tabTitle = labels.library
        for template in [homeTemplate, recentsTemplate, libraryTemplate] {
            template.emptyViewTitleVariants = [labels.loading]
        }
        CPNowPlayingTemplate.shared.upNextTitle = labels.upNext
        loadRecents()
        loadLibrary()
    }

    // MARK: Home

    private func renderHome(_ sections: [CarPlaySection], loading: Bool) {
        if sections.isEmpty {
            homeSignature = ""
            homeTemplate.updateSections([])
            if let labels { homeTemplate.emptyViewTitleVariants = [loading ? labels.loading : labels.empty] }
            return
        }
        let visible = Array(sections.prefix(Int(CPListTemplate.maximumItemCount)))
        let signature = visible.map { "\($0.key)|\($0.title)|" + $0.items.map(\.key).joined(separator: ",") }.joined(separator: ";")
        guard signature != homeSignature else { return }
        homeSignature = signature

        var loaders: [() async -> Void] = []
        let rows: [CPListTemplateItem] = visible.map { section in
            let (row, loader) = imageRow(for: section)
            loaders.append(loader)
            return row
        }
        homeTemplate.updateSections([CPListSection(items: rows)])

        homeTask?.cancel()
        homeTask = Task { @MainActor in
            for loader in loaders {
                if Task.isCancelled { return }
                await loader()
            }
        }
    }

    private func imageRow(for section: CarPlaySection) -> (CPListTemplateItem, () async -> Void) {
        if #available(iOS 26.0, *) {
            return modernImageRow(for: section)
        }
        return legacyImageRow(for: section)
    }

    @available(iOS 26.0, *)
    private func modernImageRow(for section: CarPlaySection) -> (CPListTemplateItem, () async -> Void) {
        let items = section.items
        let row: CPListImageRowItem
        let size: CGSize
        switch section.style {
        case .cards:
            size = CPListImageRowItemCardElement.maximumImageSize
            let elements = items.map { item in
                CPListImageRowItemCardElement(
                    image: placeholder(for: item, size: size),
                    showsImageFullHeight: true,
                    title: item.title,
                    subtitle: item.subtitle,
                    tintColor: nil
                )
            }
            row = CPListImageRowItem(text: section.title, cardElements: elements, allowsMultipleLines: false)
        default:
            size = CPListImageRowItemRowElement.maximumImageSize
            let elements = items.map { item in
                CPListImageRowItemRowElement(
                    image: placeholder(for: item, size: size),
                    title: item.title,
                    subtitle: item.subtitle
                )
            }
            row = CPListImageRowItem(text: section.title, elements: elements, allowsMultipleLines: true)
        }
        row.listImageRowHandler = { [weak self] _, index, completion in
            MainActor.assumeIsolated {
                if items.indices.contains(index) { self?.select(items[index], queueKey: section.key) }
            }
            completion()
        }
        row.handler = { [weak self] _, completion in
            MainActor.assumeIsolated { self?.openSection(section) }
            completion()
        }
        let loader: () async -> Void = { [weak self, weak row] in
            guard let self else { return }
            let images = await self.loadImages(for: items, size: size)
            guard let row else { return }
            let elements = row.elements
            for (index, image) in images.enumerated() where elements.indices.contains(index) {
                if let image { elements[index].image = image }
            }
            row.elements = elements
        }
        return (row, loader)
    }

    private func legacyImageRow(for section: CarPlaySection) -> (CPListTemplateItem, () async -> Void) {
        let items = Array(section.items.prefix(Int(CPMaximumNumberOfGridImages)))
        let size = CPListImageRowItem.maximumImageSize
        let placeholders = items.map { placeholder(for: $0, size: size) }
        let row: CPListImageRowItem
        if #available(iOS 17.4, *) {
            row = CPListImageRowItem(text: section.title, images: placeholders, imageTitles: items.map(\.title))
        } else {
            row = CPListImageRowItem(text: section.title, images: placeholders)
        }
        row.listImageRowHandler = { [weak self] _, index, completion in
            MainActor.assumeIsolated {
                if items.indices.contains(index) { self?.select(items[index], queueKey: section.key) }
            }
            completion()
        }
        row.handler = { [weak self] _, completion in
            MainActor.assumeIsolated { self?.openSection(section) }
            completion()
        }
        let loader: () async -> Void = { [weak self, weak row] in
            guard let self else { return }
            let images = await self.loadImages(for: items, size: size)
            row?.update(zip(images, placeholders).map { $0 ?? $1 })
        }
        return (row, loader)
    }

    private func openSection(_ section: CarPlaySection) {
        let template = CPListTemplate(title: section.title, sections: [listSection(section.items, queueKey: section.key)])
        interface.pushTemplate(template, animated: true, completion: nil)
    }

    // MARK: Recently played

    private func loadRecents() {
        bridge.loadRecents { [weak self] items in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.recentsLoaded = true
                self.recentsTemplate.updateSections(items.isEmpty ? [] : [self.listSection(items, queueKey: self.bridge.recentsQueueKey)])
                if items.isEmpty, let labels = self.labels { self.recentsTemplate.emptyViewTitleVariants = [labels.empty] }
            }
        }
    }

    // MARK: Library

    private func loadLibrary() {
        bridge.loadLibrary { [weak self] playlists in
            MainActor.assumeIsolated { self?.renderLibrary(playlists: playlists) }
        }
    }

    private func renderLibrary(playlists: [CarPlayItem]) {
        guard let labels else { return }
        let tileSize = CPListItem.maximumImageSize
        let shortcuts: [(String, String, UIColor, UIColor, () -> Void)] = [
            (labels.likedSongs, "heart.fill", UIColor(red: 0.98, green: 0.27, blue: 0.45, alpha: 1), UIColor(red: 0.55, green: 0.12, blue: 0.85, alpha: 1), { [weak self] in
                guard let self else { return }
                self.openCollection(self.bridge.likedSongsItem())
            }),
            (labels.downloaded, "arrow.down.circle.fill", UIColor(red: 0.16, green: 0.78, blue: 0.53, alpha: 1), UIColor(red: 0.05, green: 0.42, blue: 0.45, alpha: 1), { [weak self] in
                guard let self else { return }
                self.openCollection(self.bridge.downloadedItem())
            }),
            (labels.albums, "square.stack.fill", UIColor(red: 1.0, green: 0.58, blue: 0.18, alpha: 1), UIColor(red: 0.85, green: 0.22, blue: 0.20, alpha: 1), { [weak self] in
                self?.openAlbums()
            }),
            (labels.artists, "music.mic", UIColor(red: 0.26, green: 0.55, blue: 1.0, alpha: 1), UIColor(red: 0.30, green: 0.20, blue: 0.80, alpha: 1), { [weak self] in
                self?.openArtists()
            }),
        ]

        var sections: [CPListSection] = []
        if #available(iOS 26.0, *), CPListTemplate.maximumHeaderGridButtonCount >= shortcuts.count {
            let gridSize = CPListTemplate.maximumGridButtonImageSize
            libraryTemplate.headerGridButtons = shortcuts.map { title, symbol, top, bottom, action in
                CPGridButton(
                    titleVariants: [title],
                    image: artwork.symbolTile(symbol: symbol, top: top, bottom: bottom, size: gridSize, scale: scale)
                ) { _ in
                    MainActor.assumeIsolated { action() }
                }
            }
        } else {
            let items = shortcuts.map { title, symbol, top, bottom, action -> CPListItem in
                let item = CPListItem(
                    text: title,
                    detailText: nil,
                    image: artwork.symbolTile(symbol: symbol, top: top, bottom: bottom, size: tileSize, scale: scale),
                    accessoryImage: nil,
                    accessoryType: .disclosureIndicator
                )
                item.handler = { _, completion in
                    MainActor.assumeIsolated { action() }
                    completion()
                }
                return item
            }
            sections.append(CPListSection(items: items))
        }
        if !playlists.isEmpty {
            sections.append(collectionSection(playlists, header: labels.playlists))
        }
        libraryTemplate.updateSections(sections)
        if sections.isEmpty { libraryTemplate.emptyViewTitleVariants = [labels.empty] }
    }

    private func openAlbums() {
        guard let labels else { return }
        let template = loadingTemplate(title: labels.albums)
        interface.pushTemplate(template, animated: true, completion: nil)
        bridge.loadAlbums { [weak self, weak template] albums in
            MainActor.assumeIsolated {
                guard let self, let template else { return }
                self.fill(template, with: albums.isEmpty ? [] : [self.collectionSection(albums, header: nil)])
            }
        }
    }

    private func openArtists() {
        guard let labels else { return }
        let template = loadingTemplate(title: labels.artists)
        interface.pushTemplate(template, animated: true, completion: nil)
        bridge.loadArtists { [weak self, weak template] artists in
            MainActor.assumeIsolated {
                guard let self, let template else { return }
                self.fill(template, with: artists.isEmpty ? [] : [self.collectionSection(artists, header: nil)])
            }
        }
    }

    // MARK: Collections

    private func select(_ item: CarPlayItem, queueKey: String?) {
        if item.kind == .song {
            bridge.playSong(key: item.key, queueKey: queueKey)
            showNowPlaying()
        } else {
            openCollection(item)
        }
    }

    private func openCollection(_ item: CarPlayItem) {
        let template = loadingTemplate(title: item.title)
        interface.pushTemplate(template, animated: true, completion: nil)
        bridge.openCollection(key: item.key) { [weak self, weak template] collection in
            MainActor.assumeIsolated {
                guard let self, let template else { return }
                guard let collection else {
                    template.emptyViewTitleVariants = [self.labels?.error ?? ""]
                    if #available(iOS 18.4, *) { template.showsSpinnerWhileEmpty = false }
                    return
                }
                self.render(collection, item: item, in: template)
            }
        }
    }

    private func render(_ collection: CarPlayCollection, item: CarPlayItem, in template: CPListTemplate) {
        guard let labels else { return }
        let songs = collection.songs
        let key = collection.key
        var sections: [CPListSection] = []
        let playAll: () -> Void = { [weak self] in
            self?.bridge.playCollection(key: key, shuffle: false)
            self?.showNowPlaying()
        }
        let shuffleAll: () -> Void = { [weak self] in
            self?.bridge.playCollection(key: key, shuffle: true)
            self?.showNowPlaying()
        }

        if !songs.isEmpty {
            if #available(iOS 26.4, *) {
                let thumbnailSize = CPListItem.maximumImageSize
                let shape: CarPlayArtworkShape = item.kind == .artist ? .circle : .square
                let header = CPListTemplateDetailsHeader(
                    thumbnail: CPThumbnailImage(image: placeholder(for: item, size: thumbnailSize)),
                    title: collection.title,
                    subtitle: collection.subtitle,
                    actionButtons: [
                        actionButton(title: labels.play, symbol: "play.fill", action: playAll),
                        actionButton(title: labels.shuffle, symbol: "shuffle", action: shuffleAll),
                    ]
                )
                header.wantsAdaptiveBackgroundStyle = true
                template.listHeader = header
                let url = collection.artworkUrl
                Task { @MainActor [weak self, weak header] in
                    guard let self,
                          let image = await self.artwork.image(url, size: CGSize(width: 240, height: 240), scale: self.scale, shape: shape)
                    else { return }
                    header?.thumbnail = CPThumbnailImage(image: image)
                }
            } else {
                let play = CPListItem(text: labels.play, detailText: collection.subtitle, image: symbolImage("play.circle.fill"))
                play.handler = { _, completion in
                    MainActor.assumeIsolated { playAll() }
                    completion()
                }
                let shuffle = CPListItem(text: labels.shuffle, detailText: nil, image: symbolImage("shuffle.circle.fill"))
                shuffle.handler = { _, completion in
                    MainActor.assumeIsolated { shuffleAll() }
                    completion()
                }
                sections.append(CPListSection(items: [play, shuffle]))
            }
            sections.append(listSection(songs, queueKey: key, header: labels.songs))
        }
        fill(template, with: sections)
    }

    @available(iOS 26.4, *)
    private func actionButton(title: String, symbol: String, action: @escaping () -> Void) -> CPButton {
        let button = CPButton(image: symbolImage(symbol)) { _ in
            MainActor.assumeIsolated { action() }
        }
        button.title = title
        return button
    }

    private func loadingTemplate(title: String) -> CPListTemplate {
        let template = CPListTemplate(title: title, sections: [])
        if let labels { template.emptyViewTitleVariants = [labels.loading] }
        if #available(iOS 18.4, *) { template.showsSpinnerWhileEmpty = true }
        return template
    }

    private func fill(_ template: CPListTemplate, with sections: [CPListSection]) {
        if #available(iOS 18.4, *) { template.showsSpinnerWhileEmpty = false }
        if sections.isEmpty, let labels { template.emptyViewTitleVariants = [labels.empty] }
        template.updateSections(sections)
    }

    // MARK: List building

    private func listSection(_ items: [CarPlayItem], queueKey: String?, header: String? = nil) -> CPListSection {
        let size = CPListItem.maximumImageSize
        let visible = Array(items.prefix(Int(CPListTemplate.maximumItemCount)))
        let rows = visible.map { item -> CPListItem in
            let shape: CarPlayArtworkShape = item.kind == .artist ? .circle : .square
            let row = CPListItem(
                text: item.title,
                detailText: item.subtitle,
                image: artwork.cached(item.artworkUrl, size: size, shape: shape) ?? placeholder(for: item, size: size)
            )
            row.isExplicitContent = item.isExplicit
            if item.kind != .song { row.accessoryType = .disclosureIndicator }
            if let songId = item.songId {
                row.userInfo = songId
                row.playingIndicatorLocation = .trailing
                row.isPlaying = songId == nowPlaying?.songId
                playingItems.add(row)
            }
            row.handler = { [weak self] _, completion in
                MainActor.assumeIsolated { self?.select(item, queueKey: queueKey) }
                completion()
            }
            if artwork.cached(item.artworkUrl, size: size, shape: shape) == nil, let url = item.artworkUrl {
                Task { @MainActor [weak self, weak row] in
                    guard let self, let image = await self.artwork.image(url, size: size, scale: self.scale, shape: shape) else { return }
                    row?.setImage(image)
                }
            }
            return row
        }
        return CPListSection(items: rows, header: header, sectionIndexTitle: nil)
    }

    private func collectionSection(_ items: [CarPlayItem], header: String?) -> CPListSection {
        listSection(items, queueKey: nil, header: header)
    }

    private func loadImages(for items: [CarPlayItem], size: CGSize) async -> [UIImage?] {
        let scale = scale
        let tasks = items.map { item in
            Task { @MainActor in
                await CarPlayArtwork.shared.image(
                    item.artworkUrl,
                    size: size,
                    scale: scale,
                    shape: item.kind == .artist ? .circle : .square
                )
            }
        }
        var images: [UIImage?] = []
        for task in tasks {
            images.append(await task.value)
        }
        return images
    }

    private func placeholder(for item: CarPlayItem, size: CGSize) -> UIImage {
        switch item.kind {
        case .artist:
            return artwork.placeholder(symbol: "music.mic", size: size, scale: scale, shape: .circle)
        case .album:
            return artwork.placeholder(symbol: "square.stack.fill", size: size, scale: scale)
        case .playlist:
            return artwork.placeholder(symbol: "music.note.list", size: size, scale: scale)
        case .liked:
            return artwork.symbolTile(
                symbol: "heart.fill",
                top: UIColor(red: 0.98, green: 0.27, blue: 0.45, alpha: 1),
                bottom: UIColor(red: 0.55, green: 0.12, blue: 0.85, alpha: 1),
                size: size,
                scale: scale
            )
        case .downloaded:
            return artwork.symbolTile(
                symbol: "arrow.down.circle.fill",
                top: UIColor(red: 0.16, green: 0.78, blue: 0.53, alpha: 1),
                bottom: UIColor(red: 0.05, green: 0.42, blue: 0.45, alpha: 1),
                size: size,
                scale: scale
            )
        default:
            return artwork.placeholder(symbol: "music.note", size: size, scale: scale)
        }
    }

    private func symbolImage(_ name: String) -> UIImage {
        let configuration = UIImage.SymbolConfiguration(pointSize: 28, weight: .semibold)
        return UIImage(systemName: name, withConfiguration: configuration) ?? UIImage()
    }

    // MARK: Now Playing

    private func configureNowPlaying() {
        let template = CPNowPlayingTemplate.shared
        template.isUpNextButtonEnabled = true
        template.isAlbumArtistButtonEnabled = false
        template.add(self)
        // The system shuffle and repeat buttons read their state from these commands.
        let center = MPRemoteCommandCenter.shared()
        let shuffleTarget = center.changeShuffleModeCommand.addTarget { [weak self] event in
            guard let event = event as? MPChangeShuffleModeCommandEvent else { return .commandFailed }
            let enabled = event.shuffleType != .off
            Task { @MainActor in self?.bridge.setShuffle(enabled: enabled) }
            return .success
        }
        let repeatTarget = center.changeRepeatModeCommand.addTarget { [weak self] event in
            guard let event = event as? MPChangeRepeatModeCommandEvent else { return .commandFailed }
            let mode = Self.repeatMode(event.repeatType)
            Task { @MainActor in self?.bridge.setRepeatMode(mode: mode) }
            return .success
        }
        center.changeShuffleModeCommand.isEnabled = true
        center.changeRepeatModeCommand.isEnabled = true
        remoteTargets = [(center.changeShuffleModeCommand, shuffleTarget), (center.changeRepeatModeCommand, repeatTarget)]
        updateNowPlayingButtons()
    }

    nonisolated private static func repeatMode(_ type: MPRepeatType) -> Int32 {
        switch type {
        case .all: 1
        case .one: 2
        default: 0
        }
    }

    /// Thin template glyphs sized like the system Now Playing buttons.
    private func nowPlayingSymbol(_ name: String) -> UIImage {
        let canvas = CPNowPlayingButtonMaximumImageSize
        let configuration = UIImage.SymbolConfiguration(pointSize: canvas.height * 0.5, weight: .regular)
        guard let glyph = UIImage(systemName: name, withConfiguration: configuration) else { return UIImage() }
        let format = UIGraphicsImageRendererFormat()
        format.scale = scale
        let image = UIGraphicsImageRenderer(size: canvas, format: format).image { _ in
            glyph.withTintColor(.white, renderingMode: .alwaysOriginal).draw(at: CGPoint(
                x: (canvas.width - glyph.size.width) / 2,
                y: (canvas.height - glyph.size.height) / 2
            ))
        }
        return image.withRenderingMode(.alwaysTemplate)
    }

    private func apply(nowPlaying state: CarPlayNowPlaying) {
        let changedSong = state.songId != nowPlaying?.songId
        nowPlaying = state
        updateNowPlayingButtons()
        if changedSong {
            for case let row in playingItems.allObjects {
                row.isPlaying = (row.userInfo as? String) == state.songId
            }
        }
    }

    private func updateNowPlayingButtons() {
        let state = nowPlaying
        let isShuffled = state?.isShuffled == true
        let repeatMode = state?.repeatMode ?? 0
        let center = MPRemoteCommandCenter.shared()
        center.changeShuffleModeCommand.currentShuffleType = isShuffled ? .items : .off
        center.changeRepeatModeCommand.currentRepeatType = repeatMode == 2 ? .one : repeatMode == 1 ? .all : .off
        // Both setters are idempotent, so a tap that also arrives as a remote command changes the mode once.
        let shuffle = CPNowPlayingShuffleButton { [weak self] _ in
            MainActor.assumeIsolated { self?.bridge.setShuffle(enabled: !isShuffled) }
        }
        let repeatButton = CPNowPlayingRepeatButton { [weak self] _ in
            MainActor.assumeIsolated { self?.bridge.setRepeatMode(mode: (repeatMode + 1) % 3) }
        }
        let like = CPNowPlayingImageButton(image: nowPlayingSymbol(state?.isLiked == true ? "heart.fill" : "heart")) { [weak self] _ in
            MainActor.assumeIsolated { self?.bridge.toggleLike() }
        }
        like.isEnabled = state?.songId != nil
        let radio = CPNowPlayingImageButton(image: nowPlayingSymbol("dot.radiowaves.left.and.right")) { [weak self] _ in
            MainActor.assumeIsolated { self?.bridge.startRadio() }
        }
        radio.isEnabled = state?.songId != nil
        CPNowPlayingTemplate.shared.updateNowPlayingButtons([shuffle, repeatButton, like, radio])
        CPNowPlayingTemplate.shared.isUpNextButtonEnabled = (state?.queueSize ?? 0) > 1
    }

    private func showNowPlaying() {
        guard interface.topTemplate !== CPNowPlayingTemplate.shared else { return }
        if interface.templates.contains(where: { $0 === CPNowPlayingTemplate.shared }) {
            interface.pop(to: CPNowPlayingTemplate.shared, animated: true, completion: nil)
        } else {
            interface.pushTemplate(CPNowPlayingTemplate.shared, animated: true, completion: nil)
        }
    }

    private func showQueue() {
        guard let queue = bridge.queue(), let labels else { return }
        let size = CPListItem.maximumImageSize
        let current = Int(queue.currentIndex)
        let first = Int(queue.firstIndex)
        let rows = queue.items.prefix(Int(CPListTemplate.maximumItemCount)).enumerated().map { offset, item -> CPListItem in
            let row = CPListItem(
                text: item.title,
                detailText: item.subtitle,
                image: artwork.cached(item.artworkUrl, size: size) ?? placeholder(for: item, size: size)
            )
            row.isExplicitContent = item.isExplicit
            row.playingIndicatorLocation = .trailing
            row.isPlaying = first + offset == current
            let index = Int32(first + offset)
            row.handler = { [weak self] _, completion in
                MainActor.assumeIsolated {
                    self?.bridge.playQueueIndex(index: index)
                    self?.showNowPlaying()
                }
                completion()
            }
            if let url = item.artworkUrl, artwork.cached(url, size: size) == nil {
                Task { @MainActor [weak self, weak row] in
                    guard let self, let image = await self.artwork.image(url, size: size, scale: self.scale) else { return }
                    row?.setImage(image)
                }
            }
            return row
        }
        let template = CPListTemplate(title: queue.title ?? labels.upNext, sections: [CPListSection(items: Array(rows))])
        interface.pushTemplate(template, animated: true, completion: nil)
    }
}

extension CarPlayDashboard: CPTabBarTemplateDelegate {
    nonisolated func tabBarTemplate(_ tabBarTemplate: CPTabBarTemplate, didSelect selectedTemplate: CPTemplate) {
        MainActor.assumeIsolated {
            if selectedTemplate === recentsTemplate, recentsLoaded {
                loadRecents()
            } else if selectedTemplate === libraryTemplate {
                loadLibrary()
            } else if selectedTemplate === homeTemplate {
                bridge.refreshHome()
            }
        }
    }
}

extension CarPlayDashboard: CPNowPlayingTemplateObserver {
    nonisolated func nowPlayingTemplateUpNextButtonTapped(_ nowPlayingTemplate: CPNowPlayingTemplate) {
        MainActor.assumeIsolated { showQueue() }
    }
}
