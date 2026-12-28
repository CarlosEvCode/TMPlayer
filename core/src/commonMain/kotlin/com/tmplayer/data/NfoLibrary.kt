package com.tmplayer.data

import com.tmplayer.json.JSONArray
import com.tmplayer.online.CachedImage
import com.tmplayer.online.MetaEpisode
import com.tmplayer.online.MetaExtras
import com.tmplayer.online.MetaInfo
import com.tmplayer.online.MetaQuery
import com.tmplayer.online.NfoBundle
import com.tmplayer.online.OwnAddress
import com.tmplayer.online.OwnDetails
import com.tmplayer.online.OwnShelf
import com.tmplayer.online.OwnTitle
import com.tmplayer.platform.Background
import com.tmplayer.platform.Logger
import com.tmplayer.player.ChatSubtitles
import dev.g000sha256.tdl.TdlResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * The details the viewer sent to their own Saved Messages as "Show.nfo.zip" ([NfoBundle]), kept in
 * the app's folder, one folder a bundle (`b<message>`: `titles.json` and the pictures `i<n>.img`).
 *
 * Saved Messages only: a zip somebody else posts in a channel must not rename the viewer's videos.
 * What it describes then stands for that title in every chat, since the app looks titles up by name.
 */
object NfoLibrary : OwnDetails {
    private const val TAG = "NfoLibrary"
    private const val TITLES = "titles.json"
    private const val PAGE = 100

    /** Pages of Saved Messages' documents read when nothing is held yet; later reads look at the newest page. */
    private const val FIRST_PAGES = 10
    private const val MAX_BUNDLES = 300
    private const val MAX_TITLES_BYTES = 16L * 1024 * 1024

    /** Opening Saved Messages asks again, but not on every visit. */
    private const val QUIET_MS = 30_000L

    private val lock = Any()
    private var base: File? = null
    private var hooked = false
    private val syncing = Mutex()

    @Volatile private var dir: File? = null
    @Volatile private var shelf = OwnShelf(emptyList())
    @Volatile private var askedAt = 0L

    private val count = MutableStateFlow(0)
    override val changes: StateFlow<Int> = count.asStateFlow()

    override fun find(query: MetaQuery): MetaInfo? = shelf.find(query)
    override fun season(info: MetaInfo, season: Int): List<MetaEpisode>? = shelf.season(info, season)
    override fun extras(info: MetaInfo): MetaExtras? = shelf.extras(info)

    override fun image(url: String): CachedImage? {
        val (bundle, picture) = OwnAddress.read(url) ?: return null
        return File(folderOf(dir ?: return null, bundle), "i$picture.img").takeIf { it.isFile }
    }

    /** Points the library at [folder] (another profile's is beside it, [AccountDirs.beside]) and reads what it holds. Off the main thread. */
    fun init(folder: File) {
        synchronized(lock) {
            base = folder
            if (!hooked) {
                hooked = true
                Accounts.onSwitch { open() }
                Accounts.onPurge { gone -> purge(gone) }
            }
        }
        open()
    }

    /** [init], then Saved Messages read each time Telegram connects, for as long as the process runs. */
    fun start(folder: File) {
        Background.scope.launch(Dispatchers.IO) {
            val _ = runCatchingCancellable { init(folder) }.logFailure(TAG, "init")
            Td.connected.collectLatest { up -> if (up) sync() }
        }
    }

    /** The viewer opened [chatId]: read again when it is their Saved Messages, or at once when they [asked]. */
    fun opened(chatId: Long, asked: Boolean = false) {
        if (dir == null || (!asked && System.currentTimeMillis() - askedAt < QUIET_MS)) return
        Background.scope.launch(Dispatchers.IO) { if (chatId == savedMessagesNow()?.id) sync() }
    }

    private fun open() {
        synchronized(lock) {
            val root = base ?: return
            dir = Accounts.active.folder?.let { AccountDirs.beside(root, it) } ?: root
            askedAt = 0
        }
        reload()
    }

    private fun purge(gone: String) {
        val root = synchronized(lock) { base } ?: return
        if (gone.isEmpty()) {
            val _ = runCatching { bundles(root).forEach { folderOf(root, it).deleteRecursively() } }
        } else {
            val _ = runCatching { AccountDirs.beside(root, gone).deleteRecursively() }
        }
        open()
    }

