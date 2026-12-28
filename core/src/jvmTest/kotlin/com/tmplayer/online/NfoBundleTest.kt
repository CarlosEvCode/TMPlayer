package com.tmplayer.online

import com.tmplayer.data.MediaItem
import com.tmplayer.data.NfoLibrary
import com.tmplayer.data.SeriesShelf
import com.tmplayer.data.VideoCorrection
import com.tmplayer.data.VideoCorrections
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.random.Random

/** The viewer's own NFO files: a Kodi folder in a zip read into titles, kept on disk, and answered before any provider. */
class NfoBundleTest {

    private val picture = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(120, 180, BufferedImage.TYPE_INT_RGB), "jpg", it) }.toByteArray()

    private fun zip(vararg files: Pair<String, Any>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            for ((name, data) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data as? ByteArray ?: data.toString().toByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun episode(season: Int, number: Int, title: String) =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <episodedetails><title>$title</title><season>$season</season><episode>$number</episode><plot>Plot $number</plot><runtime>7</runtime></episodedetails>"""

    private val show = zip(
        "tvshow.nfo" to """<?xml version="1.0"?><tvshow><title>Notas del Puerto</title><year>1930</year><plot>Una &amp; otra.</plot>
            <genre>Animación</genre><genre>Comedy</genre><studio>S</studio><actor><name>Ana</name><role>Capitana</role></actor></tvshow>""",
        "poster.jpg" to picture,
        "fanart.jpg" to picture,
        "Season01/Harbour Notes S01E01.nfo" to episode(1, 1, "Tónico"),
        "Season01/Harbour Notes S01E01.jpg" to picture,
        "Season01/Harbour Notes S01E02.nfo" to episode(1, 2, "Dos"),
        "Season02/Harbour Notes S02E01.nfo" to episode(2, 1, "Tres"),
    )

    private fun shelf(bytes: ByteArray) = OwnShelf(NfoBundle.read(bytes, 42) { _, _ -> } ?: error("nothing read"))

    private fun ask(name: String) = MetaQuery.of(name) ?: error("no query for $name")

    @Test
    fun aKodiShowIsFoundByItsTitleAndByItsFilesNames() {
        val shelf = shelf(show)
        for (name in listOf("Harbour Notes S01E01.mp4", "Notas.del.Puerto.1x01.1080p.mkv")) {
            val info = shelf.find(ask(name)) ?: error("$name not found")
            assertEquals("Notas del Puerto", info.title)
            assertEquals(1930, info.year)
            assertEquals("Una & otra.", info.overview)
            assertEquals("Tónico", info.episode?.name)
            assertEquals("Plot 1", info.episode?.overview)
            assertTrue(listOf(info.posterUrl, info.backdropUrl, info.episode?.stillUrl).all { OwnAddress.read(it ?: "")?.first == 42L })
        }
        val info = shelf.find(ask("Harbour Notes S02E01.mp4")) ?: error("not found")
        assertEquals("Tres", info.episode?.name)
        assertEquals(listOf("Tónico", "Dos"), shelf.season(info, 1)?.map { it.name })
        assertEquals(listOf(MetaSeason(1, 2, out = true), MetaSeason(2, 1, out = true)), shelf.extras(info)?.seasonList)
        assertEquals(listOf(MetaPerson("Ana", "Capitana")), shelf.extras(info)?.cast)
        // An episode with no NFO of its own still belongs to the show; another show does not.
        assertNull((shelf.find(ask("Harbour Notes S03E01.mp4")) ?: error("not found")).episode)
        assertNull(shelf.find(ask("Harbour Lights S01E01.mp4")))
        assertNull("a forced id wins", shelf.find(ask("Harbour Notes {tmdb-5} S01E01.mp4")))
    }

    @Test
    fun undatedEpisodesTheChatLacksAreMissingNotUpcoming() {
        val dir = Files.createTempDirectory("tm-nfo").toFile()
        NfoLibrary.put(dir, 42, show)
        val shelf = OwnShelf(NfoLibrary.titlesIn(File(dir, "b42/titles.json")))
        val info = shelf.find(ask("Harbour Notes S01E01.mp4")) ?: error("not found")
        val seasons = shelf.extras(info)?.seasonList.orEmpty()
        val missing = com.tmplayer.data.EpisodeGuide.State.Missing
        assertEquals(listOf(missing, missing), com.tmplayer.data.EpisodeGuide.seasons(null, seasons, null, "2026-12-27").map { it.state })
        val rows = com.tmplayer.data.EpisodeGuide.episodes(1, null, shelf.season(info, 1), "2026-12-27", seasons.first())
        assertEquals(listOf(missing, missing), rows.map { it.state })
        dir.deleteRecursively()
    }

    @Test
    fun aFilmNeedsItsYearToAgree() {
        val shelf = shelf(zip("Night Train (1999).nfo" to "<movie><title>Night Train</title><year>1999</year></movie>\nhttps://example.org/1?a=1&b=2", "poster.jpg" to picture))
        assertNotNull(shelf.find(ask("Night Train (1999).mkv"))?.posterUrl)
        assertNotNull(shelf.find(ask("Night.Train.1080p.mkv")))
        assertNull(shelf.find(ask("Night Train (2015).mkv")))
        assertNull(shelf.find(ask("Night Train S01E01.mkv")))
    }

    @Test
    fun aFilmIsFoundByItsFoldersOrItsZipsNameToo() {
        val nfo = "<movie><title>El tren de noche</title><originaltitle>Le train</originaltitle><year>1999</year><runtime>95</runtime></movie>"
        fun held(zipName: String, vararg files: Pair<String, Any>) = OwnShelf(NfoBundle.read(zip(*files), 42, zipName) { _, _ -> }.orEmpty())
        val folder = held("Films.nfo.zip", "Night Train (1999)/movie.nfo" to nfo, "Night Train (1999)/poster.jpg" to picture, "Other/movie.nfo" to "<movie><title>Other</title></movie>")
        for (name in listOf("Night.Train.1999.1080p.mkv", "El tren de noche (1999).mkv", "Le.train.mkv")) {
            assertEquals(name, "El tren de noche", folder.find(ask(name))?.title)
        }
        assertNotNull(folder.find(ask("Night Train (1999).mkv"))?.posterUrl)
        assertNull(folder.find(ask("Films.mkv")))
        val alone = held("Night Train (1999).nfo.zip", "movie.nfo" to nfo, "poster.jpg" to picture)
        assertNotNull(alone.find(ask("Night.Train.1999.1080p.mkv"))?.posterUrl)
        val shelfOfMany = held("x.nfo.zip", "Films/A (2001).nfo" to "<movie><title>A one</title></movie>", "Films/B (2002).nfo" to "<movie><title>B two</title></movie>")
        assertNull(shelfOfMany.find(ask("Films.mkv")))
        assertNotNull(shelfOfMany.find(ask("B two.mkv")))
    }

    @Test
    fun theSameMessageNumberInTwoChatsIsTwoBundles() {
        val ids = (1L..200L).flatMap { chat -> (1L..50L).map { NfoLibrary.idOf(-1_000_000_000_000 - chat, it shl 20, saved = false) } }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { it >= 1L shl 62 && OwnAddress.read(OwnAddress.of(it, 3)) == it to 3 })
        assertEquals(5L shl 20, NfoLibrary.idOf(77, 5L shl 20, saved = true))
        val root = Files.createTempDirectory("tm-nfo").toFile()
        assertTrue(NfoLibrary.readMarks(root).isEmpty())
        NfoLibrary.mark(root, -100, 7)
        NfoLibrary.mark(root, 5, 9)
        NfoLibrary.mark(root, -100, 8)
        assertEquals(mapOf(-100L to 8L, 5L to 9L), NfoLibrary.readMarks(root))
        File(root, "read.txt").writeText("x\n1\n 2\n3 4 5\n6 7")
        assertEquals(mapOf(6L to 7L), NfoLibrary.readMarks(root))
        root.deleteRecursively()
    }

    @Test
    fun twoEpisodesInOneFileAndNoShowFile() {
        val two = "<episodedetails><title>A</title><season>1</season><episode>1</episode></episodedetails><episodedetails><title>B</title><season>1</season><episode>2</episode></episodedetails>"
        assertEquals("B", shelf(zip("Harbour Notes S01E01E02.nfo" to two)).find(ask("Harbour Notes S01E02.mkv"))?.episode?.name)
    }

    @Test
    fun theXmlOfAnNfoIsReadAndNothingInItIsExpanded() {
        val read = NfoXml.read("\uFEFF<?xml version=\"1.0\"?><!-- <a> --><movie lang=\"a>b\"><title>A &amp; B &#233;&#x1F600; &nope;</title><plot><![CDATA[<b>x</b> & y]]></plot><thumb/></movie> tail").single()
        assertEquals("A & B \u00e9\uD83D\uDE00 &nope;", read.textOf("title"))
        assertEquals("<b>x</b> & y", read.textOf("plot"))
        assertNull(read.textOf("thumb"))
        for (bad in listOf("<a>", "</a>", "<a></b>", "<a", "<a><!--", "<a><![CDATA[x</a>", "<!DOCTYPE a><a/>", "<a>".repeat(5_000) + "</a>".repeat(5_000))) {
            assertEquals(bad.take(20), 0, NfoXml.read(bad).size)
        }
    }

    @Test
    fun damageCostsOnlyWhatIsDamaged() {
        val none = { _: Int, _: ByteArray -> }
        assertNull(NfoBundle.read(ByteArray(0), 1, keep = none))
        assertNull(NfoBundle.read("not a zip".toByteArray(), 1, keep = none))
        assertNull(NfoBundle.read(zip("a.txt" to "x", "poster.jpg" to picture), 1, keep = none))
        val bomb = """<!DOCTYPE t [<!ENTITY a "b">]><tvshow><title>&a;</title></tvshow>"""
        assertNull(NfoBundle.read(zip("tvshow.nfo" to bomb), 1, keep = none))
        val kept = shelf(zip("Harbour Notes S01E01.nfo" to "<episodedetails><title>", "Harbour Notes S01E02.nfo" to episode(1, 2, "Dos"), "Harbour Notes S01E02.jpg" to "<html>"))
        assertNull(kept.find(ask("Harbour Notes S01E02.mkv"))?.episode?.stillUrl)
        val random = Random(7)
        repeat(300) {
            val broken = show.copyOf(random.nextInt(1, show.size + 1))
            repeat(4) { broken[random.nextInt(broken.size)] = random.nextInt().toByte() }
            NfoBundle.read(broken, 1, keep = none)
        }
    }

    @Test
    fun whatIsKeptReadsBackTheSameAndNamesInsideNeverLeaveTheFolder() {
        val root = Files.createTempDirectory("tm-nfo").toFile()
        val dir = File(root, "nfo").also { it.mkdirs() }
        assertTrue(NfoLibrary.put(dir, 42, show))
        val shelf = OwnShelf(NfoLibrary.titlesIn(File(dir, "b42/titles.json")))
        val info = shelf.find(ask("Harbour Notes S01E01.mp4"))
        assertEquals(this.shelf(show).find(ask("Harbour Notes S01E01.mp4")), info)
        assertEquals(3, File(dir, "b42").list { _, name -> name.endsWith(".img") }?.size)
        assertTrue(NfoLibrary.put(dir, 43, zip("../../evil.nfo" to "<movie><title>Night Train</title></movie>", "../../evil.jpg" to picture)))
        assertEquals(listOf("nfo"), root.list()?.toList())
        assertEquals(listOf("b42", "b43"), dir.list()?.sorted())
        root.deleteRecursively()
    }

    @Test
    fun aTitleOfTheViewersOwnAsksNoProvider() = runBlocking {
        val dir = Files.createTempDirectory("tm-own").toFile()
        var asked = 0
        val http = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                asked++
                return HttpResponse(404, body = "{}".toByteArray())
            }
        }
        val online = OnlineMetadata("key", MetadataStore(File(dir, "m.properties")), MetadataCache(File(dir, "cache")), "test", http, sleep = {}, metaProxy = "")
        online.store.update { it.copy(enabled = true) }
        val shelf = shelf(show)
        val still = File(dir, "still")
        online.own = object : OwnDetails {
            override val changes = MutableStateFlow(0)
            override fun find(query: MetaQuery) = shelf.find(query)
            override fun season(info: MetaInfo, season: Int) = shelf.season(info, season)
            override fun extras(info: MetaInfo) = shelf.extras(info)
            override fun image(url: String) = still
        }
        val query = ask("Harbour Notes S01E01.mp4")
        assertNotNull(online.peek(query))
        val info = (online.lookup(query) as MetaResult.Found).info
        assertEquals(2, online.season(info, 1)?.size)
        assertEquals(7, online.extras(info)?.runtimeMin)
        assertEquals(LogoAnswer(null), online.logoAnswer(info))
        assertEquals(still, online.image(info.posterUrl ?: ""))
        assertEquals(0, asked)
        // Anything else still goes to the providers.
        online.lookup(ask("Harbour Lights S01E01.mp4"))
        assertTrue(asked > 0)
        dir.deleteRecursively()
        Unit
    }

    @Test
    fun aVideoTheViewersNfoCallsAFilmIsAPosterWithNoYearInItsName() {
        val dir = Files.createTempDirectory("tm-film").toFile()
        val http = object : HttpTransport {
            override suspend fun send(request: HttpRequest) = HttpResponse(404, body = "{}".toByteArray())
        }
        val online = OnlineMetadata("key", MetadataStore(File(dir, "m.properties")), MetadataCache(File(dir, "cache")), "test", http, sleep = {}, metaProxy = "")
        online.store.update { it.copy(enabled = true) }
        val shelf = shelf(zip("Night Lantern Latino.nfo" to "<movie><title>Night: Lantern</title><year>2019</year></movie>"))
        online.own = object : OwnDetails {
            override val changes = MutableStateFlow(0)
            override fun find(query: MetaQuery) = shelf.find(query)
            override fun season(info: MetaInfo, season: Int) = shelf.season(info, season)
            override fun extras(info: MetaInfo) = shelf.extras(info)
            override fun image(url: String) = null
        }
        fun video(name: String) = MediaItem(
            chatId = 7, messageId = 1, fileId = 0, title = name, sizeBytes = 1, durationSec = 8000,
            mimeType = "video/mp4", thumbnailFileId = 0, miniThumbnail = null, date = 0, fileName = name,
        )
        val film = video("Night Lantern Latino.mp4")
        val before = OnlineMetadata.current
        try {
            OnlineMetadata.current = null
            assertFalse(SeriesShelf.isFilm(film))
            OnlineMetadata.current = online
            assertTrue(SeriesShelf.isFilm(film))
            assertEquals("Night: Lantern", SeriesShelf.posterTitle(film))
            assertEquals("Night: Lantern", SeriesShelf.tileTitle(film))
            assertEquals(2019, SeriesShelf.posterYear(film))
            assertFalse(SeriesShelf.isFilm(video("Coast Walk.mp4")))
            assertFalse(SeriesShelf.isFilm(video("Night Lantern Latino S01E01.mp4")))
            // What the viewer said about this very video comes first.
            VideoCorrections.set(mapOf(film.id to VideoCorrection(title = "Night Lantern")))
            assertEquals("Night Lantern", SeriesShelf.posterTitle(film))
            VideoCorrections.set(mapOf(film.id to VideoCorrection(wrongMatch = true)))
            assertFalse(SeriesShelf.isFilm(film))
            online.store.update { it.copy(enabled = false) }
            VideoCorrections.set(emptyMap())
            assertFalse(SeriesShelf.isFilm(film))
        } finally {
            VideoCorrections.set(emptyMap())
            OnlineMetadata.current = before
            dir.deleteRecursively()
        }
    }
}
