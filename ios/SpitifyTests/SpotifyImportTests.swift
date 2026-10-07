import XCTest
import UIKit
@testable import Spitify

@MainActor final class SpotifyImportTests: XCTestCase {
    private func stream(_ n: Int, _ title: String) -> Song {
        MusicStreams.song(OnlineTrack(id: "77\(n)", title: title, artist: "Import Artist", album: "Album", releaseID: "", durationMs: 1000,
                                      trackNumber: 1, discNumber: 1, artwork: nil, playable: true))
    }

    private func cover() -> Data {
        UIGraphicsImageRenderer(size: CGSize(width: 20, height: 20)).image { c in UIColor.red.setFill(); c.fill(CGRect(x: 0, y: 0, width: 20, height: 20)) }.pngData()!
    }

    func testImportBuildsALibraryPlaylistInSpotifyOrderAndReimportUpdatesIt() async throws {
        let app = AppModel()
        let importer = SpotifyImport(storageName: "testSpotifyImport-" + UUID().uuidString)
        let spotifyID = String(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(22))
        let titles = (0..<12).map { "Song \($0)" }
        var playlist = SharedPlaylist(id: "spotify-" + spotifyID, owner: String(repeating: "a", count: 64), name: "Driving test", description: "Road songs",
                                      image: "https://i.scdn.co/image/test", sourceURL: "https://open.spotify.com/playlist/" + spotifyID, sourceName: "Spotify",
                                      tracks: titles.enumerated().map { SharedTrack(id: "spotify:\(spotifyID):\($0.offset)", title: $0.element, artist: "Import Artist") })
        var running = 0, most = 0
        let missing: Set<String> = ["Song 3", "Song 8"]
        let resolve: SpotifyImport.Resolve = { track in
            running += 1; most = max(most, running); defer { running -= 1 }
            // Later songs finish first, so order must come from Spotify, not from completion.
            let n = Int(track.title.dropFirst(5))!
            try await Task.sleep(for: .milliseconds(5 * (12 - n)))
            if missing.contains(track.title) { throw MusicSourceError.message("Not found") }
            return self.stream(n, track.title)
        }
        let firstResult = await importer.run(playlist, library: app.library, cover: { _ in self.cover() }, resolve: resolve)
        let first = try XCTUnwrap(firstResult)
        addTeardownBlock { @MainActor in app.library.deletePlaylist(first.playlistID) }
        XCTAssertLessThanOrEqual(most, 4)
        XCTAssertEqual(first.added, 10)
        XCTAssertEqual(first.unmatched.map(\.title), ["Song 3", "Song 8"])
        let created = try XCTUnwrap(app.library.playlists.first { $0.id == first.playlistID })
        XCTAssertEqual(created.name, "Driving test")
        XCTAssertEqual(created.description, "Road songs")
        XCTAssertEqual(created.songIds, titles.enumerated().filter { !missing.contains($0.element) }.map { "stream:77\($0.offset)" })
        XCTAssertNotNil(app.library.playlistArtworkKey(first.playlistID))
        let job = try XCTUnwrap(importer.jobs[SpotifyImport.sourceKey(playlist)])
        XCTAssertTrue(job.finished); XCTAssertEqual(job.unmatched, 2); XCTAssertEqual(job.playlistID, first.playlistID)
        XCTAssertEqual(importer.playlistID(for: playlist, library: app.library), first.playlistID)

        // The same link again (another form of it, songs changed): that playlist is updated, not duplicated.
        let count = app.library.playlists.count
        playlist.sourceURL = "https://open.spotify.com/intl-de/playlist/" + spotifyID
        playlist.name = "Driving test 2"
        playlist.tracks = Array(playlist.tracks.reversed().prefix(3))
        let secondResult = await importer.run(playlist, library: app.library, cover: { _ in nil }, resolve: resolve)
        let second = try XCTUnwrap(secondResult)
        XCTAssertEqual(second.playlistID, first.playlistID)
        XCTAssertEqual(app.library.playlists.count, count)
        let updated = try XCTUnwrap(app.library.playlists.first { $0.id == first.playlistID })
        XCTAssertEqual(updated.name, "Driving test 2")
        XCTAssertEqual(updated.songIds, ["stream:7711", "stream:7710", "stream:779"])
    }