    private fun folderOf(root: File, bundle: Long) = File(root, "b$bundle")

    /** The bundles held in [root], the newest message first, so a title sent again replaces the old one. */
    private fun bundles(root: File): List<Long> = root.listFiles().orEmpty()
        .filter { it.isDirectory && it.name.startsWith("b") }
        .mapNotNull { it.name.drop(1).toLongOrNull() }
        .sortedDescending()

    private fun reload() {
        synchronized(lock) {
            val root = dir ?: return
            shelf = OwnShelf(runCatching { bundles(root).flatMap { titlesIn(File(folderOf(root, it), TITLES)) } }.getOrDefault(emptyList()))
        }
        count.update { it + 1 }
    }

    internal fun titlesIn(file: File): List<OwnTitle> = runCatching {
        if (!file.isFile || file.length() > MAX_TITLES_BYTES) return emptyList()
        val list = JSONArray(file.readText())
        (0 until list.length()).mapNotNull { list.optJSONObject(it) }.mapNotNull { OwnTitle.fromJson(it) }
    }.getOrDefault(emptyList())

    /**
     * Keeps the zip [bytes] of message [bundle] in [root]. A folder is written beside and moved into
     * place whole. One that describes nothing leaves an empty list, so it is not fetched every time.
     */
    internal fun put(root: File, bundle: Long, bytes: ByteArray): Boolean {
        val temp = File(root, "tmp-$bundle")
        return try {
            temp.deleteRecursively()
            if (!temp.mkdirs()) return false
            val titles = NfoBundle.read(bytes, bundle) { number, picture -> File(temp, "i$number.img").writeBytes(picture) }.orEmpty()
            val json = JSONArray()
            titles.forEach { json.put(it.toJson()) }
            File(temp, TITLES).writeText(json.toString())
            val target = folderOf(root, bundle)
            target.deleteRecursively()
            temp.renameTo(target)
        } catch (e: java.io.IOException) {
            Logger.w(TAG, "A bundle could not be kept", e)
            false
        } finally {
            temp.deleteRecursively()
        }
    }

    /** Fetches the bundles in Saved Messages not held yet, and lets go of the ones deleted there. */
    private suspend fun sync() {
        syncing.withLock {
            try {
                syncNow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(TAG, "Reading Saved Messages failed", e)
            }
        }
    }

    private suspend fun syncNow() {
        val root = dir ?: return
        val session = Td.sessionFor(Accounts.stamp) ?: return
        val chat = ChatRepository(session.client).savedMessages()?.id ?: return
        // A profile switch in between: this account's bundles must not land in the other's folder.
        fun current() = session.isCurrent() && dir == root
        if (!current()) return
        askedAt = System.currentTimeMillis()
        val calls = TdChatSubtitleCalls(session.client)
        val held = bundles(root).toSet()

        val found = ArrayList<ChatSubtitles.Doc>()
        var from = 0L
        var pages = if (held.isEmpty()) FIRST_PAGES else 1
        while (pages-- > 0) {
            val docs = (calls.documents(chat, 0, from, 0, PAGE) as? ChatSubtitleDocs.Found)?.docs ?: break
            found += docs.filter { NfoBundle.isBundle(it.fileName) }
            val next = docs.minOfOrNull { it.messageId } ?: break
            if (next == from) break
            from = next
        }

        var changed = false
        for (doc in found.distinctBy { it.messageId }.take(MAX_BUNDLES)) {
            if (doc.messageId in held) continue
            val fetched = calls.fetch(chat, doc, NfoBundle.MAX_BYTES)
            if (!current()) return
            when (fetched) {
                is ChatSubtitleFetch.Bytes -> if (put(root, doc.messageId, fetched.bytes)) changed = true
                else -> Logger.w(TAG, "A bundle could not be fetched: ${fetched::class.simpleName}")
            }
        }
        // Only a message Telegram says is gone: one merely not on the page read stays.
        for (bundle in held - found.map { it.messageId }.toSet()) {
            val answer = session.client.getMessage(chat, bundle) as? TdlResult.Failure ?: continue
            if (!current()) return
            if (StaleEntries.classify(answer.code, answer.message) == MessageLookup.Gone(GoneReason.Deleted)) {
                folderOf(root, bundle).deleteRecursively()
                changed = true
            }
        }
        if (changed) reload()
    }
}
