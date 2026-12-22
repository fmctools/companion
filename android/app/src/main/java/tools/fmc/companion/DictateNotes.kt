package tools.fmc.companion

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import tools.fmc.companion.wire.NoteResult
import tools.fmc.companion.wire.RpcError
import tools.fmc.companion.wire.RpcStatus
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

internal data class DictateDocument(val id: String, val name: String, val modified: Long)

internal interface DictateDocuments {
    fun entries(tree: String): List<DictateDocument> = emptyList()
    fun permit(tree: String): String
    fun children(tree: String): Set<String>
    fun create(tree: String, name: String): String
    fun read(tree: String, document: String): ByteArray?
    fun line(tree: String, document: String): String =
        runCatching { read(tree, document) }.getOrNull()?.let(::dictateSnippet).orEmpty()
    fun write(document: String, bytes: ByteArray)
    fun delete(document: String)
}

private val dictateDate = Regex("^[A-Z][a-z]+ \\d{1,2}, \\d{4}$")

private fun clipUtf8(text: String, max: Int): String {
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

internal fun dictateSnippet(bytes: ByteArray?): String {
    if (bytes == null) return ""
    val text = bytes.decodeToString().removePrefix("\uFEFF")
    for (raw in text.lineSequence()) {
        val line = raw.trim().replace(Regex("\\s+"), " ")
        if (line.isEmpty() || line.startsWith("#") || line.startsWith("<!--") || dictateDate.matches(line)) continue
        return clipUtf8(line, 48)
    }
    return ""
}

internal fun readableDate(timestamp: String): String = runCatching {
    DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US)
        .withZone(ZoneId.systemDefault()).format(Instant.parse(timestamp))
}.getOrElse { timestamp.substringBefore('T') }

private fun appendSection(content: StringBuilder, timestamp: String, text: String) {
    if (content.isNotEmpty()) {
        if (!content.endsWith("\n")) content.append('\n')
        content.append('\n')
    }
    content.append(readableDate(timestamp)).append("\n\n").append(text).append('\n')
}

