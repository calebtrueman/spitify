package com.localfy.app.playback

import com.localfy.app.desktop.AppPaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.util.UUID

/**
 * "Listening to Spitify" on Discord, like Spotify's: song, artist, cover and a progress bar on your
 * profile. Talks only to the Discord app on this computer (its local IPC socket or pipe); nothing goes
 * over the network. When Discord isn't running it quietly retries.
 */
class DiscordPresence(private val clientId: String, scope: CoroutineScope) {
    data class Listening(
        val title: String,
        val artist: String,
        val album: String,
        /** https cover, or null for the Spitify logo. */
        val artUrl: String?,
        /** Wall-clock start and end of the song, for Discord's progress bar. */
        val startMs: Long,
        val endMs: Long?,
        /** "on iPhone" when the music plays on a linked device. */
        val device: String? = null,
    )

    private val wanted = Channel<Listening>(Channel.CONFLATED)
    private var pipe: Pipe? = null
    private var shown: Listening? = null
    private var shownAny = false

    init {
        scope.launch(Dispatchers.IO) {
            var desired: Listening = NOTHING
            while (true) {
                // Wait for a change; while something should show but Discord isn't running, retry every 20 s.
                withTimeoutOrNull(if (desired !== NOTHING && pipe == null) RETRY_MS else Long.MAX_VALUE) { wanted.receive() }?.let { desired = it }
                runCatching { push(desired) }.onFailure { close() }
                delay(MIN_GAP_MS) // Discord allows 5 updates per 20 s; the channel keeps only the latest
            }
        }
    }

    /** What's playing now, or null to clear the status. Cheap to call often: only real changes go out. */
    fun update(listening: Listening?) { wanted.trySend(listening ?: NOTHING) }

    private fun same(a: Listening?, b: Listening?): Boolean =
        a == null && b == null || a != null && b != null && a.copy(startMs = 0, endMs = null) == b.copy(startMs = 0, endMs = null) &&
            kotlin.math.abs(a.startMs - b.startMs) < 3_000 && (a.endMs == null) == (b.endMs == null)

    private fun push(target: Listening) {
        val listening = target.takeIf { it !== NOTHING }
        if (shownAny && same(listening, shown)) return
        if (listening == null && pipe == null) { shown = null; shownAny = true; return }
        val p = pipe ?: connect() ?: return
        val activity = listening?.let { l ->
            JSONObject()
                .put("type", 2) // "Listening to"
                .put("details", l.title.take(128).padEnd(2))
                .put("state", (if (l.device != null) "${l.artist} · on ${l.device}" else l.artist).take(128).padEnd(2))
                .put("timestamps", JSONObject().put("start", l.startMs).also { if (l.endMs != null) it.put("end", l.endMs) })
                .put("assets", JSONObject()
                    .put("large_image", l.artUrl ?: LOGO)
                    .put("large_text", l.album.ifBlank { l.title }.take(128).padEnd(2))
                    .put("small_image", LOGO).put("small_text", "Spitify"))
                .put("buttons", JSONArray().put(JSONObject().put("label", "Get Spitify").put("url", "https://github.com/calebtrueman/spitify")))
        }
        val args = JSONObject().put("pid", ProcessHandle.current().pid()).put("activity", activity ?: JSONObject.NULL)
        p.send(OP_FRAME, JSONObject().put("cmd", "SET_ACTIVITY").put("args", args).put("nonce", UUID.randomUUID().toString()))
        p.receive() // the reply; a broken pipe throws here and we reconnect next time
        shown = listening; shownAny = true
    }

    private fun connect(): Pipe? {
        val p = Pipe.open() ?: return null
        return try {
            p.send(OP_HANDSHAKE, JSONObject().put("v", 1).put("client_id", clientId))
            val (op, _) = p.receive()
            if (op != OP_FRAME) { p.close(); null } else { pipe = p; p }
        } catch (e: Exception) { p.close(); null }
    }

    private fun close() { runCatching { pipe?.close() }; pipe = null; shownAny = false }

    /** Discord's local IPC: 8-byte little-endian header (opcode, length), then JSON. */
    private abstract class Pipe : Closeable {
        abstract fun write(bytes: ByteArray)
        abstract fun readFully(bytes: ByteArray)

        fun send(op: Int, json: JSONObject) {
            val body = json.toString().toByteArray()
            write(ByteBuffer.allocate(8 + body.size).order(ByteOrder.LITTLE_ENDIAN).putInt(op).putInt(body.size).put(body).array())
        }
        fun receive(): Pair<Int, JSONObject?> {
            val head = ByteArray(8).also(::readFully)
            val buffer = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
            val op = buffer.int; val length = buffer.int
            require(length in 0..1_000_000)
            val body = ByteArray(length).also(::readFully)
            return op to runCatching { JSONObject(String(body)) }.getOrNull()
        }

        companion object {
            fun open(): Pipe? {
                if (AppPaths.isWindows) {
                    for (i in 0..9) runCatching { return FilePipe(RandomAccessFile("\\\\.\\pipe\\discord-ipc-$i", "rw")) }
                    return null
                }
                val dirs = listOfNotNull(System.getenv("XDG_RUNTIME_DIR"), System.getenv("TMPDIR"), System.getenv("TMP"), System.getenv("TEMP"), "/tmp").distinct()
                // Flatpak and Snap builds of Discord keep their socket in a subfolder.
                val subdirs = listOf("", "app/com.discordapp.Discord/", ".flatpak/com.discordapp.Discord/xdg-run/", "snap.discord/")
                for (dir in dirs) for (sub in subdirs) for (i in 0..9) {
                    val file = File(dir, "$sub" + "discord-ipc-$i")
                    if (!file.exists()) continue
                    runCatching { return SocketPipe(SocketChannel.open(StandardProtocolFamily.UNIX).apply { connect(UnixDomainSocketAddress.of(file.path)) }) }
                }
                return null
            }
        }
    }

    private class SocketPipe(private val channel: SocketChannel) : Pipe() {
        override fun write(bytes: ByteArray) { val b = ByteBuffer.wrap(bytes); while (b.hasRemaining()) channel.write(b) }
        override fun readFully(bytes: ByteArray) { val b = ByteBuffer.wrap(bytes); while (b.hasRemaining()) if (channel.read(b) < 0) error("Discord closed the connection") }
        override fun close() = channel.close()
    }

    private class FilePipe(private val file: RandomAccessFile) : Pipe() {
        override fun write(bytes: ByteArray) = file.write(bytes)
        override fun readFully(bytes: ByteArray) = file.readFully(bytes)
        override fun close() = file.close()
    }

    private companion object {
        const val OP_HANDSHAKE = 0
        const val OP_FRAME = 1
        const val RETRY_MS = 20_000L
        const val MIN_GAP_MS = 4_000L
        /** Discord shows https images directly; the app icon from the repository. */
        const val LOGO = "https://raw.githubusercontent.com/calebtrueman/spitify/main/docs/icon.png"
        /** Sent through the conflated channel for "clear" (null means "nothing new"). */
        val NOTHING = Listening("", "", "", null, 0, null)
    }
}
