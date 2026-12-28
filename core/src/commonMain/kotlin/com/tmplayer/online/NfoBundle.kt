package com.tmplayer.online

import com.tmplayer.data.CustomPoster
import com.tmplayer.data.MediaName
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * A Kodi folder's NFO files and pictures in one zip ("Show.nfo.zip"): `tvshow.nfo`, one NFO per
 * episode with a picture of the same name beside it, `movie.nfo` or one named like the video, and
 * `poster`/`fanart`. Read into [OwnTitle]s.
 *
 * The zip is a file from outside, so the walk is bounded in entries and in bytes inflated, a name
 * inside is only ever compared and never becomes a path on the disk, a picture is kept only when
 * its header is a picture's, and one NFO that does not parse costs that NFO alone.
 */
object NfoBundle {
    const val SUFFIX = ".nfo.zip"

    /** The largest zip fetched: it is held in memory while it is read, on a television too. */
    const val MAX_BYTES = 32L * 1024 * 1024
    private const val MAX_INFLATED = 64L * 1024 * 1024
    private const val MAX_ENTRIES = 5_000
    private const val MAX_NFO = 256 * 1024
    private const val MAX_PICTURE = 6 * 1024 * 1024
    private const val MAX_WORDS = 8_000
    private const val MAX_NAME = 300
    private val PICTURES = listOf("jpg", "jpeg", "png", "webp")

    fun isBundle(fileName: String): Boolean = fileName.lowercase(Locale.ROOT).endsWith(SUFFIX)

    private class Nfo(val folder: String, val base: String, val root: NfoElement)

