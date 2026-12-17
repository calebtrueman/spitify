import XCTest
@testable import Spitify

final class SearchAndAlbumTests: XCTestCase {
    func testBlankAlbumIsShownAsUnknownAlbum() {
        var song = Song(id: "file", title: "Style", artist: "Taylor Swift", album: "", albumArtist: "Taylor Swift", durationMs: 231000, track: 3, disc: 1, year: 2014, location: "Style.flac", kind: .file, dateAdded: Date(), sizeBytes: 100, fileExtension: "flac")
        XCTAssertEqual(Library.build([song]).albums.first?.title, "Unknown album")
        song.album = "1989"
        XCTAssertEqual(Library.build([song]).albums.first?.title, "1989")
    }

    func testExactTitleWinsAndAllQueryWordsMustMatch() {
        XCTAssertGreaterThan(SearchMatch.score("hello", title: "Hello", artist: "Adele")!, SearchMatch.score("hello", title: "Hello Again", artist: "Other")!)
        XCTAssertNotNil(SearchMatch.score("joji high hopes", title: "High Hopes", artist: "Joji, Omar Apollo"))
        XCTAssertNil(SearchMatch.score("joji nectar", title: "High Hopes", artist: "Other"))
        XCTAssertEqual(SearchMatch.score("beyonce", title: "Beyoncé", artist: "Artist"), 1000)
    }
    func testGuestCreditsShareAnAlbumWithoutLosingSongCredits() {
        let credits = ["Joji", "Joji; Omar Apollo", "Joji feat. Diplo", "Joji, Lil Yachty", "Other Artist"]
        let songs = credits.enumerated().map { i, credit in
            Song(id: "\(i)", title: "Track \(i)", artist: credit, album: "Nectar", albumArtist: credit, durationMs: 180000,
                 track: i + 1, disc: 1, year: 2020, location: "Music/Nectar/\(i).flac", kind: .file,
                 dateAdded: Date(), sizeBytes: 100, fileExtension: "flac")
        }
        let library = Library.build(songs)
        XCTAssertEqual(library.albums.count, 2)
        XCTAssertEqual(library.albums.first { $0.artist == "Joji" }?.songs.count, 4)
        for song in songs { XCTAssertEqual(library.songById[song.id]?.artist, song.artist) }
        XCTAssertEqual(Song.albumArtist("Tyler, The Creator"), "Tyler, The Creator")
    }
    @MainActor func testFeaturedArtistsHaveTheirOwnPagesAndRetainCredits() throws {
        let song = Song(id: "file:123", title: "Tomorrow Never Came", artist: "Lana Del Rey, Sean Ono Lennon", album: "Lust for Life", albumArtist: "Lana Del Rey",
                        durationMs: 300000, track: 1, disc: 1, year: 2017, location: "Music/123.flac", kind: .file, dateAdded: Date(), sizeBytes: 100, fileExtension: "flac",
                        artistNames: ["Lana Del Rey", "Sean Ono Lennon"])
        let library = Library.build([song])
        XCTAssertEqual(Set(library.artists.map(\.name)), ["Lana Del Rey"])
        XCTAssertNil(library.artistByName["Sean Ono Lennon"]?.ownCover)
        XCTAssertTrue(library.artistByName["Sean Ono Lennon"]?.albums.isEmpty == true)
        XCTAssertEqual(library.artistByName["Sean Ono Lennon"]?.songs.map(\.id), [song.id])
        XCTAssertEqual(library.albums.first?.artist, "Lana Del Rey")
        XCTAssertEqual(library.songById[song.id]?.artist, song.artist)
    }

    func testOldFilesUseKnownArtistBoundariesWithoutBreakingBandNames() {
        func song(_ id: String, _ artist: String, _ albumArtist: String) -> Song {
            Song(id: id, title: id, artist: artist, album: "Album " + id, albumArtist: albumArtist,
                 durationMs: 180000, track: 1, disc: 1, year: 2020, location: id + ".flac", kind: .file,
                 dateAdded: Date(), sizeBytes: 100, fileExtension: "flac")
        }
        let library = Library.build([
            song("solo", "Lana Del Rey", "Lana Del Rey"),
            song("guest", "Lana Del Rey, Sean Ono Lennon", "Lana Del Rey, Sean Ono Lennon"),
            song("band", "Earth, Wind & Fire", "Earth, Wind & Fire"),
            song("tyler", "Tyler, The Creator", "Tyler, The Creator"),
            song("feature", "Lana Del Rey (feat. Father John Misty)", "Lana Del Rey")
        ])
        XCTAssertEqual(library.artistByName["Lana Del Rey"]?.songs.count, 3)
        XCTAssertNotNil(library.artistByName["Sean Ono Lennon"])
        XCTAssertNotNil(library.artistByName["Father John Misty"])
        XCTAssertNotNil(library.artistByName["Earth, Wind & Fire"])
        XCTAssertNotNil(library.artistByName["Tyler, The Creator"])
        XCTAssertNil(library.artistByName["Lana Del Rey, Sean Ono Lennon"])
        XCTAssertEqual(ArtistCredits.names("Broadcast (UK)"), ["Broadcast (UK)"])
        XCTAssertEqual(ArtistCredits.names("Simon & Garfunkel"), ["Simon & Garfunkel"])
        XCTAssertEqual(library.songById["guest"]?.artist, "Lana Del Rey, Sean Ono Lennon")
    }
}
