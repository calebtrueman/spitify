import SwiftUI

struct RoomsView: View {
    @Environment(AppModel.self) private var app
    @State private var name = ""
    @State private var link = ""
    @State private var query = ""
    @State private var message: String?
    var body: some View {
        AppList {
            if let room = app.rooms.room {
                Section(room.name) {
                    Text(app.rooms.isHost ? "You host this Room" : "Listening with the host")
                    Text("Everyone plays their own copy from their library. A song someone doesn't have leaves them silent for that song. Rooms need the host's app to stay connected.").text(.caption)
                    ShareLink("Invite someone", item: SocialLink(type: "room", owner: room.host, id: room.id).url)
                    Text("\(room.members.count) guests")
                    if app.rooms.isHost {
                        Toggle("Let guests control playback", isOn: Binding(get: { room.allowControls }, set: { allowed in perform { try await app.rooms.setControls(allowed) } }))
                    }
                    if app.rooms.isHost || room.allowControls {
                        HStack {
                            Button(room.playing ? "Pause" : "Play") { perform { try await app.rooms.control(playing: !room.playing) } }
                            Button("Next") { perform { try await app.rooms.control(next: true) } }
                            Button("Restart") { perform { try await app.rooms.control(position: 0) } }
                        }
                    }
                    Button(app.rooms.isHost ? "End Room" : "Leave Room", role: .destructive) { Task { await app.rooms.leave() } }
                }
                if app.rooms.isHost {
                    Section("Join requests") {
                        ForEach(app.social.rooms.requests.filter { $0.request.action == "join" && $0.request.roomID == room.id }) { incoming in
                            VStack(alignment: .leading) {
                                Text(incoming.request.name.isEmpty ? "Guest " + incoming.sender.prefix(8) : incoming.request.name)
                                HStack { Button("Accept") { perform { try await app.rooms.approve(incoming, allowed: true) } }; Button("Decline") { perform { try await app.rooms.approve(incoming, allowed: false) } } }
                            }
                        }
                    }
                }
                Section("Shared queue") {
                    ForEach(room.queue) { track in
                        MediaRowContent(inset: 0) {
                            SharedTrackCover(track: track, matched: nil).frame(width: MediaLayout.rowArt, height: MediaLayout.rowArt)
                        } detail: { MediaRowText(title: track.title, subtitle: track.artist, highlighted: room.currentID == track.id, badge: room.currentID == track.id ? "speaker.wave.2.fill" : nil) } trailing: { EmptyView() }
                            .swipeActions { if app.rooms.isHost || room.allowControls { Button("Remove", role: .destructive) { perform { try await app.rooms.remove(track.id) } } } }
                    }
                }
                Section("Add a song") {
                    TextField("Find a song in your library", text: $query)
                    ForEach(results) { song in
                        Button { perform { try await app.rooms.add([SharedTrack.from(song)]) } } label: {
                            MediaRowContent(inset: 0) {
                                ArtworkView(song).frame(width: MediaLayout.rowArt, height: MediaLayout.rowArt)
                            } detail: { MediaRowText(title: song.title, subtitle: song.artist) } trailing: { EmptyView() }
                        }
                    }
                }
            } else if app.social.rooms.requestedKey != nil {
                Text("Waiting for the host to accept your request.")
                Button("Cancel join") { Task { await app.rooms.leave() } }
            } else {
                Section("Listen together") {
                    Text("Host a Room from your current music queue or paste an invite. Each guest needs the host's approval.")
                    TextField("Room name", text: $name)
                    Button("Host Room") { do { try app.rooms.host(name: name) } catch { message = error.localizedDescription } }.disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
                Section("Join a Room") {
                    TextField("Room link", text: $link).textInputAutocapitalization(.never).autocorrectionDisabled()
                    Button("Ask to join") {
                        perform { guard let parsed = SocialLink.parse(link), parsed.type == "room" else { throw MusicSourceError.message("Paste a Spitify Room link.") }; try await app.social.joinRoom(parsed) }
                    }.disabled(link.isEmpty)
                }
                if !app.social.enabled { Text("Turn on Connect with friends in Friends first.") }
            }
            if let message { Text(message) }
            if let message = app.rooms.message { Text(message) }
        }.navigationTitle("Rooms")
    }
    private var results: [Song] {
        guard query.trimmingCharacters(in: .whitespacesAndNewlines).count >= 2 else { return [] }
        return Array(app.library.library.songs.compactMap { song in SearchMatch.score(query, title: song.title, artist: song.artist, album: song.album).map { (song, $0) } }
            .sorted { $0.1 > $1.1 }.prefix(30).map(\.0))
    }
    private func perform(_ action: @escaping () async throws -> Void) { Task { do { try await action(); message = nil } catch { message = error.localizedDescription } } }
}