    /**
     * The titles in [bytes], which came in message [bundle]. Each picture is handed to [keep] under
     * its number, for [OwnAddress]. Null when it is no zip, is past a limit or describes nothing.
     * [zipName] is one more name for what is inside, when that is a single title.
     */
    fun read(bytes: ByteArray, bundle: Long, zipName: String = "", keep: (Int, ByteArray) -> Unit): List<OwnTitle>? {
        val nfos = ArrayList<Nfo>()
        val pictures = HashMap<String, Int>()
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                var entries = 0
                var total = 0L
                val chunk = ByteArray(16 * 1024)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (++entries > MAX_ENTRIES) return null
                    val path = entry.name.replace('\\', '/').removePrefix("./").trimStart('/')
                    val extension = path.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)
                    val limit = when {
                        entry.isDirectory -> 0
                        extension == "nfo" -> MAX_NFO
                        extension in PICTURES -> MAX_PICTURE
                        else -> 0
                    }
                    // Read by hand and counted, a skipped entry too: closing one inflates its rest anyway.
                    val out = ByteArrayOutputStream()
                    var size = 0L
                    while (true) {
                        val n = zip.read(chunk)
                        if (n < 0) break
                        size += n
                        total += n
                        if (total > MAX_INFLATED) return null
                        if (size <= limit) out.write(chunk, 0, n)
                    }
                    if (size == 0L || size > limit) continue
                    val data = out.toByteArray()
                    val folder = path.substringBeforeLast('/', "")
                    if (extension == "nfo") {
                        val base = path.substringAfterLast('/').dropLast(4)
                        NfoXml.read(SubtitleText.decode(data, null)).forEach { nfos += Nfo(folder, base, it) }
                    } else if (CustomPoster.probe(data) is CustomPoster.Probe.Picture) {
                        val number = pictures.size
                        if (pictures.putIfAbsent(path.lowercase(Locale.ROOT), number) == null) keep(number, data)
                    }
                }
            }
        } catch (_: java.io.IOException) {
            return null
        } catch (_: IllegalArgumentException) {
            // A name that is not UTF-8, on the older platforms.
            return null
        }
        return titles(nfos, pictures, bundle, zipName).ifEmpty { null }
    }

    private fun titles(nfos: List<Nfo>, pictures: Map<String, Int>, bundle: Long, zipName: String): List<OwnTitle> {
        fun picture(folder: String, vararg names: String): String? {
            for (name in names) for (extension in PICTURES) {
                val path = (if (folder.isEmpty()) "" else "$folder/") + "$name.$extension"
                pictures[path.lowercase(Locale.ROOT)]?.let { return OwnAddress.of(bundle, it) }
            }
            return null
        }

        val out = ArrayList<OwnTitle>()
        val shows = nfos.filter { it.root.name == "tvshow" }.distinctBy { it.folder }
        val episodes = nfos.filter { it.root.name == "episodedetails" }
        // Each episode goes to the nearest show above it; with none, episodes named alike are one show.
        val byShow = episodes.groupBy { episode ->
            shows.filter { it.folder.isEmpty() || episode.folder == it.folder || episode.folder.startsWith(it.folder + "/") }.maxByOrNull { it.folder.length }
        }
        val groups = shows.map { it to byShow[it].orEmpty() } +
            byShow[null].orEmpty().groupBy { MetaMatch.squash(it.root.words("showtitle") ?: parsed(it).title) }.values.map { null to it }
        val films = nfos.filter { it.root.name == "movie" }
        // The names around an NFO, for one called just "movie" or "tvshow": its folder's, and the zip's.
        val single = groups.size + films.size == 1
        fun around(folder: String): List<String> = listOfNotNull(
            folder.substringAfterLast('/').ifEmpty { null },
            if (single && isBundle(zipName)) zipName.dropLast(SUFFIX.length).ifEmpty { null } else null,
        ).map { MediaName.parse("$it.mkv").title }
        for ((show, files) in groups) {
            val read = files.mapNotNull { file ->
                val name = parsed(file)
                val season = file.root.number("season") ?: name.season ?: return@mapNotNull null
                val number = file.root.number("episode") ?: name.episode ?: return@mapNotNull null
                MetaEpisode(
                    season = season,
                    number = number,
                    name = file.root.words("title").orEmpty(),
                    overview = file.root.words("plot", MAX_WORDS).orEmpty(),
                    stillUrl = picture(file.folder, file.base, file.base + "-thumb"),
                    airDate = file.root.words("aired")?.takeIf { DATE.matches(it) },
                    runtimeMin = file.root.minutes(),
                )
            }.distinctBy { it.season to it.number }.sortedWith(compareBy({ it.season }, { it.number }))
            val title = show?.root?.words("title") ?: files.firstNotNullOfOrNull { it.root.words("showtitle") }
                ?: files.firstOrNull()?.let { parsed(it).title } ?: continue
            val folder = show?.folder ?: files.first().folder
            val names = listOfNotNull(title, show?.root?.words("originaltitle")) + files.map { parsed(it).title } + around(folder)
            val counts = read.filter { it.season > 0 }.groupingBy { it.season }.eachCount()
            out += title(
                bundle, out.size, MetaKind.Show, title, names, show?.root,
                poster = picture(folder, "poster", "folder"),
                wide = picture(folder, "fanart", "backdrop", "landscape"),
                episodes = read,
                seasons = counts.entries.sortedBy { it.key }.map { MetaSeason(it.key, it.value, out = true) },
            ) ?: continue
        }
        for (film in films) {
            val name = parsed(film)
            // "movie.nfo" is named for what it is, not for the film.
            val fileTitle = name.title.takeUnless { film.base.equals("movie", ignoreCase = true) }
            // Many films in one folder: its name is a shelf's, not a film's.
            val around = if (films.count { it.folder == film.folder } == 1) around(film.folder) else emptyList()
            val title = film.root.words("title") ?: fileTitle ?: around.firstOrNull() ?: continue
            // A folder's plain "poster" is this film's only where the folder holds no other film.
            val alone = nfos.count { it.folder == film.folder && it.root.name != "episodedetails" } == 1
            out += title(
                bundle, out.size, MetaKind.Film, title, listOfNotNull(title, film.root.words("originaltitle"), fileTitle) + around, film.root,
                poster = picture(film.folder, film.base + "-poster", film.base) ?: if (alone) picture(film.folder, "poster", "folder") else null,
                wide = picture(film.folder, film.base + "-fanart") ?: if (alone) picture(film.folder, "fanart", "backdrop", "landscape") else null,
            ) ?: continue
        }
        return out
    }

    private fun title(
        bundle: Long,
        index: Int,
        kind: MetaKind,
        title: String,
        names: List<String>,
        root: NfoElement?,
        poster: String?,
        wide: String?,
        episodes: List<MetaEpisode> = emptyList(),
        seasons: List<MetaSeason> = emptyList(),
    ): OwnTitle? {
        val keys = names.map { MetaMatch.squash(it) }.filterTo(LinkedHashSet()) { it.isNotEmpty() }
        if (keys.isEmpty()) return null
        fun list(tag: String) = root?.all(tag).orEmpty().mapNotNull { it.text?.take(MAX_NAME) }.distinct()
        val genres = list("genre")
        return OwnTitle(
            keys = keys,
            info = MetaInfo(
                provider = MetaProvider.Nfo,
                id = "$bundle.$index",
                kind = kind,
                title = title,
                year = (root?.words("year") ?: root?.words("premiered"))?.take(4)?.toIntOrNull()?.takeIf { it in 1870..2200 },
                overview = (root?.words("plot", MAX_WORDS) ?: root?.words("outline", MAX_WORDS)).orEmpty(),
                posterUrl = poster,
                backdropUrl = wide,
                genreMask = GenreBook.ofNames(genres),
            ),
            extras = MetaExtras(
                genres = GenreBook.words(genres),
                runtimeMin = root?.minutes() ?: episodes.firstNotNullOfOrNull { it.runtimeMin },
                seasons = seasons.size.takeIf { it > 0 },
                certification = root?.words("mpaa"),
                directors = list("director"),
                creators = if (kind == MetaKind.Show) list("credits") else emptyList(),
                cast = root?.all("actor").orEmpty().take(MAX_CAST).mapNotNull { actor ->
                    actor.words("name")?.let { MetaPerson(it, actor.words("role").orEmpty()) }
                },
                seasonList = seasons,
            ),
            episodes = episodes,
        )
    }

    private const val MAX_CAST = 30
    private val DATE = Regex("""\d{4}-\d{2}-\d{2}""")

    /** The file name as the video beside it would read, so both land on the same title. */
    private fun parsed(nfo: Nfo) = MediaName.parse(nfo.base + ".mkv")

    private fun NfoElement.words(tag: String, max: Int = MAX_NAME): String? = textOf(tag)?.take(max)

    private fun NfoElement.number(tag: String): Int? = textOf(tag)?.toIntOrNull()?.takeIf { it in 0..100_000 }

    /** "7", or "7 min" as some tools write it. */
    private fun NfoElement.minutes(): Int? = textOf("runtime")?.takeWhile { it.isDigit() }?.toIntOrNull()?.takeIf { it in 1..6_000 }
}
