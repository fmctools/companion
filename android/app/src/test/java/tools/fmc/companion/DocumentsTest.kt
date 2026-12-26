package tools.fmc.companion

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.fmc.companion.wire.Method
import tools.fmc.companion.wire.RpcError
import tools.fmc.companion.wire.RpcStatus

class DocumentsTest {
    private class FakeBackend : DictateDocuments {
        val files = linkedMapOf<String, ByteArray>()
        var failWrite = false

        override fun permit(tree: String) = "Notes"
        override fun children(tree: String) = files.keys.map { it.removePrefix("$tree/") }.toSet()
        override fun entries(tree: String) = files.keys.filter { it.startsWith("$tree/") }
            .mapIndexed { i, k -> DictateDocument(k, k.removePrefix("$tree/"), (i + 1).toLong()) }
        override fun create(tree: String, name: String): String = "$tree/$name".also { files[it] = ByteArray(0) }
        override fun read(tree: String, document: String) = files[document]
        override fun write(document: String, bytes: ByteArray) {
            if (failWrite) throw IllegalStateException("disk full")
            files[document] = bytes
        }
        override fun delete(document: String) { files.remove(document) }
    }

    private fun le32(v: Long) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()
    private fun u32(b: ByteArray, off: Int) = ByteBuffer.wrap(b, off, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL

    @Test fun createWriteReadListAndDelete() {
        val root = createTempDirectory("docs-crud").toFile()
        try {
            val backend = FakeBackend()
            val store = DocumentStore(root, backend)
            store.select("dictate", "tree://1")

            val op1 = ByteArray(16) { 1 }
            val name = "Dictate #1.md".toByteArray()
            val created = store.documents("dictate", Method.DOC_CREATE, op1 + byteArrayOf(name.size.toByte()) + name).single()
            val id = created.copyOfRange(1, 17)
            val rev0 = u32(created, 17)

            // Idempotent create retry returns same id
            val createdAgain = store.documents("dictate", Method.DOC_CREATE, op1 + byteArrayOf(name.size.toByte()) + name).single()
            assertArrayEquals(created, createdAgain)

            val op2 = ByteArray(16) { 2 }
            val body = "Hello world".toByteArray()
            val written = store.documents("dictate", Method.DOC_WRITE, op2 + id + le32(rev0) + body).single()
            val rev1 = u32(written, 17)

            // Read back
            val read = store.documents("dictate", Method.DOC_READ, id + le32(0))
            assertEquals(rev1, u32(read[0], 5))
            assertEquals("Hello world", read.drop(1).fold(ByteArray(0)) { a, b -> a + b }.decodeToString())

            // List
            val listed = store.documents("dictate", Method.DOC_LIST, le32(0) + le32(0))
            assertEquals(1L, u32(listed[0], 0))

            // Conflict on wrong rev
            var conflict = false
            try {
                store.documents("dictate", Method.DOC_DELETE, ByteArray(16) { 3 } + id + le32(rev0))
            } catch (e: RpcError) {
                conflict = e.status == RpcStatus.CONFLICT
            }
            assertTrue(conflict)

            // Delete with matching rev
            store.documents("dictate", Method.DOC_DELETE, ByteArray(16) { 4 } + id + le32(rev1))
            val afterDelete = store.documents("dictate", Method.DOC_LIST, le32(0) + le32(0))
            assertEquals(0L, u32(afterDelete[0], 0))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun migratesLegacyDictateFolder() {
        val base = createTempDirectory("docs-migrate").toFile()
        try {
            val legacyDir = File(base, "dictate").apply { mkdirs() }
            File(legacyDir, "folder.json").writeText("""{"uri":"tree://legacy","name":"Legacy"}""")
            val store = DocumentStore(File(base, "documents"), FakeBackend())
            assertTrue(store.hasFolder("dictate"))
            assertEquals("Legacy", store.folderName("dictate"))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test fun utf8TruncationPreservesExtensions() {
        val root = createTempDirectory("docs-utf8").toFile()
        try {
            val backend = FakeBackend()
            val store = DocumentStore(root, backend)
            store.select("app", "tree://1")

            for (ext in listOf(".md", ".markdown", ".txt")) {
                val longStem = "😀".repeat(20)
                val rawName = "$longStem$ext".toByteArray()
                val op = ByteArray(16) { ext.hashCode().toByte() }
                val res = store.documents("app", Method.DOC_CREATE, op + byteArrayOf(rawName.size.toByte()) + rawName).single()
                val nameLen = res[21].toInt() and 0xFF
                val finalName = res.copyOfRange(22, 22 + nameLen).decodeToString()
                assertTrue(finalName.toByteArray().size <= DOCUMENT_NAME_MAX)
                assertTrue(finalName.endsWith(ext))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun folderChangeInvalidatesMappingsOpsAndSnapshots() {
        val root = createTempDirectory("docs-invalidate").toFile()
        try {
            val backend = FakeBackend()
            val store = DocumentStore(root, backend)
            store.select("app", "tree://1")

            val op1 = ByteArray(16) { 10 }
            val name = "Note.md".toByteArray()
            val created = store.documents("app", Method.DOC_CREATE, op1 + byteArrayOf(name.size.toByte()) + name).single()
            val id = created.copyOfRange(1, 17)
            val listed = store.documents("app", Method.DOC_LIST, le32(0) + le32(0))
            val token = u32(listed[0], 4)

            store.select("app", "tree://2")

            var snapshotMissing = false
            try {
                store.documents("app", Method.DOC_LIST, le32(0) + le32(token))
            } catch (e: RpcError) {
                snapshotMissing = e.status == RpcStatus.CONFLICT
            }
            assertTrue(snapshotMissing)

            var docMissing = false
            try {
                store.documents("app", Method.DOC_READ, id + le32(0))
            } catch (e: RpcError) {
                docMissing = e.status == RpcStatus.NOT_FOUND
            }
            assertTrue(docMissing)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun crashRecoveryCreateAndDelete() {
        val root = createTempDirectory("docs-crash").toFile()
        try {
            val backend = FakeBackend()
            val store = DocumentStore(root, backend)
            store.select("app", "tree://1")

            val opCreate = ByteArray(16) { 21 }
            val name = "Crash.md".toByteArray()
            val opHex = opCreate.joinToString("") { "%02x".format(it.toInt() and 255) }
            val idHex = ByteArray(16) { 22 }.joinToString("") { "%02x".format(it.toInt() and 255) }
            backend.files["tree://1/Crash.md"] = "hello".toByteArray()
            File(root, "app.json").writeText(
                """{"folder":"tree://1","folder_name":"Notes","ops":[{"op":"$opHex","done":false,"id":"$idHex","rev":0,"name":"Crash.md","kind":"create"}]}"""
            )

            val restarted = DocumentStore(root, backend)
            val recovered = restarted.documents("app", Method.DOC_CREATE, opCreate + byteArrayOf(name.size.toByte()) + name).single()
            assertArrayEquals(ByteArray(16) { 22 }, recovered.copyOfRange(1, 17))
            assertEquals(1, backend.files.size)

            val rev = u32(recovered, 17)
            val opDel = ByteArray(16) { 23 }
            restarted.documents("app", Method.DOC_DELETE, opDel + ByteArray(16) { 22 } + le32(rev))
            val delRetry = restarted.documents("app", Method.DOC_DELETE, opDel + ByteArray(16) { 22 } + le32(rev)).single()
            assertEquals(0L, u32(delRetry, 17))
        } finally {
            root.deleteRecursively()
        }
    }
}
