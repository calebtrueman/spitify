import Foundation
import Observation

/// "Add from Spotify": Spotify only supplies the list of songs. The playlist is rebuilt as an ordinary
/// Spitify playlist (name, description, cover and songs in Spotify's order), so it's simply yours and
/// library sync carries it to linked devices like any other playlist. Importing the same link again
/// updates that playlist instead of adding another.
@MainActor @Observable
final class SpotifyImport {
    static let shared = SpotifyImport()
    static let maxRunning = 4

    typealias Resolve = @MainActor (SharedTrack) async throws -> Song
    typealias Cover = @MainActor (String) async -> Data?

    struct Job: Equatable {
        var done = 0
        var total = 0
        var finished = false
        var playlistID: String?
        var unmatched = 0
    }

    struct Result: Equatable {
        var playlistID: String
        var added: Int
        var unmatched: [SharedTrack]
    }

    /// Imports running or finished this session, by source (see `sourceKey`).
    private(set) var jobs: [String: Job] = [:]
    /// Source → local playlist id.
    @ObservationIgnored private var sources: [String: String]
    /// Source → how many times a migration was put off because most songs couldn't be matched.
    @ObservationIgnored private var attempts: [String: Int]
    @ObservationIgnored private let storageName: String

    init(storageName: String = "spotifyImports") {
        self.storageName = storageName
        sources = Store.load([String: String].self, storageName) ?? [:]
        attempts = Store.load([String: Int].self, storageName + "Attempts") ?? [:]
    }

    private var migratedKey: String { storageName + "Migrated" }
    var migrated: Bool { UserDefaults.standard.bool(forKey: migratedKey) }

    /// The same Spotify playlist whatever form its link took.
    static func sourceKey(_ playlist: SharedPlaylist) -> String {
        if let url = playlist.sourceURL, let id = SpotifyPlaylists.playlistID(url) { return "spotify:" + id }
        if playlist.id.hasPrefix("spotify-") { return "spotify:" + playlist.id.dropFirst(8) }
        return playlist.sourceURL ?? "playlist:" + playlist.key
    }

    /// The library playlist made from this Spotify playlist, while it still exists.
    func playlistID(for playlist: SharedPlaylist, library: LibraryStore) -> String? {
        guard let id = sources[Self.sourceKey(playlist)], library.playlists.contains(where: { $0.id == id }) else { return nil }
        return id
    }

    /// Starts an import that keeps running if the screen closes; progress is in `jobs`.
    func start(_ playlist: SharedPlaylist, app: AppModel) {
        let key = Self.sourceKey(playlist)
        guard jobs[key].map({ $0.finished }) ?? true else { return }
        jobs[key] = Job(total: playlist.tracks.count)
        PlaylistMatches.shared.retry(playlist.tracks)
        Task { _ = await run(playlist, library: app.library) { try await Self.resolveAndSave($0, app: app) } }
    }

    /// Matches every song (a local copy, else a catalogue stream; at most 4 at a time), then creates or
    /// updates the library playlist with the matched songs in Spotify's order. With `deferring`, nothing
    /// changes and nil is returned when most songs couldn't be matched (probably offline).
    @discardableResult
    func run(_ playlist: SharedPlaylist, library: LibraryStore, deferring: Bool = false,
             cover: @escaping Cover = { await HTTP.get($0) }, resolve: @escaping Resolve) async -> Result? {
        let key = Self.sourceKey(playlist)
        let tracks = playlist.tracks
        jobs[key] = Job(total: tracks.count)
        let songs = await Self.match(tracks, resolve: resolve) { [weak self] done in self?.jobs[key]?.done = done }
        let found = songs.compactMap { $0 }
        if deferring, !tracks.isEmpty, found.count * 2 < tracks.count, attempts[key, default: 0] < 3 {
            attempts[key, default: 0] += 1; Store.save(attempts, storageName + "Attempts")
            jobs[key] = nil
            return nil
        }
        let name = String(playlist.name.trimmingCharacters(in: .whitespacesAndNewlines).prefix(200))
        let description = playlist.description.trimmingCharacters(in: .whitespacesAndNewlines)
        let id: String
        if let existing = sources[key], let i = library.playlists.firstIndex(where: { $0.id == existing }) {
            id = existing
            var updated = library.playlists[i]
            if !name.isEmpty { updated.name = name }
            updated.description = description.isEmpty ? nil : description
            updated.songIds = found.map(\.id); updated.updatedAt = Date()
            if updated != library.playlists[i] { library.playlists[i] = updated }
        } else {
            id = library.createPlaylist(name, songs: found).id
            if !description.isEmpty, let i = library.playlists.firstIndex(where: { $0.id == id }) { library.playlists[i].description = description }
        }
        sources[key] = id; Store.save(sources, storageName)
        attempts[key] = nil; Store.save(attempts, storageName + "Attempts")
        if let image = playlist.image, let data = await cover(image) {
            ArtCache.shared.storeCustom(data, key: "playlist:" + id)
            library.artVersion += 1
        }
        let unmatched = zip(tracks, songs).filter { $0.1 == nil }.map(\.0)
        jobs[key] = Job(done: tracks.count, total: tracks.count, finished: true, playlistID: id, unmatched: unmatched.count)
        return Result(playlistID: id, added: found.count, unmatched: unmatched)
    }

