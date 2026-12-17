import XCTest
import UIKit
@testable import Spitify

@MainActor final class SpotifyImportTests: XCTestCase {
    /// A song in the library (imports only ever use songs you have).
    private func local(_ n: Int, _ title: String) -> Song {
        Song(id: "file:Import/77\(n).flac", title: title, artist: "Import Artist", album: "Album", albumArtist: "Import Artist", durationMs: 1000, track: 1, disc: 1,
             year: 0, genre: nil, location: "Import/77\(n).flac", kind: .file, dateAdded: Date(), sizeBytes: 1, fileExtension: "flac")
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
            return self.local(n, track.title)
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
        XCTAssertEqual(created.songIds, titles.enumerated().filter { !missing.contains($0.element) }.map { "file:Import/77\($0.offset).flac" })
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
        XCTAssertEqual(updated.songIds, ["file:Import/7711.flac", "file:Import/7710.flac", "file:Import/779.flac"])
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
            return self.local(Int(track.title.dropFirst(5))!, track.title)
        })
        XCTAssertTrue(importer.migrated)
        XCTAssertNil(app.social.state.playlists[old.key])
        XCTAssertNotNil(app.social.state.playlists[shared.key])
        XCTAssertNotNil(app.social.state.playlists[other.key])
        let converted = try XCTUnwrap(app.library.playlists.first { $0.name == name })
        XCTAssertEqual(converted.songIds, ["file:Import/770.flac", "file:Import/771.flac", "file:Import/773.flac", "file:Import/774.flac"])
        XCTAssertNotNil(app.library.playlistArtworkKey(converted.id))
        XCTAssertEqual(importer.playlistID(for: old, library: app.library), converted.id)

        // Once only.
        try app.social.save(old)
        await importer.migrate(app: app, cover: { _ in nil }, resolve: { _ in XCTFail("migrated again"); throw MusicSourceError.message("") })
        XCTAssertNotNil(app.social.state.playlists[old.key])
        XCTAssertEqual(app.library.playlists.filter { $0.name == name }.count, 1)
    }
}