internal class DictateNotes(private val root: File, private val documents: DictateDocuments) {
    data class Status(val folder: String? = null, val pending: Int = 0, val failed: Boolean = false,
                      val recovered: Boolean = false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val status = MutableStateFlow(Status())

    private fun file(name: String) = File(root, "$name.json")
    private fun load(name: String): JSONObject? {
        val file = file(name)
        return if (file.exists()) JSONObject(file.readText()) else null
    }

    private fun save(name: String, value: JSONObject) {
        check(root.mkdirs() || root.isDirectory)
        val temporary = File(root, "$name.tmp")
        FileOutputStream(temporary).use {
            it.write(value.toString().toByteArray())
            it.fd.sync()
        }
        Files.move(temporary.toPath(), file(name).toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun nextNumber(): Int {
        val saved = load("counter")?.optInt("count") ?: 0
        var highest = 0
        for (id in notes()) {
            val title = load(id)?.optString("title") ?: continue
            Regex("^(?:Dicate|Dictate) #(\\d+)$").find(title)?.groupValues?.get(1)?.toIntOrNull()?.let {
                if (it > highest) highest = it
            }
        }
        val next = maxOf(saved, highest) + 1
        save("counter", JSONObject().put("count", next))
        return next
    }

    private fun notes() = root.listFiles().orEmpty().mapNotNull { path ->
        val name = path.name.substringBefore(".json")
        name.takeIf { it.length == 32 && path.name.endsWith(".json") }
    }

    @Synchronized fun start(selected: String?): Pair<String, String> {
        if (selected != null && (load(selected) == null || load(selected)!!.optBoolean("deleted")))
            throw RpcError(RpcStatus.UNAVAILABLE)
        val operation = UUID.randomUUID().toString().replace("-", "")
        return operation to (selected ?: operation)
    }

    @Synchronized fun result(operation: String): NoteResult? {
        for (id in notes()) {
            val note = checkNotNull(load(id))
            val sections = note.getJSONArray("sections")
            for (i in 0 until sections.length()) {
                val section = sections.getJSONObject(i)
                if (section.getString("operation") == operation) {
                    val destination = load("folder")?.getString("uri")
                    val pending = i >= note.optInt("exported") || note.optJSONObject("location")?.optString("tree") != destination
                    return NoteResult(id, pending, section.getString("text"))
                }
            }
        }
        return null
    }

    @Synchronized fun commit(operation: String, id: String, text: String): NoteResult {
        result(operation)?.let { return it }
        val timestamp = Instant.now().toString()
        val note = load(id) ?: nextNumber().let { number ->
            val title = "Dicate #$number"
            JSONObject().put("title", title).put("sections", JSONArray()).put("recovery", "# $title")
        }
        note.getJSONArray("sections").put(JSONObject().put("operation", operation).put("time", timestamp).put("text", text))
        save(id, note)
        exportAll()
        return runCatching { result(operation) }.getOrNull() ?: NoteResult(id, true, text)
    }

    // IDs are persisted bindings to documents, never file paths supplied by the watch.
    @Synchronized fun browse(args: ByteArray): List<ByteArray> {
        val tree = load("folder")?.getString("uri") ?: throw RpcError(RpcStatus.UNAVAILABLE)
        fun id(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        fun bytes(id: String) = id.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        fun number(at: Int): Int {
            val n = java.nio.ByteBuffer.wrap(args, at, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
            if (n < 0) throw RpcError(RpcStatus.BAD_REQUEST)
            return n
        }
        when (args.firstOrNull()?.toInt()) {
            6, 9 -> {
                if (args.size != 5) throw RpcError(RpcStatus.BAD_REQUEST)
                val offset = number(1)
                val detailed = args[0].toInt() == 9
                val known = notes().filter { load(it)?.optBoolean("deleted") != true }.associateBy { load(it)?.optJSONObject("location")?.let { l ->
                    if (l.optString("tree") == tree) l.optString("doc") else null
                } }
                val entries = documents.entries(tree).filter { it.name.substringAfterLast('.', "").lowercase() in setOf("md", "txt", "markdown") }
                    .sortedWith(compareByDescending<DictateDocument> { it.modified }.thenBy { it.id })
                val result = mutableListOf(java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(entries.size).array())
                for (entry in entries.drop(offset).take(15)) {
                    val key = known[entry.id] ?: UUID.randomUUID().toString().replace("-", "").also {
                        save(it, JSONObject().put("title", entry.name).put("sections", JSONArray())
                            .put("recovery", "").put("exported", 0).put("location", location(tree, entry.id)))
                    }
                    val name = clipUtf8(entry.name, 48).toByteArray()
                    if (!detailed) {
                        result.add(bytes(key) + name)
                    } else {
                        val line = clipUtf8(documents.line(tree, entry.id), 48).toByteArray()
                        result.add(bytes(key) + byteArrayOf(name.size.toByte()) + name + byteArrayOf(line.size.toByte()) + line)
                    }
                }
                return result
            }
            7, 8 -> {
                val deleting = args[0].toInt() == 8
                if (args.size != if (deleting) 17 else 21) throw RpcError(RpcStatus.BAD_REQUEST)
                val key = id(args.copyOfRange(1, 17))
                val note = load(key) ?: throw RpcError(RpcStatus.UNAVAILABLE)
                val place = note.optJSONObject("location") ?: throw RpcError(RpcStatus.UNAVAILABLE)
                if (place.getString("tree") != tree) throw RpcError(RpcStatus.UNAVAILABLE)
                if (deleting) {
                    note.put("deleted", true)
                    save(key, note) // prevents export retry from resurrecting a deleted file after a crash
                    try { documents.delete(place.getString("doc")) }
                    catch (e: Exception) { note.put("deleted", false); save(key, note); throw e }
                    return emptyList()
                }
                val text = read(place) ?: throw RpcError(RpcStatus.UNAVAILABLE)
                val content = text.toByteArray()
                var start = number(17)
                if (start > content.size) throw RpcError(RpcStatus.BAD_REQUEST)
                while (start > 0 && start < content.size && content[start].toInt() and 0xc0 == 0x80) start--
                var end = minOf(start.toLong() + 2400, content.size.toLong()).toInt()
                while (end < content.size && content[end].toInt() and 0xc0 == 0x80) end--
                return listOf(byteArrayOf(if (end < content.size) 1 else 0) + java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(start).array()) +
                    content.copyOfRange(start, end).toList().chunked(120).map { it.toByteArray() }
            }
            else -> throw RpcError(RpcStatus.BAD_REQUEST)
        }
    }

    fun retry() = scope.launch { exportAll() }

    fun select(tree: String) = scope.launch {
        synchronized(this@DictateNotes) {
            val selected = runCatching {
                save("folder", JSONObject().put("uri", tree).put("name", documents.permit(tree)))
            }
            if (selected.isSuccess) exportAll() else status.value = status.value.copy(failed = true)
        }
    }

    private fun location(tree: String, doc: String) = JSONObject().put("tree", tree).put("doc", doc)

    private fun read(location: JSONObject): String? {
        val bytes = documents.read(location.getString("tree"), location.getString("doc")) ?: return null
        return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    }

    private fun reserve(tree: String, name: String): JSONObject {
        val taken = documents.children(tree)
        var candidate = "$name.md"
        var suffix = 1
        while (candidate in taken) candidate = "$name-${suffix++}.md"
        return location(tree, documents.create(tree, candidate))
    }

    // Record the intended bytes before touching a document. On retry an already-written
    // copy is recognized and only the remaining verification or removal is performed.
    private fun export(id: String, note: JSONObject, tree: String) {
        val sections = note.getJSONArray("sections")
        var transaction = note.optJSONObject("transaction")
        if (transaction != null && transaction.getJSONObject("target").getString("tree") != tree) {
            // The user may switch away from a revoked folder with a write in progress.
            val previous = transaction
            runCatching { deliver(previous) }.onSuccess { conflict ->
                if (conflict) note.put("recovered", true)
                finishExport(id, note, previous)
            }.onFailure {
                note.put("recovered", true).remove("transaction")
                save(id, note)
            }
            transaction = null
        }
        if (transaction == null) {
            val old = note.optJSONObject("location")
            val exported = note.optInt("exported")
            val moving = old != null && old.getString("tree") != tree
            if (!moving && old != null && exported == sections.length()) return
            val original = old?.let {
                if (moving) runCatching { read(it) }.getOrNull() else read(it)
            }
            if (old != null && original == null) note.put("recovered", true)
            val content = buildString {
                append(original ?: note.getString("recovery"))
                for (i in exported until sections.length()) {
                    val section = sections.getJSONObject(i)
                    appendSection(this, section.getString("time"), section.getString("text"))
                }
            }
            val target = if (old != null && original != null && !moving) old
                else reserve(tree, note.getString("title"))
            transaction = JSONObject().put("target", target).put("content", content)
                .put("base", if (target === old) original else "").put("count", sections.length())
            if (moving && original != null) transaction.put("old", old).put("original", original)
            note.put("transaction", transaction)
            save(id, note)
        }
        val conflict = deliver(transaction)
        if (conflict) note.put("recovered", true)
        finishExport(id, note, transaction)
        if (note.optInt("exported") < sections.length()) export(id, note, tree)
    }

    private fun finishExport(id: String, note: JSONObject, transaction: JSONObject) {
        note.put("location", transaction.getJSONObject("target"))
            .put("recovery", transaction.getString("content")).put("exported", transaction.getInt("count"))
            .remove("transaction")
        save(id, note)
    }

    private fun deliver(transaction: JSONObject): Boolean {
        val target = transaction.getJSONObject("target")
        val content = transaction.getString("content")
        val bytes = content.toByteArray()
        val tree = target.getString("tree")
        val doc = target.getString("doc")
        val current = checkNotNull(documents.read(tree, doc))
        if (!current.contentEquals(bytes)) {
            // SAF providers may truncate in place. An interrupted write leaves a byte prefix.
            val partial = current.size < bytes.size && current.indices.all { current[it] == bytes[it] }
            check(current.contentEquals(transaction.getString("base").toByteArray()) || partial)
            documents.write(doc, bytes)
        }
        check(documents.read(tree, doc)?.contentEquals(bytes) == true)
        val old = transaction.optJSONObject("old") ?: return false
        val original = runCatching { read(old) }.getOrElse { return true }
        if (original == null) return false
        if (original != transaction.getString("original")) return true
        return try {
            documents.delete(old.getString("doc"))
            false
        } catch (_: SecurityException) {
            true
        }
    }

    @Synchronized private fun exportAll() {
        val folder = runCatching { load("folder") }.getOrNull()
        val uri = folder?.optString("uri")
        var pending = 0
        var failed = false
        var recovered = false
        for (id in notes()) {
            runCatching {
                val note = checkNotNull(load(id))
                if (note.optBoolean("deleted")) return@runCatching
                if (uri != null) runCatching { export(id, note, uri) }.onFailure { failed = true }
                val saved = checkNotNull(load(id))
                val count = saved.getJSONArray("sections").length()
                pending += if (saved.optJSONObject("location")?.optString("tree") == uri)
                    count - saved.optInt("exported") else count
                recovered = recovered || saved.optBoolean("recovered")
            }.onFailure { failed = true }
        }
        status.value = Status(folder?.optString("name"), pending, failed || pending > 0, recovered)
    }
}