    /// Each track's song in order (nil when not found), resolving at most `maxRunning` at a time.
    /// The song for a Spotify track; a stream is also saved to the library, as "Add to playlist" does on every platform.
    static func resolveAndSave(_ track: SharedTrack, app: AppModel) async throws -> Song {
        let song = try await SharedSongMatch.resolve(track, app: app)
        if let stream = app.musicStreams.track(song), !app.musicStreams.savedIDs.contains(stream.id) { app.musicStreams.save([stream]) }
        return song
    }

    static func match(_ tracks: [SharedTrack], resolve: @escaping Resolve, progress: @escaping (Int) -> Void) async -> [Song?] {
        var results = [Song?](repeating: nil, count: tracks.count)
        var next = 0, done = 0
        await withTaskGroup(of: (Int, Song?).self) { group in
            while next < min(maxRunning, tracks.count) {
                let index = next, track = tracks[index]; next += 1
                group.addTask { @MainActor in (index, try? await resolve(track)) }
            }
            while let (index, song) = await group.next() {
                results[index] = song; done += 1; progress(done)
                if next < tracks.count {
                    let i = next, track = tracks[i]; next += 1
                    group.addTask { @MainActor in (i, try? await resolve(track)) }
                }
            }
        }
        return results
    }

    // MARK: Older imports

    /// A playlist saved by "Add from Spotify" before imports became library playlists: owned here,
    /// from a Spotify link, not shared with editors or publicly.
    static func isOldImport(_ playlist: SharedPlaylist, me: String) -> Bool {
        guard playlist.owner == me, !me.isEmpty, playlist.editors.isEmpty, !playlist.isPublic, playlist.kind == "playlist" else { return false }
        return playlist.sourceURL.flatMap(SpotifyPlaylists.playlistID) != nil || playlist.id.hasPrefix("spotify-") || playlist.sourceName == "Spotify"
    }

    /// Once, after the library and saved shared playlists have loaded: turns each older Spotify import
    /// into a library playlist (same name, cover and order) and removes the shared copy.
    func migrate(app: AppModel, cover: @escaping Cover = { await HTTP.get($0) }, resolve: Resolve? = nil) async {
        guard !migrated, app.library.loaded else { return }
        let social = app.social
        let me = social.publicKey
        guard !me.isEmpty else { return }
        let resolver: Resolve = resolve ?? { try await Self.resolveAndSave($0, app: app) }
        var waiting = false
        for playlist in social.state.playlists.values.filter({ Self.isOldImport($0, me: me) }).sorted(by: { $0.updatedAt < $1.updatedAt }) {
            PlaylistMatches.shared.retry(playlist.tracks)
            guard await run(playlist, library: app.library, deferring: true, cover: cover, resolve: resolver) != nil else { waiting = true; continue }
            social.remove(playlist)
        }
        if !waiting { UserDefaults.standard.set(true, forKey: migratedKey) }
    }
}
