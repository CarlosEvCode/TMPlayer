package com.tmplayer.online

import com.tmplayer.json.JSONArray
import com.tmplayer.json.JSONObject
import com.tmplayer.platform.LruMap
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

/**
 * Details the viewer wrote themselves (Kodi's NFO files, sent to their Saved Messages), asked by
 * [OnlineMetadata] before any provider. A title found here is answered from here whole: no
 * provider is asked, so nothing of it leaves the device. Everything else goes on as before.
 */
interface OwnDetails {
    /** Moves on when the titles held change, so a screen that is up asks again. */
    val changes: StateFlow<Int>

    /** The viewer's own answer for [query], from memory only. */
    fun find(query: MetaQuery): MetaInfo?

    /** Every episode of [season] the viewer described, for a title [find] gave; null when it is not held any more. */
    fun season(info: MetaInfo, season: Int): List<MetaEpisode>?

    fun extras(info: MetaInfo): MetaExtras?

    /** The picture at an address of the viewer's own ([OwnAddress]), or null when it is gone. */
    fun image(url: String): CachedImage?
}

/** The address of a picture inside a bundle: which message it came in, and which picture of it. */
object OwnAddress {
    private const val SCHEME = "tmplayer-nfo:"
    private val SHAPE = Regex("""tmplayer-nfo:(\d{1,19})/(\d{1,5})""")

    fun of(bundle: Long, picture: Int): String = "$SCHEME$bundle/$picture"

    fun isOwn(url: String): Boolean = url.startsWith(SCHEME)

    fun read(url: String): Pair<Long, Int>? {
        val (bundle, picture) = SHAPE.matchEntire(url)?.destructured ?: return null
        return (bundle.toLongOrNull() ?: return null) to (picture.toIntOrNull() ?: return null)
    }
}

/** One show or film the viewer described. [keys] are the names it goes by, as [MetaMatch.squash] writes them. */
class OwnTitle(
    val keys: Set<String>,
    val info: MetaInfo,
    val extras: MetaExtras,
    val episodes: List<MetaEpisode>,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("keys", JSONArray(keys.toList()))
        .put("info", info.toJson())
        .put("extras", extras.toJson())
        .put("episodes", MetaSeasonJson.toJson(episodes))

    companion object {
        fun fromJson(json: JSONObject): OwnTitle? = runCatching {
            val info = json.optJSONObject("info")?.let { MetaInfo.fromJson(it) } ?: return null
            val keys = json.optJSONArray("keys") ?: return null
            OwnTitle(
                keys = (0 until keys.length()).map { keys.optString(it) }.filter { it.isNotBlank() }.toSet(),
                info = info,
                extras = json.optJSONObject("extras")?.let { MetaExtras.fromJson(it) }?.let { read -> read.copy(seasonList = read.seasonList.map { it.copy(out = true) }) } ?: MetaExtras(),
                episodes = json.optJSONArray("episodes")?.let { MetaSeasonJson.fromJson(it) }.orEmpty(),
            )
        }.getOrNull()
    }
}

/** The titles held, found by name. Where two bundles describe one title the first given wins. */
class OwnShelf(titles: List<OwnTitle>) {
    private val byKey: Map<String, List<OwnTitle>> = HashMap<String, MutableList<OwnTitle>>().also { map ->
        for (title in titles) for (key in title.keys) map.getOrPut(key) { ArrayList(1) } += title
    }
    private val byId: Map<String, OwnTitle> = titles.associateBy { it.info.id }

    /** Tiles ask on every pass, and folding a name costs a few regexes. */
    private val folded = LruMap<String, String>(512)

    fun find(query: MetaQuery): MetaInfo? {
        if (byKey.isEmpty()) return null
        // The viewer picked another title for this very video, or its name forces one.
        if (query.tmdbId != null && !query.fromLink) return null
        val held = titled(query.title, query) ?: query.altTitle?.let { titled(it, query) } ?: return null
        if (!query.wantsEpisode) return held.info
        val season = query.season ?: 1
        return held.info.copy(episode = held.episodes.firstOrNull { it.season == season && it.number == query.episode })
    }

    private fun titled(name: String, query: MetaQuery): OwnTitle? {
        val key = folded[name] ?: MetaMatch.squash(name).also { folded[name] = it }
        return byKey[key]?.firstOrNull { it.info.kind == query.kind && yearFits(query, it.info) }
    }

    /** Films share names, so a year that disagrees is another film; a show's file often carries its season's year. */
    private fun yearFits(query: MetaQuery, info: MetaInfo): Boolean {
        val wanted = query.year ?: return true
        val year = info.year ?: return true
        return info.kind == MetaKind.Show || abs(wanted - year) <= 1
    }

    fun season(info: MetaInfo, season: Int): List<MetaEpisode>? = byId[info.id]?.episodes?.filter { it.season == season }

    fun extras(info: MetaInfo): MetaExtras? = byId[info.id]?.extras
}
