package tools.fmc.companion

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import tools.fmc.companion.wire.Method
import tools.fmc.companion.wire.RpcError
import tools.fmc.companion.wire.RpcStatus
import tools.fmc.companion.wire.buf
import tools.fmc.companion.wire.le32
import tools.fmc.companion.wire.u8

// Generic documents.* service: one direct-children folder per package. Metadata binds opaque 16-byte ids to
// backend documents, never paths supplied by the watch. Writes are bounded, revision checked and journaled for
// idempotent retries. Only UTF-8 .md/.markdown/.txt files are visible.

internal data class DictateDocument(val id: String, val name: String, val modified: Long)

internal interface DictateDocuments {
    fun entries(tree: String): List<DictateDocument> = emptyList()
    fun permit(tree: String): String
    fun children(tree: String): Set<String>
    fun create(tree: String, name: String): String
    fun read(tree: String, document: String): ByteArray?
    fun write(document: String, bytes: ByteArray)
    fun delete(document: String)
}

internal const val DOCUMENT_PAGE_SIZE = 15
internal const val DOCUMENT_NAME_MAX = 48
internal const val DOCUMENT_PREVIEW_MAX = 48
internal const val DOCUMENT_READ_MAX = 2400
internal const val DOCUMENT_READ_RECORD = 120
internal const val DOCUMENT_CONTENT_MAX = 32 * 121 - 36
internal const val DOCUMENT_MAX = 65_536
private const val OP_KEEP = 128

private fun clipUtf8Bytes(text: String, max: Int): String {
    val out = StringBuilder()
    var n = 0
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        val ch = String(Character.toChars(cp))
        val b = ch.toByteArray().size
        if (n + b > max) break
        out.append(ch)
        n += b
        i += Character.charCount(cp)
    }
    return out.toString()
}

private fun decodeUtf8(bytes: ByteArray): String? = runCatching {
    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
}.getOrNull()

private fun fnv1a32(bytes: ByteArray): Long {
    var h = 0x811C9DC5L
    for (b in bytes) h = ((h xor (b.toLong() and 0xFF)) * 0x01000193L) and 0xFFFFFFFFL
    return h
}

private fun rawId(bytes: ByteArray, offset: Int = 0): String =
    bytes.copyOfRange(offset, offset + 16).joinToString("") { "%02x".format(it.toInt() and 255) }

private fun bytesFromId(hex: String): ByteArray = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private fun allowedName(name: String) = name.lowercase().let { it.endsWith(".md") || it.endsWith(".markdown") || it.endsWith(".txt") }

private fun normalizedName(proposed: String): String {
    val cleaned = proposed.replace(Regex("[\\\\/\\p{Cntrl}]+"), " ").trim().trim('.')
    val base = cleaned.ifEmpty { "Note" }
    val withExt = if (allowedName(base)) base else "$base.md"
    val ext = listOf(".markdown", ".md", ".txt").first { withExt.lowercase().endsWith(it) }
    val stem = withExt.dropLast(ext.length)
    return clipUtf8Bytes(stem, DOCUMENT_NAME_MAX - ext.length).ifEmpty { "Note" } + ext
}

private fun previewOf(bytes: ByteArray): String {
    val text = decodeUtf8(bytes)?.removePrefix("\uFEFF") ?: return ""
    val date = Regex("^[A-Z][a-z]+ \\d{1,2}, \\d{4}$")
    for (raw in text.lineSequence()) {
        val line = raw.trim().replace(Regex("\\s+"), " ")
        if (line.isEmpty() || line.startsWith("#") || line.startsWith("<!--") || date.matches(line)) continue
        return clipUtf8Bytes(line, DOCUMENT_PREVIEW_MAX)
    }
    return ""
}

internal class DocumentStore(private val root: File, private val backend: DictateDocuments) {
    private data class Mapping(val id: String, val uri: String, var name: String, var deleted: Boolean)
    private data class Op(val op: String, var done: Boolean, val id: String, val rev: Long, val name: String, val kind: String)
    private data class Snapshot(val total: Int, val entries: List<ByteArray>)

    private val rng = SecureRandom()
    private val snapshots = mutableMapOf<String, Snapshot>()
    private val states = mutableMapOf<String, JSONObject>()

    private fun stateFile(pkg: String) = File(root, pkg.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".json")

