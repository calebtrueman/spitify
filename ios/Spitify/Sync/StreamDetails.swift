import Foundation

/// docs/library-sync.md, "Full details for synced streams": a stream added for a song from another
/// device often has only a title, an artist and a catalogue id. Its album, cover, credits and track
/// number are fetched in the background (album by release id, remembered for the session; otherwise a
/// search matched by id) and registered, so `MusicStreams` merges them in.
@MainActor
final class StreamDetails {
    typealias AlbumLookup = @MainActor (String) async throws -> [OnlineTrack]
    typealias SearchLookup = @MainActor (String) async throws -> [OnlineTrack]

    static let maxRunning = 4
    static let retryAfter: TimeInterval = 3600

    /// Called after a lookup changed a stream (the library rebuilds its album and artist pages).
    var onChanged: (() -> Void)?

    private let streams: MusicStreams
    private let album: AlbumLookup
    private let search: SearchLookup
    private let now: () -> Date
    private var albums: [String: Task<[OnlineTrack], Error>] = [:]
    private var failed: [String: Date] = [:]
    /// Looked up this session (even if the catalogue had no cover either), so it isn't repeated.
    private var checked = Set<String>()
    private var queued = Set<String>()
    private var queue: [String] = []
    private(set) var running = 0
    private var waiters: [CheckedContinuation<Void, Never>] = []

    init(streams: MusicStreams,
         album: @escaping AlbumLookup = { try await MonochromeClient().albumTracks($0) },
         search: @escaping SearchLookup = { try await MonochromeClient().search($0) },
         now: @escaping () -> Date = Date.init) {
        self.streams = streams; self.album = album; self.search = search; self.now = now
    }

    /// True when a stream still lacks a cover or an album.
    static func needsDetails(_ track: OnlineTrack) -> Bool {
        track.artwork?.isEmpty != false || track.album.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    /// Fetches the full details of a catalogue stream (its id, without "stream:") when it needs them.
    func request(_ id: String) {
        guard MonochromeClient.id(id) != nil, let track = streams.tracks[id], Self.needsDetails(track),
              !checked.contains(id), !queued.contains(id) else { return }
        if let at = failed[id], now().timeIntervalSince(at) < Self.retryAfter { return }
        queued.insert(id); queue.append(id); pump()
    }

    /// Waits until every requested lookup has finished (tests).
    func idle() async {
        if running == 0 && queue.isEmpty { return }
        await withCheckedContinuation { waiters.append($0) }
    }

    private func pump() {
        while running < Self.maxRunning, !queue.isEmpty {
            let id = queue.removeFirst()
            running += 1
            Task { [weak self] in
                guard let self else { return }
                await self.lookup(id)
                self.queued.remove(id); self.running -= 1
                self.pump()
                if self.running == 0 && self.queue.isEmpty { let w = self.waiters; self.waiters = []; w.forEach { $0.resume() } }
            }
        }
    }

    private func lookup(_ id: String) async {
        guard let track = streams.tracks[id] else { return }
        var full: OnlineTrack?
        if let release = MonochromeClient.id(track.releaseID) {
            full = (try? await albumTracks(release))?.first { $0.id == id }
        }
        if full == nil {
            let query = (track.title + " " + track.artist).trimmingCharacters(in: .whitespacesAndNewlines)
            if let results = try? await search(query) { full = results.first { $0.id == id } }
        }
        guard let full else { failed[id] = now(); return }
        failed[id] = nil; checked.insert(id)
        let before = streams.tracks[id]
        streams.register(Self.merged(streams.tracks[id] ?? track, full))
        if streams.tracks[id] != before { onChanged?() }
    }

    /// One request per album for the session; a failed one is forgotten, so it can be tried again.
    private func albumTracks(_ release: String) async throws -> [OnlineTrack] {
        if let task = albums[release] { return try await task.value }
        let lookup = album
        let task = Task { @MainActor in try await lookup(release) }
        albums[release] = task
        do { return try await task.value } catch { albums[release] = nil; throw error }
    }

    /// The catalogue's details over the stream's, keeping how the stream plays (its audio source).
    static func merged(_ stream: OnlineTrack, _ full: OnlineTrack) -> OnlineTrack {
        var out = stream
        if !full.title.isEmpty { out.title = full.title }
        if !full.artist.isEmpty, full.artist != "Unknown artist" { out.artist = full.artist }
        if !full.album.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { out.album = full.album }
        if !full.releaseID.isEmpty { out.releaseID = full.releaseID }
        if full.durationMs > 0 { out.durationMs = full.durationMs }
        if full.trackNumber > 0 { out.trackNumber = full.trackNumber; out.discNumber = full.discNumber }
        out.artwork = full.artwork ?? out.artwork
        out.albumArtist = full.albumArtist ?? out.albumArtist
        out.artistNames = full.artistNames ?? out.artistNames
        out.explicit = full.explicit ?? out.explicit
        return out
    }
}
