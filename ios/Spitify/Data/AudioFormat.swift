import Foundation
import UniformTypeIdentifiers

/// Tells audio formats apart by their first bytes, since a file's suffix can be wrong.
enum AudioFormat {
    static func audioExtension(at url: URL) -> String? {
        guard let file = try? FileHandle(forReadingFrom: url) else { return nil }
        defer { try? file.close() }
        return audioExtension((try? file.read(upToCount: 512)) ?? Data())
    }
    static func audioExtension(_ bytes: Data) -> String? {
        guard let type = audioType(bytes) else { return nil }
        if bytes.starts(with: Data("OggS".utf8)) {
            return bytes.range(of: Data("OpusHead".utf8)) != nil ? "opus" : "ogg"
        }
        if bytes.starts(with: Data("fLaC".utf8)) { return "flac" }
        if type == UTType.mpeg4Audio.identifier { return "m4a" }
        return UTType(type)?.preferredFilenameExtension
    }
    static func audioType(_ bytes: Data) -> String? {
        if bytes.starts(with: Data("OggS".utf8)) { return UTType(filenameExtension: "ogg")?.identifier ?? "org.xiph.ogg-audio" }
        if bytes.starts(with: Data("fLaC".utf8)) { return UTType(filenameExtension: "flac")?.identifier ?? "org.xiph.flac" }
        if bytes.count >= 8, bytes.subdata(in: 4..<8) == Data("ftyp".utf8) { return UTType.mpeg4Audio.identifier }
        if bytes.count >= 12, bytes.starts(with: Data("RIFF".utf8)), bytes.subdata(in: 8..<12) == Data("WAVE".utf8) { return UTType.wav.identifier }
        if bytes.count >= 12, bytes.starts(with: Data("FORM".utf8)), [Data("AIFF".utf8), Data("AIFC".utf8)].contains(bytes.subdata(in: 8..<12)) { return UTType.aiff.identifier }
        if bytes.starts(with: Data("caff".utf8)) { return UTType(filenameExtension: "caf")?.identifier }
        // ADTS AAC shares MP3's sync bits, but is a different codec. Labeling it MP3 produces bad decoding.
        if bytes.count >= 2, bytes[0] == 0xff, bytes[1] & 0xf6 == 0xf0 { return UTType(filenameExtension: "aac")?.identifier ?? "public.aac-audio" }
        if bytes.starts(with: Data("ID3".utf8)) { return UTType.mp3.identifier }
        if bytes.count >= 3, bytes[0] == 0xff, bytes[1] & 0xe0 == 0xe0,
           bytes[1] & 0x18 != 0x08, bytes[1] & 0x06 != 0,
           bytes[2] & 0xf0 != 0xf0, bytes[2] & 0x0c != 0x0c { return UTType.mp3.identifier }
        return nil
    }
}