    func testOlderSpotifyImportsBecomeLibraryPlaylistsOnce() async throws {
        let app = AppModel()
        try app.social.prepare()
        await app.library.scan()
        let me = app.social.publicKey
        let storage = "testSpotifyMigration-" + UUID().uuidString
        let importer = SpotifyImport(storageName: storage)
        let spotifyID = String(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(22))
        let name = "Jonah and Lily " + UUID().uuidString.prefix(6)
        let old = SharedPlaylist(id: "spotify-" + spotifyID, owner: me, name: name, image: "https://i.scdn.co/image/old",
                                 sourceURL: "https://open.spotify.com/playlist/" + spotifyID, sourceName: "Spotify",
                                 tracks: (0..<5).map { SharedTrack(id: "spotify:\(spotifyID):\($0)", title: "Song \($0)", artist: "Import Artist") })
        var shared = old; shared.id = "spotify-shared-" + UUID().uuidString.prefix(8); shared.editors = [String(repeating: "b", count: 64)]
        var other = old; other.id = UUID().uuidString.lowercased(); other.sourceURL = nil; other.sourceName = nil; other.name = "Made here"
        try app.social.save(old); try app.social.save(shared); try app.social.save(other)
        addTeardownBlock { @MainActor in
            for p in [old, shared, other] { app.social.remove(p) }
            for p in app.library.playlists where p.name == name { app.library.deletePlaylist(p.id) }
            UserDefaults.standard.removeObject(forKey: storage + "Migrated")
        }
        XCTAssertTrue(SpotifyImport.isOldImport(old, me: me))
        XCTAssertFalse(SpotifyImport.isOldImport(shared, me: me))
        XCTAssertFalse(SpotifyImport.isOldImport(other, me: me))

        // Offline: nothing matches, so nothing changes and it's tried again later.
        await importer.migrate(app: app, cover: { _ in nil }, resolve: { _ in throw MusicSourceError.message("offline") })
        XCTAssertNotNil(app.social.state.playlists[old.key])
        XCTAssertFalse(importer.migrated)
        XCTAssertFalse(app.library.playlists.contains { $0.name == name })

        await importer.migrate(app: app, cover: { _ in self.cover() }, resolve: { track in
            if track.title == "Song 2" { throw MusicSourceError.message("Not found") }
            return self.stream(Int(track.title.dropFirst(5))!, track.title)
        })
        XCTAssertTrue(importer.migrated)
        XCTAssertNil(app.social.state.playlists[old.key])
        XCTAssertNotNil(app.social.state.playlists[shared.key])
        XCTAssertNotNil(app.social.state.playlists[other.key])
        let converted = try XCTUnwrap(app.library.playlists.first { $0.name == name })
        XCTAssertEqual(converted.songIds, ["stream:770", "stream:771", "stream:773", "stream:774"])
        XCTAssertNotNil(app.library.playlistArtworkKey(converted.id))
        XCTAssertEqual(importer.playlistID(for: old, library: app.library), converted.id)

        // Once only.
        try app.social.save(old)
        await importer.migrate(app: app, cover: { _ in nil }, resolve: { _ in XCTFail("migrated again"); throw MusicSourceError.message("") })
        XCTAssertNotNil(app.social.state.playlists[old.key])
        XCTAssertEqual(app.library.playlists.filter { $0.name == name }.count, 1)
    }

    // MARK: Full details for synced streams

    private func sparse(_ id: String, release: String = "") -> OnlineTrack {
        OnlineTrack(id: id, title: "Synced " + id, artist: "Sync Band", album: "", releaseID: release, durationMs: 200_000,
                    trackNumber: 0, discNumber: 1, artwork: nil, playable: true)
    }
    private func full(_ id: String, release: String, number: Int) -> OnlineTrack {
        OnlineTrack(id: id, title: "Synced " + id, artist: "Sync Band", album: "The Album", releaseID: release, durationMs: 200_000,
                    trackNumber: number, discNumber: 1, artwork: "https://example.com/\(release).jpg", playable: true,
                    albumArtist: "Sync Band", artistNames: ["Sync Band"])
    }

