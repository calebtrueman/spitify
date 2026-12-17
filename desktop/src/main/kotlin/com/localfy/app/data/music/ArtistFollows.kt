package com.localfy.app.data.music

import com.localfy.app.desktop.Prefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** An artist followed in the retired online catalogue ([id] is its catalogue id). */
data class FollowedArtist(val id: String, val name: String, val artwork: String? = null)

/**
 * Artists followed in the online catalogue. The catalogue (and its artist pages and new-release
 * checks) is gone, so this computer only keeps the list so library sync hands it on unchanged to
 * your other devices, along with the "release notifications" setting. The saved file keeps its
 * format (earlier release notices in it are left alone).
 */
class ArtistFollows(private val prefs: Prefs = Prefs("artist_follows")) {
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    private val following = linkedMapOf<String, FollowedArtist>()
    /** Everything else in the saved file, written back as it was. */
    private var extra = JSONObject()
    val artists: List<FollowedArtist> get() = synchronized(this) { following.values.toList() }.sortedBy { it.name }
    @Volatile var notifications = prefs.getBoolean("notifications", false); private set
    fun setNotifications(enabled: Boolean) { notifications = enabled; prefs.edit { putBoolean("notifications", enabled) }; changes.value += 1 }

    init {
        runCatching {
            val data = JSONObject(prefs.getString("data", "{}")!!)
            val a = data.optJSONArray("artists") ?: JSONArray()
            for (i in 0 until a.length()) {
                val v = a.getJSONObject(i)
                val artist = FollowedArtist(v.getString("id"), v.getString("name"), v.optString("artwork").takeIf { it.isNotEmpty() && it != "null" })
                following[artist.id] = artist
            }
            data.remove("artists")
            extra = data
        }
    }

    @Synchronized fun contains(id: String) = following.containsKey(id)

    /** Follows [artist] because you followed it on another device (library sync). */
    @Synchronized fun follow(artist: FollowedArtist) {
        check(following.size < 128 || contains(artist.id)) { "You can follow up to 128 artists." }
        following[artist.id] = artist
        persist()
    }

    @Synchronized fun unfollow(id: String) { if (following.remove(id) != null) persist() }

    private fun persist() {
        val data = JSONObject(extra.toString())
            .put("artists", JSONArray(following.values.map { JSONObject().put("id", it.id).put("name", it.name).put("artwork", it.artwork) }))
        prefs.edit { putString("data", data.toString()) }; changes.value += 1
    }
}
