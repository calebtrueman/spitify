import XCTest
@testable import Spitify

final class QueueTests: XCTestCase {
    private func song(_ id: String) -> Song {
        Song(id: id, title: id, artist: "Test", album: "Test", albumArtist: "Test", durationMs: 1000,
             track: 1, disc: 1, year: 0, location: "unused.flac", kind: .file,
             dateAdded: Date(timeIntervalSince1970: 0), sizeBytes: 0, fileExtension: "flac")
    }

    @MainActor func testManualPicksPlayBeforeLibraryInAddedOrder() {
        let p = Player()
        p.play([song("A"), song("B"), song("C")], shuffle: false)
        p.addToQueue([song("X")])
        p.addToQueue([song("Y"), song("Z")])
        XCTAssertEqual(p.upNext.map { $0.1.id }, ["X", "Y", "Z", "B", "C"])
        p.next()
        p.addToQueue([song("W")])
        XCTAssertEqual(p.upNext.map { $0.1.id }, ["Y", "Z", "W", "B", "C"])
        p.playNext([song("N")])
        XCTAssertEqual(p.upNext.map { $0.1.id }, ["N", "Y", "Z", "W", "B", "C"])
    }

    @MainActor func testShuffleKeepsManualOrderAndDuplicateSeparateFromLibrary() {
        let p = Player()
        p.play([song("A"), song("B"), song("C")], shuffle: false)
        p.addToQueue([song("B"), song("X")])
        p.toggleShuffle()
        XCTAssertEqual(p.upNext.prefix(2).map { $0.1.id }, ["B", "X"])
        p.toggleShuffle()
        XCTAssertEqual(p.upNext.map { $0.1.id }, ["B", "X", "B", "C"])
        p.next()
        p.toggleShuffle()
        p.toggleShuffle()
        XCTAssertEqual(p.manuallyQueued.map { $0.1.id }, ["X"])
        XCTAssertEqual(p.nextFromSource.map { $0.1.id }, ["A", "B", "C"])
    }

    @MainActor func testRemoveMoveClearAndRestoreKeepManualPicks() {
        let p = Player()
        let songs = ["A", "B", "C", "X", "Y", "Z"].map(song)
        p.play(Array(songs.prefix(3)), shuffle: false)
        p.addToQueue(Array(songs.suffix(3)))
        p.remove(at: 2)
        p.move(from: 2, to: 1)
        XCTAssertEqual(p.manuallyQueued.map { $0.1.id }, ["Z", "X"])
        let restored = Player()
        restored.restore { id in songs.first { $0.id == id } }
        XCTAssertEqual(restored.manuallyQueued.map { $0.1.id }, ["Z", "X"])
        restored.addToQueue([song("Y")])
        XCTAssertEqual(restored.upNext.map { $0.1.id }, ["Z", "X", "Y", "B", "C"])
        restored.clearUpNext()
        restored.addToQueue([song("B")])
        XCTAssertEqual(restored.upNext.map { $0.1.id }, ["B"])
    }

    private func ids(_ entries: [(Int, Song)]) -> [String] { entries.map { $0.1.id } }

    /// Tapping a later song from the album/playlist keeps the songs you added next (Spotify does the same).
    @MainActor func testJumpingAheadKeepsYourQueuedSongs() {
        let p = Player()
        p.play(["A", "B", "C", "D"].map(song), shuffle: false)
        p.addToQueue([song("X"), song("Y")])
        p.skip(to: p.nextFromSource.first { $0.1.id == "C" }!.0)
        XCTAssertEqual(p.current?.id, "C")
        XCTAssertEqual(ids(p.upNext), ["X", "Y", "D"])
        XCTAssertEqual(ids(p.manuallyQueued), ["X", "Y"])
        // Jumping to one of your own picks skips the picks before it.
        p.skip(to: p.manuallyQueued[1].0)
        XCTAssertEqual(p.current?.id, "Y")
        XCTAssertEqual(ids(p.upNext), ["D"])
    }

