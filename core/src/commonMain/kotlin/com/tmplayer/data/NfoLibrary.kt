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
import dev.g000sha256.tdl.TdlClient
import dev.g000sha256.tdl.TdlResult
import dev.g000sha256.tdl.dto.ChatListArchive
import dev.g000sha256.tdl.dto.ChatListMain
import dev.g000sha256.tdl.dto.ChatMemberStatusCreator
import dev.g000sha256.tdl.dto.ChatTypeBasicGroup
import dev.g000sha256.tdl.dto.ChatTypeSupergroup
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
 * The details the viewer sent as "Show.nfo.zip" ([NfoBundle]) to their own Saved Messages, or to a
 * channel or group they created, kept in the app's folder, one folder a bundle (`b<id>`:
 * `titles.json`, the pictures `i<n>.img`, and `from.txt`, the message it came in).
 *
 * The viewer's own chats only, and in a group only what they or the group itself sent: a zip somebody
 * else posts must not rename the viewer's videos. What it describes then stands for that title in
 * every chat, since the app looks titles up by name.
 */
object NfoLibrary : OwnDetails {
    private const val TAG = "NfoLibrary"
    private const val TITLES = "titles.json"
    private const val FROM = "from.txt"
    private const val READ = "read.txt"
    private const val PAGE = 100

    /** Pages of a chat's documents read at most; a later read stops at the newest one read before ([READ]). */
    private const val MAX_PAGES = 10
    private const val MAX_BUNDLES = 300
    private const val MAX_TITLES_BYTES = 16L * 1024 * 1024

    /** Opening a chat asks again, but not on every visit. */
    private const val QUIET_MS = 30_000L

    /** The viewer's channels and groups are gone through once in this long, however often the line drops. */
    private const val ROUND_MS = 60 * 60_000L
    private const val SCAN_LIMIT = 300
    private const val MAX_CHATS = 60

    private val lock = Any()
    private var base: File? = null
    private var hooked = false
    private val syncing = Mutex()

    @Volatile private var dir: File? = null
    @Volatile private var shelf = OwnShelf(emptyList())
    private val askedAt = HashMap<Long, Long>()
    private var roundAt: Long? = null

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

    /** [init], then the viewer's own chats read when Telegram connects, for as long as the process runs. */
    fun start(folder: File) {
        Background.scope.launch(Dispatchers.IO) {
            val _ = runCatchingCancellable { init(folder) }.logFailure(TAG, "init")
            Td.connected.collectLatest { up -> if (up) syncAll() }
        }
    }

    /** The viewer opened [chatId]: read again when it is their own, or at once when they [asked]. */
    fun opened(chatId: Long, asked: Boolean = false) {
        if (dir == null || (!asked && !due(chatId))) return
        Background.scope.launch(Dispatchers.IO) {
            guarded {
                val session = Td.sessionFor(Accounts.stamp) ?: return@guarded
                val saved = savedMessagesNow()?.id == chatId
                if (saved || createdByViewer(session.client, chatId)) syncChat(session, chatId, saved)
            }
        }
    }

    private fun due(chatId: Long): Boolean =
        synchronized(lock) { askedAt[chatId]?.let { System.currentTimeMillis() - it >= QUIET_MS } ?: true }

