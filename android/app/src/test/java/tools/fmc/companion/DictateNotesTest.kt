package tools.fmc.companion

import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class DictateNotesTest {
    private class Documents : DictateDocuments {
        val files = mutableMapOf<String, ByteArray>()
        val revoked = mutableSetOf<String>()
        var interruptWrite = false
        var interruptRemoval = false

        override fun permit(tree: String): String {
            revoked.remove(tree)
            return tree
        }

        override fun entries(tree: String): List<DictateDocument> = children(tree).mapIndexed { index, name ->
            DictateDocument("$tree/$name", name, index.toLong())
        }

        override fun children(tree: String): Set<String> {
            if (tree in revoked) throw SecurityException()
            return files.keys.filter { it.startsWith("$tree/") }.map { it.substringAfter('/') }.toSet()
        }

        override fun create(tree: String, name: String): String =
            "$tree/$name".also { check(files.putIfAbsent(it, byteArrayOf()) == null) }

        override fun read(tree: String, document: String): ByteArray? {
            children(tree)
            return files[document]
        }

        override fun write(document: String, bytes: ByteArray) {
            if (interruptWrite) {
                files[document] = bytes.copyOf(bytes.size - 3)
                throw IOException("interrupted write")
            }
            files[document] = bytes
        }

        override fun delete(document: String) {
            if (interruptRemoval) throw IOException("interrupted removal")
            files.remove(document)
        }
    }

    @Test fun directoryPagingExternalAppendAndConfirmedFileDeletion() = runBlocking {
        val root = createTempDirectory("dictate-browser").toFile()
        try {
            val docs = Documents()
            for (i in 0..25) docs.files["notes/external-$i.md"] = "External $i".toByteArray()
            docs.files["notes/image.png"] = byteArrayOf(0)
            val notes = DictateNotes(root, docs)
            notes.select("notes").join()
            fun list(offset: Int) = notes.browse(byteArrayOf(6) + java.nio.ByteBuffer.allocate(4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(offset).array())
            val first = list(0)
            assertEquals(26, java.nio.ByteBuffer.wrap(first[0]).order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
            assertEquals(16, first.size)
            assertEquals(12, list(15).size)
            assertEquals(1, list(30).size)
            val id = first[1].copyOfRange(0, 16)
            val name = first[1].copyOfRange(16, first[1].size).toString(Charsets.UTF_8)
            val key = id.joinToString("") { "%02x".format(it.toInt() and 255) }
            assertTrue(list(0)[1].copyOfRange(0,16).contentEquals(id))
            val read = notes.browse(byteArrayOf(7) + id + byteArrayOf(0,0,0,0))
            assertTrue(read[1].contentEquals(docs.files.getValue("notes/$name")))
            val (op, selected) = notes.start(key)
            notes.commit(op, selected, "Appended")
            val content = docs.files.getValue("notes/$name").toString(Charsets.UTF_8)
            assertTrue(content.startsWith("External")); assertTrue(content.contains("Appended"))
            notes.browse(byteArrayOf(8) + id)
            assertFalse("notes/$name" in docs.files)
            notes.retry().join()
            DictateNotes(root, docs).retry().join()
            assertFalse("notes/$name" in docs.files)
        } finally { root.deleteRecursively() }
    }

    @Test fun deletionFailureKeepsTheFileAndLongUtf8NotesCanBePaged() = runBlocking {
        val root = createTempDirectory("dictate-reader").toFile()
        try {
            val docs = Documents()
            val original = "🌍 hello ".repeat(1000).toByteArray()
            docs.files["notes/long.txt"] = original
            val notes = DictateNotes(root, docs)
            notes.select("notes").join()
            val id = notes.browse(byteArrayOf(6,0,0,0,0))[1].copyOfRange(0,16)
            var offset = 0
            val collected = java.io.ByteArrayOutputStream()
            while (true) {
                val records = notes.browse(byteArrayOf(7) + id + java.nio.ByteBuffer.allocate(4)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(offset).array())
                val page = records.drop(1).fold(byteArrayOf()) { a, b -> a + b }
                collected.write(page); offset += page.size
                if (records[0][0].toInt() == 0) break
            }
            assertTrue(original.contentEquals(collected.toByteArray()))
            docs.interruptRemoval = true
            assertTrue(runCatching { notes.browse(byteArrayOf(8) + id) }.isFailure)
            assertTrue("notes/long.txt" in docs.files)
            docs.interruptRemoval = false
            notes.browse(byteArrayOf(8) + id)
            assertFalse("notes/long.txt" in docs.files)
        } finally { root.deleteRecursively() }
    }

    @Test fun pendingSectionsSurviveRestartAndAppendToExternalEdits() = runBlocking {
        val root = createTempDirectory("dictate").toFile()
        try {
            val documents = Documents()
            var notes = DictateNotes(root, documents)
            val (first, id) = notes.start(null)
            assertTrue(notes.commit(first, id, "First section").pending)
            assertEquals(1, notes.status.value.pending)

            notes = DictateNotes(root, documents)
            notes.retry().join()
            assertTrue(notes.result(first)!!.pending)
            notes.select("notes").join()
            assertFalse(notes.result(first)!!.pending)
            val file = documents.files.keys.single()
            documents.files[file] = documents.files.getValue(file) + "Edited outside\n".toByteArray()
            val (second, selected) = notes.start(id)
            assertEquals(id, selected)
            documents.revoked += "notes"
            assertTrue(notes.commit(second, id, "Second section").pending)
            assertTrue(notes.status.value.failed)
            notes = DictateNotes(root, documents)
            notes.select("notes").join()

            val result = notes.commit(second, id, "Duplicate")
            assertEquals("Second section", result.text)
            assertFalse(result.pending)
            assertEquals(0, notes.status.value.pending)
            assertEquals(listOf(file), documents.files.keys.toList())
            val text = documents.files.getValue(file).decodeToString()
            assertTrue("Edited outside" in text)
            assertEquals(1, Regex("First section").findAll(text).count())
            assertEquals(1, Regex("Second section").findAll(text).count())
            assertFalse("Duplicate" in text)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun folderMoveVerifiesBeforeRemovalAndResumesAroundACollision() = runBlocking {
        val root = createTempDirectory("dictate").toFile()
        try {
            val documents = Documents()
            var notes = DictateNotes(root, documents)
            notes.select("old").join()
            val (operation, id) = notes.start(null)
            notes.commit(operation, id, "Keep this")
            val original = documents.files.keys.single()
            val collision = "new/" + original.substringAfter('/')
            documents.files[collision] = "Unrelated".toByteArray()
            val source = documents.files.getValue(original) + "Outside edits\n".toByteArray()
            documents.files[original] = source
            documents.interruptWrite = true
            notes.select("new").join()
            assertTrue(original in documents.files)
            assertTrue(notes.result(operation)!!.pending)

            documents.interruptWrite = false
            documents.interruptRemoval = true
            notes = DictateNotes(root, documents)
            notes.retry().join()
            assertEquals(3, documents.files.size)
            assertTrue(original in documents.files)

            documents.interruptRemoval = false
            notes = DictateNotes(root, documents)
            notes.retry().join()
            assertFalse(original in documents.files)
            assertEquals("Unrelated", documents.files.getValue(collision).decodeToString())
            val exported = documents.files.keys.single { it != collision }
            assertTrue(source.contentEquals(documents.files.getValue(exported)))
            assertEquals(0, notes.status.value.pending)
            assertFalse(notes.result(operation)!!.pending)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun inaccessibleOldFolderIsRecoveredWithAWarning() = runBlocking {
        val root = createTempDirectory("dictate").toFile()
        try {
            val documents = Documents()
            val notes = DictateNotes(root, documents)
            notes.select("old").join()
            val (first, id) = notes.start(null)
            notes.commit(first, id, "Original")
            val source = documents.files.keys.single()
            documents.revoked += "old"
            val (second, _) = notes.start(id)
            notes.commit(second, id, "Pending")
            notes.select("new").join()
            assertTrue(notes.status.value.recovered)
            assertFalse(notes.result(second)!!.pending)
            assertTrue(source in documents.files)
            val recovered = documents.files.entries.single { it.key.startsWith("new/") }.value.decodeToString()
            assertTrue("Original" in recovered && "Pending" in recovered)
        } finally {
            root.deleteRecursively()
        }
    }
    private fun hexBytes(id: String): ByteArray =
        id.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun numberedNotesUseReadableFormatAndNeverReuseDeletedNumbers() = runBlocking {
        val root = createTempDirectory("dictate-format").toFile()
        try {
            val docs = Documents()
            var notes = DictateNotes(root, docs)
            notes.select("notes").join()
            val (first, firstId) = notes.start(null)
            notes.commit(first, firstId, "First body\nsecond line")
            val (second, secondId) = notes.start(null)
            notes.commit(second, secondId, "Another body")

            val one = docs.files.getValue("notes/Dicate #1.md").decodeToString()
            assertTrue(one.startsWith("# Dicate #1\n\n"))
            assertFalse("<!--" in one)
            assertTrue(one.endsWith("\n\nFirst body\nsecond line\n"))
            java.time.LocalDate.now().let { assertTrue(one.contains("${it.month.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.US)} ${it.dayOfMonth}, ${it.year}")) }
            assertTrue(docs.files.containsKey("notes/Dicate #2.md"))

            val (third, same) = notes.start(firstId)
            assertEquals(firstId, same)
            notes.commit(third, firstId, "Later body")
            val appended = docs.files.getValue("notes/Dicate #1.md").decodeToString()
            assertEquals(1, Regex("First body").findAll(appended).count())
            assertTrue(appended.endsWith("\n\nLater body\n"))
            assertFalse("<!--" in appended)

            notes.browse(byteArrayOf(8) + hexBytes(secondId))
            assertFalse("notes/Dicate #2.md" in docs.files)
            val (next, nextId) = notes.start(null)
            notes.commit(next, nextId, "Third note")
            assertTrue("notes/Dicate #3.md" in docs.files)

            notes = DictateNotes(root, docs)
            notes.select("notes").join()
            val (fourth, fourthId) = notes.start(null)
            notes.commit(fourth, fourthId, "Fourth note")
            assertTrue("notes/Dicate #4.md" in docs.files)
        } finally { root.deleteRecursively() }
    }

    @Test fun detailedListingCarriesFilenameAndFirstBodyLine() = runBlocking {
        val root = createTempDirectory("dictate-snippets").toFile()
        try {
            val docs = Documents()
            docs.files["notes/One.md"] = "# Dictate #1\n\nDecember 22, 2026\n\nFirst body line\nsecond line".toByteArray()
            docs.files["notes/External.txt"] = "\uFEFF<!-- old marker -->\n# Heading\n\nExternal   words\nmore".toByteArray()
            val notes = DictateNotes(root, docs)
            notes.select("notes").join()
            fun list(step: Int) = notes.browse(byteArrayOf(step.toByte()) + java.nio.ByteBuffer.allocate(4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(0).array()).drop(1)
            fun fields(record: ByteArray): Pair<String, String> {
                val nameLen = record[16].toInt() and 255
                val name = record.copyOfRange(17, 17 + nameLen).decodeToString()
                val lineAt = 17 + nameLen
                val lineLen = record[lineAt].toInt() and 255
                return name to record.copyOfRange(lineAt + 1, lineAt + 1 + lineLen).decodeToString()
            }
            val detailed = list(9).associateBy { fields(it).first }
            assertEquals("First body line", fields(detailed.getValue("One.md")).second)
            assertEquals("External words", fields(detailed.getValue("External.txt")).second)
            // Step 6 stays compatible: the record after the 16-byte ID is only the filename.
            val plain = list(6).map { it.copyOfRange(16, it.size).decodeToString() }.toSet()
            assertEquals(setOf("One.md", "External.txt"), plain)
        } finally { root.deleteRecursively() }
    }

    @Test fun snippetSkipsGeneratedHeadersAndClipsUtf8() {
        assertEquals("", dictateSnippet("# Dictate #1\n\nDecember 22, 2026\n".toByteArray()))
        assertEquals("Hello world", dictateSnippet("\n# Heading\nDecember 22, 2026\nHello   world".toByteArray()))
        assertTrue(dictateSnippet("🌍".repeat(30).toByteArray()).toByteArray().size <= 48)
    }

}