    /// A queue list built before the queue changed (CarPlay, the queue sheet) still plays the song that was tapped.
    @MainActor func testStaleQueuePositionPlaysTheTappedSong() {
        let p = Player()
        p.play(["A", "B", "C"].map(song), shuffle: false)
        let staleC = p.upNext[1].0
        p.playNext([song("N")])
        p.skip(to: staleC, id: "C")
        XCTAssertEqual(p.current?.id, "C")
        XCTAssertEqual(ids(p.upNext), ["N"], "your pick still comes next")
        p.skip(to: 99, id: "missing")
        XCTAssertEqual(p.current?.id, "C")
    }

    @MainActor func testPlayNextTwiceAndAddToQueueKeepOrder() {
        let p = Player()
        p.play(["A", "B", "C"].map(song), shuffle: false)
        p.playNext([song("N1")])
        p.playNext([song("N2")])
        p.addToQueue([song("Q1")])
        p.addToQueue([song("Q2")])
        XCTAssertEqual(ids(p.upNext), ["N2", "N1", "Q1", "Q2", "B", "C"])
        p.next()
        XCTAssertEqual(p.current?.id, "N2")
        p.addToQueue([song("Q3")])
        XCTAssertEqual(ids(p.upNext), ["N1", "Q1", "Q2", "Q3", "B", "C"])
    }

    /// The same song twice in a playlist: the copy you tap is the one that plays.
    @MainActor func testTappingASecondCopyStartsThere() {
        let p = Player()
        let list = ["A", "B", "A", "C"].map(song)
        p.play(list, from: 2, shuffle: false)
        XCTAssertEqual(p.index, 2)
        XCTAssertEqual(ids(p.upNext), ["C"])
        p.play(list, from: 2, shuffle: true)
        XCTAssertEqual(p.current?.id, "A")
        XCTAssertEqual(p.queue.map(\.id).sorted(), ["A", "A", "B", "C"], "shuffle keeps both copies")
        p.toggleShuffle()
        XCTAssertEqual(p.queue.map(\.id), ["A", "B", "A", "C"])
    }

    @MainActor func testRestoreResumesTheSavedSongAndPosition() {
        let songs = ["A", "B", "C"].map(song)
        let p = Player()
        p.play(songs, shuffle: false)
        p.skip(to: 1)
        UserDefaults.standard.set(42.0, forKey: "queuePosition")
        let restored = Player()
        restored.restore { id in songs.first { $0.id == id } }
        XCTAssertEqual(restored.current?.id, "B"); XCTAssertEqual(restored.position, 42)
        // The saved song was deleted: the next one starts from the top, not 42 s in.
        let missing = Player()
        missing.restore { id in id == "B" ? nil : songs.first { $0.id == id } }
        XCTAssertEqual(missing.current?.id, "C"); XCTAssertEqual(missing.position, 0)
    }

    @MainActor func testSongsDeletedFromTheLibraryLeaveTheQueue() {
        let p = Player()
        p.play(["A", "B", "C", "D"].map(song), shuffle: false)
        p.addToQueue([song("X"), song("Y")])
        p.removeMissing { !["A", "C", "X"].contains($0.id) }
        XCTAssertEqual(p.current?.id, "A", "the playing song is left alone")
        XCTAssertEqual(ids(p.upNext), ["Y", "B", "D"])
        XCTAssertEqual(ids(p.manuallyQueued), ["Y"])
    }

    @MainActor func testEndOfQueueFollowsRepeat() {
        let p = Player()
        defer { p.setRepeat(.off) }
        p.play(["A", "B"].map(song), shuffle: false)
        p.skip(to: 1)
        p.setRepeat(.off)
        p.next()
        XCTAssertEqual(p.current?.id, "B", "the last song stays when repeat is off")
        p.setRepeat(.all)
        p.next()
        XCTAssertEqual(p.current?.id, "A")
    }
}