    private fun open() {
        synchronized(lock) {
            val root = base ?: return
            dir = Accounts.active.folder?.let { AccountDirs.beside(root, it) } ?: root
            askedAt.clear()
            roundAt = null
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

    /**
     * What a bundle's folder is called. Saved Messages' keep the message's own id; every channel numbers
     * its messages from one, so the others' are mixed with the chat's, above any message id.
     */
    internal fun idOf(chatId: Long, messageId: Long, saved: Boolean): Long {
        if (saved) return messageId
        var mixed = chatId * -7046029254386353131L xor messageId
        mixed = (mixed xor (mixed ushr 30)) * -4658895280553007687L
        mixed = (mixed xor (mixed ushr 27)) * -7723592293110705685L
        return (mixed xor (mixed ushr 31)) ushr 2 or (1L shl 62)
    }

    /** The message a bundle came in. One kept before [FROM] was written is Saved Messages', with no chat. */
    private class From(val chatId: Long, val messageId: Long, val date: Long)

    private fun fromOf(root: File, bundle: Long): From {
        val folder = folderOf(root, bundle)
        val parts = runCatching { File(folder, FROM).takeIf { it.isFile && it.length() < 200 }?.readText() }.getOrNull()
            ?.trim()?.split(' ')?.mapNotNull { it.toLongOrNull() }
        if (parts?.size == 3) return From(parts[0], parts[1], parts[2])
        return From(0, bundle, folder.lastModified() / 1000)
    }

    /** The bundles held in [root], the newest sent first, so a title sent again replaces the old one. */
    private fun bundles(root: File): List<Long> = root.listFiles().orEmpty()
        .filter { it.isDirectory && it.name.startsWith("b") }
        .mapNotNull { it.name.drop(1).toLongOrNull() }
        .map { it to fromOf(root, it).date }
        .sortedWith(compareByDescending<Pair<Long, Long>> { it.second }.thenByDescending { it.first })
        .map { it.first }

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
     * Keeps the zip [bytes] called [name] as [bundle] in [root], with the message it is [from]. A folder is written beside and moved into
     * place whole. One that describes nothing leaves an empty list, so it is not fetched every time.
     */
    internal fun put(root: File, bundle: Long, bytes: ByteArray, name: String = "", from: String = ""): Boolean {
        val temp = File(root, "tmp-$bundle")
        return try {
            temp.deleteRecursively()
            if (!temp.mkdirs()) return false
            val titles = NfoBundle.read(bytes, bundle, name) { number, picture -> File(temp, "i$number.img").writeBytes(picture) }.orEmpty()
            val json = JSONArray()
            titles.forEach { json.put(it.toJson()) }
            File(temp, TITLES).writeText(json.toString())
            if (from.isNotEmpty()) File(temp, FROM).writeText(from)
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

    /** The newest document already looked at in each chat, so a read stops there. */
    internal fun readMarks(root: File): Map<Long, Long> = runCatching {
        File(root, READ).takeIf { it.isFile && it.length() < 64 * 1024 }?.readLines().orEmpty().mapNotNull { line ->
            val chat = line.substringBefore(' ').toLongOrNull()
            val message = line.substringAfter(' ', "").toLongOrNull()
            if (chat != null && message != null) chat to message else null
        }.toMap()
    }.getOrDefault(emptyMap())

    internal fun mark(root: File, chatId: Long, messageId: Long) {
        val marks = readMarks(root)
        if (marks[chatId] == messageId) return
        val _ = runCatching {
            root.mkdirs()
            File(root, READ).writeText((marks + (chatId to messageId)).entries.joinToString("\n") { "${it.key} ${it.value}" })
        }
    }

    private suspend fun guarded(block: suspend () -> Unit) {
        syncing.withLock {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(TAG, "Reading the viewer's chats failed", e)
            }
        }
    }

    /** Saved Messages on every connection, and the channels and groups the viewer created now and then. */
    private suspend fun syncAll() = guarded {
        val session = Td.sessionFor(Accounts.stamp) ?: return@guarded
        ChatRepository(session.client).savedMessages()?.id?.let { syncChat(session, it, saved = true) }
        val now = System.currentTimeMillis()
        val rest = synchronized(lock) { roundAt?.let { now - it < ROUND_MS } ?: false }
        if (rest || !session.isCurrent()) return@guarded
        val own = ownChats(session.client)
        for (chat in own) if (session.isCurrent()) syncChat(session, chat, saved = false)
        if (own.isNotEmpty() && session.isCurrent()) synchronized(lock) { roundAt = now }
    }

    private suspend fun ownChats(td: TdlClient): List<Long> {
        val found = LinkedHashSet<Long>()
        for (list in listOf(ChatListMain(), ChatListArchive())) {
            for (id in td.getChats(list, SCAN_LIMIT).valueOrNull?.chatIds ?: continue) {
                if (found.size >= MAX_CHATS) return found.toList()
                if (createdByViewer(td, id)) found += id
            }
        }
        return found.toList()
    }

    /** Answered from TDLib's own memory for a chat in the list. A chat that cannot be read is not the viewer's. */
    private suspend fun createdByViewer(td: TdlClient, chatId: Long): Boolean {
        val status = when (val type = td.getChat(chatId).valueOrNull?.type) {
            is ChatTypeSupergroup -> td.getSupergroup(type.supergroupId).valueOrNull?.status
            is ChatTypeBasicGroup -> td.getBasicGroup(type.basicGroupId).valueOrNull?.status
            else -> null
        }
        return status is ChatMemberStatusCreator
    }

    /** Fetches the bundles in [chat] not held yet, and lets go of the ones deleted there. */
    private suspend fun syncChat(session: TdSession, chat: Long, saved: Boolean) {
        val root = dir ?: return
        // A profile switch in between: this account's bundles must not land in the other's folder.
        fun current() = session.isCurrent() && dir == root
        if (!current()) return
        synchronized(lock) { askedAt[chat] = System.currentTimeMillis() }
        val calls = TdChatSubtitleCalls(session.client)
        val held = bundles(root).associateWith { fromOf(root, it) }
            .filterValues { it.chatId == chat || (saved && it.chatId == 0L) }

        val seen = readMarks(root)[chat] ?: 0L
        val found = ArrayList<ChatSubtitles.Doc>()
        var newest = 0L
        var whole = true
        var from = 0L
        for (page in 0 until MAX_PAGES) {
            val answer = calls.documents(chat, 0, from, 0, PAGE)
            if (answer !is ChatSubtitleDocs.Found) {
                whole = false
                break
            }
            newest = maxOf(newest, answer.docs.maxOfOrNull { it.messageId } ?: 0L)
            found += answer.docs.filter { NfoBundle.isBundle(it.fileName) && (saved || it.byViewerOrChat) }
            val next = answer.docs.minOfOrNull { it.messageId } ?: break
            if (next == from || next <= seen) break
            from = next
        }

        var changed = false
        for (doc in found.distinctBy { it.messageId }.take(MAX_BUNDLES)) {
            val bundle = idOf(chat, doc.messageId, saved)
            if (bundle in held) continue
            val fetched = calls.fetch(chat, doc, NfoBundle.MAX_BYTES)
            if (!current()) return
            when (fetched) {
                is ChatSubtitleFetch.Bytes ->
                    if (put(root, bundle, fetched.bytes, doc.fileName, "$chat ${doc.messageId} ${doc.date}")) changed = true else whole = false
                is ChatSubtitleFetch.TooBig, is ChatSubtitleFetch.Gone -> Logger.w(TAG, "A bundle was passed over: ${fetched::class.simpleName}")
                else -> {
                    whole = false
                    Logger.w(TAG, "A bundle could not be fetched: ${fetched::class.simpleName}")
                }
            }
        }
        // Only a message Telegram says is gone: one merely not on the pages read stays.
        val listed = found.mapTo(HashSet()) { it.messageId }
        for ((bundle, origin) in held) {
            if (origin.messageId in listed) continue
            val answer = session.client.getMessage(chat, origin.messageId) as? TdlResult.Failure ?: continue
            if (!current()) return
            if (StaleEntries.classify(answer.code, answer.message) == MessageLookup.Gone(GoneReason.Deleted)) {
                folderOf(root, bundle).deleteRecursively()
                changed = true
            }
        }
        // Not moved past a zip that did not arrive: the next read meets it again.
        if (whole && newest > 0 && current()) mark(root, chat, newest)
        if (changed) reload()
    }
}