    func testSyncedStreamsGetTheirAlbumOnceAndFullDetailsWin() async throws {
        let streams = MusicStreams(storageName: "testDetails-" + UUID().uuidString)
        var albumCalls: [String] = [], searches: [String] = []
        var clock = Date()
        var searchFails = true
        let details = StreamDetails(streams: streams, album: { release in
            albumCalls.append(release)
            try await Task.sleep(for: .milliseconds(20))
            return [self.full("101", release: release, number: 1), self.full("102", release: release, number: 2)]
        }, search: { query in
            searches.append(query)
            if searchFails { throw MusicSourceError.message("offline") }
            return [self.full("999", release: "5", number: 3), self.full("201", release: "5", number: 4)]
        }, now: { clock })
        var changes = 0
        details.onChanged = { changes += 1 }

        streams.register(sparse("101", release: "55")); streams.register(sparse("102", release: "55"))
        details.request("101"); details.request("102"); details.request("101")
        await details.idle()
        XCTAssertEqual(albumCalls, ["55"], "one lookup serves every song on the album")
        let one = try XCTUnwrap(streams.tracks["101"]), two = try XCTUnwrap(streams.tracks["102"])
        XCTAssertEqual(one.album, "The Album"); XCTAssertEqual(one.artwork, "https://example.com/55.jpg"); XCTAssertEqual(one.trackNumber, 1)
        XCTAssertEqual(two.trackNumber, 2); XCTAssertEqual(two.albumArtist, "Sync Band")
        XCTAssertEqual(changes, 2)
        let song = try XCTUnwrap(streams.lookup("stream:101"))
        XCTAssertEqual(song.album, "The Album"); XCTAssertEqual(song.artURL, "https://example.com/55.jpg")

        // A sparse copy registered later (another sync, a shared playlist) doesn't undo the full details.
        var again = sparse("101", release: ""); again.album = "Tagged album"
        streams.register(again)
        XCTAssertEqual(streams.tracks["101"]?.album, "The Album")
        XCTAssertEqual(streams.tracks["101"]?.artwork, "https://example.com/55.jpg")
        XCTAssertEqual(streams.tracks["101"]?.trackNumber, 1)
        details.request("101")
        await details.idle()
        XCTAssertEqual(albumCalls.count, 1, "streams with a cover and album are skipped")

        // No release: a search matched by id. A failure isn't repeated for an hour.
        streams.register(sparse("201"))
        details.request("201"); await details.idle()
        XCTAssertEqual(searches, ["Synced 201 Sync Band"])
        searchFails = false
        details.request("201"); await details.idle()
        XCTAssertEqual(searches.count, 1)
        clock = clock.addingTimeInterval(3601)
        details.request("201"); await details.idle()
        XCTAssertEqual(searches.count, 2)
        XCTAssertEqual(streams.tracks["201"]?.album, "The Album")
        XCTAssertEqual(streams.tracks["201"]?.trackNumber, 4)
    }

    func testAtMostFourLookupsRunAtOnce() async {
        let streams = MusicStreams(storageName: "testDetails-" + UUID().uuidString)
        var running = 0, most = 0
        let details = StreamDetails(streams: streams, album: { _ in [] }, search: { query in
            running += 1; most = max(most, running); defer { running -= 1 }
            try await Task.sleep(for: .milliseconds(10))
            let id = String(query.split(separator: " ")[1])
            return [self.full(id, release: "9", number: 1)]
        })
        for n in 300..<320 { streams.register(sparse(String(n))); details.request(String(n)) }
        await details.idle()
        XCTAssertLessThanOrEqual(most, 4)
        XCTAssertTrue((300..<320).allSatisfy { streams.tracks[String($0)]?.album == "The Album" })
    }

    func testSyncHostLooksUpSyncedStreamsAndExistingOnesOnStart() async throws {
        let app = AppModel()
        var looked: [String] = []
        let details = StreamDetails(streams: app.musicStreams, album: { release in looked.append(release); return [] }, search: { query in
            looked.append(query)
            let id = String(query.split(separator: " ").last!)
            return [self.full(id, release: "7", number: 5)]
        })
        let host = AppLibrarySyncHost(app: app, details: details)
        let id = "97\(Int.random(in: 1_000_000...9_999_999))"
        var t = SharedTrack(title: "Synced", artist: id, durationMs: 180_000, sourceID: id); t.id = LibrarySync.trackKey(t)
        addTeardownBlock { @MainActor in if let track = app.musicStreams.tracks[id], app.musicStreams.savedIDs.contains(id) { app.musicStreams.remove([track]) } }
        let engine = LibrarySync(me: String(repeating: "c", count: 64))
        _ = await host.apply([SyncChange(collection: LibrarySync.songs, key: t.id, present: true, value: LibrarySync.trackValue(t))],
                             context: SyncContext(me: engine.me, engine: engine))
        await details.idle()
        XCTAssertEqual(looked, ["Synced " + id])
        XCTAssertEqual(app.musicStreams.tracks[id]?.album, "The Album")
        XCTAssertEqual(app.musicStreams.tracks[id]?.trackNumber, 5)

        // On start: a saved stream still missing its cover is looked up once.
        let other = "96\(Int.random(in: 1_000_000...9_999_999))"
        app.musicStreams.save([OnlineTrack(id: other, title: "Older", artist: other, album: "Kept", releaseID: "", durationMs: 1000,
                                           trackNumber: 0, discNumber: 1, artwork: nil, playable: true)])
        addTeardownBlock { @MainActor in if let track = app.musicStreams.tracks[other] { app.musicStreams.remove([track]) } }
        host.checkExistingStreams(); host.checkExistingStreams()
        await details.idle()
        XCTAssertEqual(looked.filter { $0.hasSuffix(other) }.count, 1)
        XCTAssertEqual(app.musicStreams.tracks[other]?.artwork, "https://example.com/7.jpg")
    }
}