    private fun load(pkg: String): JSONObject = states.getOrPut(pkg) {
        val file = stateFile(pkg)
        val state = if (file.exists()) runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() } else JSONObject()
        if (pkg == "dictate" && state.optString("folder").isEmpty()) {
            val legacy = File(root.parentFile, "dictate/folder.json")
            if (legacy.exists()) {
                runCatching { JSONObject(legacy.readText()) }.getOrNull()?.let { old ->
                    val uri = old.optString("uri")
                    if (uri.isNotEmpty()) {
                        state.put("folder", uri)
                        state.put("folder_name", old.optString("name"))
                        save(pkg, state)
                    }
                }
            }
        }
        state
    }

    private fun save(pkg: String, state: JSONObject) {
        check(root.mkdirs() || root.isDirectory)
        val tmp = File(root, stateFile(pkg).name + ".tmp")
        FileOutputStream(tmp).use { it.write(state.toString().toByteArray()); it.fd.sync() }
        Files.move(tmp.toPath(), stateFile(pkg).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun folder(pkg: String, state: JSONObject): String? = state.optString("folder").takeIf { it.isNotEmpty() }

    fun hasFolder(pkg: String): Boolean = folder(pkg, load(pkg)) != null

    @Synchronized fun select(pkg: String, tree: String): String {
        val name = backend.permit(tree)
        val state = load(pkg)
        val changed = state.optString("folder") != tree
        state.put("folder", tree)
        state.put("folder_name", name)
        if (changed) {
            state.remove("mappings")
            state.remove("ops")
        }
        save(pkg, state)
        snapshots.keys.removeAll { it.startsWith("$pkg|") }
        return name
    }

    fun folderName(pkg: String): String? = load(pkg).optString("folder_name").takeIf { it.isNotEmpty() }

    private fun mappings(state: JSONObject): MutableList<Mapping> {
        val arr = state.optJSONArray("mappings") ?: JSONArray()
        val out = mutableListOf<Mapping>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out += Mapping(o.optString("id"), o.optString("uri"), o.optString("name"), o.optBoolean("deleted"))
        }
        return out
    }

    private fun storeMappings(state: JSONObject, list: List<Mapping>, retainedIds: Set<String> = emptySet()) {
        val live = list.filter { !it.deleted }
        val tombstones = list.filter { it.deleted }
        val keptTombstones = (tombstones.filter { it.id in retainedIds } + tombstones.filter { it.id !in retainedIds }.takeLast(OP_KEEP)).distinctBy { it.id }
        state.put("mappings", JSONArray().also { a ->
            for (m in live + keptTombstones) a.put(JSONObject().put("id", m.id).put("uri", m.uri).put("name", m.name).put("deleted", m.deleted))
        })
    }

    private fun ops(state: JSONObject): MutableList<Op> {
        val arr = state.optJSONArray("ops") ?: JSONArray()
        val out = mutableListOf<Op>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out += Op(o.optString("op"), o.optBoolean("done"), o.optString("id"), o.optLong("rev"), o.optString("name"), o.optString("kind"))
        }
        return out
    }

    private fun storeOps(state: JSONObject, list: List<Op>) {
        val kept = list.takeLast(OP_KEEP)
        state.put("ops", JSONArray().also { a ->
            for (o in kept) a.put(JSONObject().put("op", o.op).put("done", o.done).put("id", o.id)
                .put("rev", o.rev).put("name", o.name).put("kind", o.kind))
        })
    }

    private fun randomId(): String {
        val b = ByteArray(16).also(rng::nextBytes)
        return rawId(b)
    }

    private fun extOf(name: String) = listOf(".markdown", ".md", ".txt").first { name.lowercase().endsWith(it) }

    private fun clipNameKeepingExt(name: String): String {
        if (name.toByteArray().size <= DOCUMENT_NAME_MAX) return name
        if (!allowedName(name)) return clipUtf8Bytes(name, DOCUMENT_NAME_MAX)
        val ext = extOf(name)
        val stem = name.dropLast(ext.length)
        return clipUtf8Bytes(stem, DOCUMENT_NAME_MAX - ext.length) + ext
    }

    private fun uniqueName(tree: String, wanted: String): String {
        val taken = backend.children(tree)
        if (wanted !in taken) return wanted
        val ext = extOf(wanted)
        val stem = wanted.dropLast(ext.length)
        var n = 2
        while (true) {
            val suffix = "-$n"
            val candidate = clipUtf8Bytes(stem, DOCUMENT_NAME_MAX - ext.length - suffix.length) + suffix + ext
            if (candidate !in taken) return candidate
            n++
        }
    }

    private fun changeRecord(id: String, rev: Long, name: String): ByteArray {
        val nameBytes = clipUtf8Bytes(name, DOCUMENT_NAME_MAX).toByteArray()
        return buf {
            u8(0); add(bytesFromId(id)); le32(rev); u8(nameBytes.size); add(nameBytes)
        }
    }

    private fun entryRecord(m: Mapping, rev: Long, name: String, preview: String): ByteArray {
        val n = clipUtf8Bytes(name, DOCUMENT_NAME_MAX).toByteArray()
        val p = clipUtf8Bytes(preview, DOCUMENT_PREVIEW_MAX).toByteArray()
        return buf {
            add(bytesFromId(m.id)); le32(rev)
            u8(n.size); add(n); u8(p.size); add(p)
        }
    }

    private fun listRecord(total: Int, snapshot: Long, entries: List<ByteArray>): List<ByteArray> = listOf(
        buf { le32(total.toLong()); le32(snapshot) }) + entries

    private fun readRecord(rev: Long, offset: Int, content: ByteArray, end: Int): List<ByteArray> {
        val head = buf { u8(if (end < content.size) 1 else 0); le32(offset.toLong()); le32(rev) }
        val chunks = if (end > offset) (offset until end).chunked(DOCUMENT_READ_RECORD)
            .map { content.copyOfRange(it.first(), it.last() + 1) } else emptyList()
        return listOf(head) + chunks
    }

    private fun scan(pkg: String, state: JSONObject, tree: String): Snapshot {
        val list = mappings(state)
        val entries = runCatching { backend.entries(tree) }.getOrElse { throw RpcError(RpcStatus.UNAVAILABLE) }
            .filter { allowedName(it.name) }.sortedWith(compareByDescending<DictateDocument> { it.modified }.thenBy { it.name })
        val present = entries.map { it.id }.toSet()
        list.removeAll { !it.deleted && it.uri !in present }
        val out = mutableListOf<ByteArray>()
        for (e in entries) {
            val clipped = clipNameKeepingExt(e.name)
            var m = list.firstOrNull { it.uri == e.id && !it.deleted }
            if (m == null) {
                m = Mapping(randomId(), e.id, clipped, false)
                list += m
            } else {
                m.name = clipped
            }
            val bytes = runCatching { backend.read(tree, e.id) }.getOrNull() ?: continue
            if (bytes.size > DOCUMENT_MAX || decodeUtf8(bytes) == null) continue
            val preview = previewOf(bytes)
            out += entryRecord(m, fnv1a32(bytes), m.name, preview)
        }
        val retainedIds = ops(state).map { it.id }.toSet()
        storeMappings(state, list, retainedIds)
        save(pkg, state)
        return Snapshot(out.size, out)
    }

    private fun completed(pkg: String, state: JSONObject, tree: String, operation: String): List<ByteArray>? {
        val journal = ops(state)
        val op = journal.firstOrNull { it.op == operation } ?: return null
        if (!op.done) {
            when (op.kind) {
                "create" -> {
                    val list = mappings(state)
                    val existing = list.firstOrNull { it.id == op.id && !it.deleted }
                    val entry = existing?.let { DictateDocument(it.uri, it.name, 0L) }
                        ?: runCatching { backend.entries(tree) }.getOrNull()?.firstOrNull { it.name == op.name }
                        ?: return null
                    val bytes = runCatching { backend.read(tree, entry.id) }.getOrNull() ?: return null
                    val rev = fnv1a32(bytes)
                    if (existing == null) list += Mapping(op.id, entry.id, op.name, false)
                    journal.removeAll { it.op == operation }
                    journal += Op(op.op, true, op.id, rev, op.name, "create")
                    storeOps(state, journal)
                    storeMappings(state, list, journal.map { it.id }.toSet())
                    save(pkg, state)
                    return listOf(changeRecord(op.id, rev, op.name))
                }
                "write", "append" -> {
                    val m = mappings(state).firstOrNull { it.id == op.id && !it.deleted } ?: return null
                    val current = runCatching { backend.read(tree, m.uri) }.getOrNull() ?: return null
                    if (fnv1a32(current) != op.rev) return null
                    op.done = true
                    storeOps(state, journal)
                    save(pkg, state)
                }
                "delete" -> {
                    val list = mappings(state)
                    val m = list.firstOrNull { it.id == op.id } ?: return null
                    if (runCatching { backend.read(tree, m.uri) }.getOrNull() != null) return null
                    m.deleted = true
                    op.done = true
                    storeMappings(state, list, journal.map { it.id }.toSet())
                    storeOps(state, journal)
                    save(pkg, state)
                }
                else -> return null
            }
        }
        return if (op.kind == "delete") listOf(changeRecord(op.id, 0, "")) else listOf(changeRecord(op.id, op.rev, op.name))
    }

    @Synchronized fun documents(pkg: String, method: Int, args: ByteArray): List<ByteArray> {
        val state = load(pkg)
        val tree = folder(pkg, state) ?: throw RpcError(RpcStatus.UNAVAILABLE)
        return when (method) {
            Method.DOC_LIST -> {
                if (args.size != 8) throw RpcError(RpcStatus.BAD_REQUEST)
                val offset = args.le32(0)
                if (offset < 0 || offset > Int.MAX_VALUE) throw RpcError(RpcStatus.BAD_REQUEST)
                val requested = args.le32(4)
                val snap: Snapshot
                val token: Long
                if (requested == 0L) {
                    snap = scan(pkg, state, tree)
                    token = (rng.nextInt().toLong() and 0xFFFFFFFFL).takeIf { it != 0L } ?: 1L
                    snapshots.keys.removeAll { it.startsWith("$pkg|") }
                    snapshots["$pkg|$token"] = snap
                } else {
                    token = requested
                    snap = snapshots["$pkg|$requested"] ?: throw RpcError(RpcStatus.CONFLICT)
                }
                if (offset > snap.total) throw RpcError(RpcStatus.BAD_REQUEST)
                val out = snap.entries.drop(offset.toInt()).take(DOCUMENT_PAGE_SIZE)
                listRecord(snap.total, token, out)
            }
            Method.DOC_READ -> {
                if (args.size != 20) throw RpcError(RpcStatus.BAD_REQUEST)
                val id = rawId(args)
                val requested = args.le32(16)
                if (requested < 0 || requested > Int.MAX_VALUE) throw RpcError(RpcStatus.BAD_REQUEST)
                val m = mappings(state).firstOrNull { it.id == id && !it.deleted } ?: throw RpcError(RpcStatus.NOT_FOUND)
                val bytes = runCatching { backend.read(tree, m.uri) }.getOrNull() ?: throw RpcError(RpcStatus.NOT_FOUND)
                if (bytes.size > DOCUMENT_MAX || decodeUtf8(bytes) == null) throw RpcError(RpcStatus.UNAVAILABLE)
                if (requested > bytes.size) throw RpcError(RpcStatus.BAD_REQUEST)
                var start = requested.toInt()
                while (start > 0 && start < bytes.size && (bytes[start].toInt() and 0xC0) == 0x80) start--
                var end = minOf(start.toLong() + DOCUMENT_READ_MAX, bytes.size.toLong()).toInt()
                while (end < bytes.size && (bytes[end].toInt() and 0xC0) == 0x80) end--
                readRecord(fnv1a32(bytes), start, bytes, end)
            }
            Method.DOC_CREATE -> create(pkg, state, tree, args)
            Method.DOC_WRITE, Method.DOC_APPEND -> mutate(pkg, state, tree, method == Method.DOC_APPEND, args)
            Method.DOC_DELETE -> delete(pkg, state, tree, args)
            else -> throw RpcError(RpcStatus.BAD_REQUEST)
        }
    }

    private fun create(pkg: String, state: JSONObject, tree: String, args: ByteArray): List<ByteArray> {
        if (args.size < 17) throw RpcError(RpcStatus.BAD_REQUEST)
        val op = rawId(args)
        val nameLen = args.u8(16)
        if (nameLen !in 1..96 || args.size != 17 + nameLen) throw RpcError(RpcStatus.BAD_REQUEST)
        val proposed = decodeUtf8(args.copyOfRange(17, 17 + nameLen)) ?: throw RpcError(RpcStatus.BAD_REQUEST)
        completed(pkg, state, tree, op)?.let { return it }
        val finalName = uniqueName(tree, normalizedName(proposed))
        val id = randomId()
        val journal = ops(state)
        journal.removeAll { it.op == op }
        journal += Op(op, false, id, 0, finalName, "create")
        storeOps(state, journal)
        save(pkg, state)
        val uri = backend.create(tree, finalName)
        val created = runCatching { backend.read(tree, uri) }.getOrNull() ?: ByteArray(0)
        val rev = fnv1a32(created)
        val list = mappings(state)
        list += Mapping(id, uri, finalName, false)
        journal.removeAll { o -> o.op == op }
        journal += Op(op, true, id, rev, finalName, "create")
        storeOps(state, journal)
        storeMappings(state, list, journal.map { it.id }.toSet())
        save(pkg, state)
        return listOf(changeRecord(id, rev, finalName))
    }

    private fun mutate(pkg: String, state: JSONObject, tree: String, append: Boolean, args: ByteArray): List<ByteArray> {
        if (args.size < 36 || args.size > 36 + DOCUMENT_CONTENT_MAX) throw RpcError(RpcStatus.BAD_REQUEST)
        val op = rawId(args)
        val id = rawId(args, 16)
        val expected = args.le32(32)
        val content = args.copyOfRange(36, args.size)
        completed(pkg, state, tree, op)?.let { return it }
        val mappings = mappings(state)
        val m = mappings.firstOrNull { it.id == id && !it.deleted } ?: throw RpcError(RpcStatus.NOT_FOUND)
        val current = runCatching { backend.read(tree, m.uri) }.getOrNull() ?: throw RpcError(RpcStatus.NOT_FOUND)
        val currentRev = fnv1a32(current)
        if (currentRev != expected) throw RpcError(RpcStatus.CONFLICT)
        if (decodeUtf8(current) == null || decodeUtf8(content) == null) throw RpcError(RpcStatus.BAD_REQUEST)
        val next = if (append) current + content else content
        if (next.size > DOCUMENT_MAX) throw RpcError(RpcStatus.TOO_LARGE)
        val rev = fnv1a32(next)
        val journal = ops(state)
        journal.removeAll { it.op == op }
        journal += Op(op, false, id, rev, m.name, if (append) "append" else "write")
        storeOps(state, journal)
        save(pkg, state)
        backend.write(m.uri, next)
        val verified = backend.read(tree, m.uri) ?: throw RpcError(RpcStatus.UNAVAILABLE)
        if (!verified.contentEquals(next)) throw RpcError(RpcStatus.UNAVAILABLE)
        val stored = ops(state)
        stored.firstOrNull { it.op == op }?.done = true
        storeOps(state, stored)
        save(pkg, state)
        return listOf(changeRecord(id, rev, m.name))
    }

    private fun delete(pkg: String, state: JSONObject, tree: String, args: ByteArray): List<ByteArray> {
        if (args.size != 36) throw RpcError(RpcStatus.BAD_REQUEST)
        val op = rawId(args)
        val id = rawId(args, 16)
        val expected = args.le32(32)
        completed(pkg, state, tree, op)?.let { return it }
        val mappings = mappings(state)
        val m = mappings.firstOrNull { it.id == id && !it.deleted } ?: throw RpcError(RpcStatus.NOT_FOUND)
        val current = runCatching { backend.read(tree, m.uri) }.getOrNull() ?: throw RpcError(RpcStatus.NOT_FOUND)
        if (fnv1a32(current) != expected) throw RpcError(RpcStatus.CONFLICT)
        val journal = ops(state)
        journal.removeAll { it.op == op }
        journal += Op(op, false, id, 0, "", "delete")
        storeOps(state, journal)
        save(pkg, state)
        try {
            backend.delete(m.uri)
        } catch (e: Exception) {
            journal.removeAll { it.op == op }
            storeOps(state, journal)
            save(pkg, state)
            throw e
        }
        m.deleted = true
        storeMappings(state, mappings, journal.map { it.id }.toSet())
        val stored = ops(state)
        stored.firstOrNull { it.op == op }?.done = true
        storeOps(state, stored)
        save(pkg, state)
        return listOf(changeRecord(id, 0, ""))
    }
}

internal val documentStore by lazy {
    DocumentStore(File(appContext.noBackupFilesDir, "documents"), AndroidDictateDocuments(appContext))
}

internal fun selectDocumentFolder(pkg: String, tree: String) = documentStore.select(pkg, tree)
internal fun documentFolderName(pkg: String) = documentStore.folderName(pkg)
internal fun hasDocumentFolder(pkg: String) = documentStore.hasFolder(pkg)
