package dev.localml.bugos.core

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RuntimesTest {
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private val zip = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { z ->
            for ((name, body) in listOf("classes.jar" to "java", "jni/arm64-v8a/libone.so" to "native-one", "jni/x86_64/libone.so" to "wrong-chip")) { z.putNextEntry(ZipEntry(name)); z.write(body.toByteArray()); z.closeEntry() }
        }
    }.toByteArray()

    private val tar = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { gz ->
            fun entry(name: String, body: ByteArray, type: Char = '0') {
                val h = ByteArray(512)
                name.toByteArray().copyInto(h)
                "%011o".format(body.size).toByteArray().copyInto(h, 124)
                h[156] = type.code.toByte()
                gz.write(h); gz.write(body); gz.write(ByteArray((512 - body.size % 512) % 512))
            }
            entry("pack-1/", ByteArray(0), '5')
            entry("pack-1/server", "run me".toByteArray())
            entry("pack-1/libcore.so", ByteArray(1300) { 7 })
            entry("pack-1/extra-tool", "not needed".toByteArray())
            entry("pack-1/lib/libdeep.so", "in a folder".toByteArray())
            entry("pack-1/include/header.so", "never".toByteArray())
            gz.write(ByteArray(1024))
        }
    }.toByteArray()

    /** A tar.gz with folders: entries are (path, body, type); a long path goes into the ustar prefix field. */
    private fun treeTar(vararg entries: Triple<String, String, Char>) = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { gz ->
            for ((path, body, type) in entries) {
                val h = ByteArray(512); val data = body.toByteArray()
                val cut = if (path.length > 60) path.lastIndexOf('/', path.length - 2) else -1
                (if (cut > 0) path.substring(cut + 1) else path).toByteArray().copyInto(h)
                if (cut > 0) path.substring(0, cut).toByteArray().copyInto(h, 345)
                "%011o".format(data.size).toByteArray().copyInto(h, 124)
                h[156] = type.code.toByte(); "ustar".toByteArray().copyInto(h, 257)
                gz.write(h); gz.write(data); gz.write(ByteArray((512 - data.size % 512) % 512))
            }
            gz.write(ByteArray(1024))
        }
    }.toByteArray()
    private val trees = HashMap<String, ByteArray>()

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { x ->
            val body = trees[x.requestURI.path.substringAfterLast('/').substringBefore('.')] ?: if (x.requestURI.path.endsWith(".zip")) zip else tar
            x.sendResponseHeaders(200, body.size.toLong()); x.responseBody.use { it.write(body) }
        }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val dir = Files.createTempDirectory("bugos-runtimes").toFile()
    private fun spec(id: String, archive: String, bytes: ByteArray, sha256: String = sha(bytes), keep: (String) -> Boolean) =
        RuntimeSpec(id, id, "Tester", "", "", "1", "MIT", "$base/$id.$archive", bytes.size.toLong(), sha256, archive, keep, 1000)

    @AfterTest fun stop() = server.stop(0)

    @Test fun `a runtime installs only when asked, keeps only its own files, and can be removed`() = test {
        val specs = listOf(
            spec("zipped", "zip", zip) { it.startsWith("jni/arm64-v8a/") },
            spec("tarred", "tar.gz", tar) { it == "server" || it.endsWith(".so") },
        )
        val store = RuntimeStore(dir, CoroutineScope(SupervisorJob() + Dispatchers.IO), specs)
        assertEquals(emptySet(), store.installed.value)
        assertFalse(store.home("zipped").exists())

        store.install("zipped"); store.install("tarred")
        until("installed") { store.installed.value == setOf("zipped", "tarred") }
        assertEquals(listOf("libone.so"), store.home("zipped").list()!!.filter { !it.startsWith(".") })
        assertEquals("native-one", File(store.home("zipped"), "libone.so").readText())
        assertEquals(setOf("server", "libcore.so", "libdeep.so"), store.home("tarred").list()!!.filter { !it.startsWith(".") }.toSet())
        assertEquals(1300, File(store.home("tarred"), "libcore.so").length())
        assertTrue(File(store.home("tarred"), "server").canExecute())
        assertFalse(File(store.home("tarred"), "server").canWrite())

        // A new launch still sees them; removing one leaves the other.
        assertEquals(setOf("zipped", "tarred"), RuntimeStore(dir, CoroutineScope(Dispatchers.IO), specs).installed.value)
        store.remove("zipped")
        assertFalse(store.home("zipped").exists())
        assertEquals(setOf("tarred"), store.installed.value)
    }

    @Test fun `the build is chosen for the device, and an installed general build can be replaced by a better one`() = test {
        val general = spec("rt", "zip", zip) { it.startsWith("jni/arm64-v8a/") }
        val fast = spec("rt", "tar.gz", tar) { it == "server" || it.endsWith(".so") }.copy(variant = "adreno", gpu = true, suits = { it.adreno })
        val all = listOf(fast, general)
        assertEquals("general", runtimesFor(DeviceProfile(socMaker = "Mediatek", gpu = "mali"), all).single().variant)
        assertEquals("adreno", runtimesFor(DeviceProfile(socMaker = "QTI", gpu = "adreno"), all).single().variant)
        assertEquals("adreno", runtimesFor(DeviceProfile(socMaker = "QTI", gpu = "adreno")).first { it.id == "llamacpp" }.variant)
        assertEquals("general", runtimesFor(DeviceProfile(socMaker = "Google", gpu = "mali")).first { it.id == "llamacpp" }.variant)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val old = RuntimeStore(dir, scope, listOf(general))
        old.install("rt"); until("general build") { "rt" in old.installed.value }
        assertEquals("general", old.variant("rt"))

        val store = RuntimeStore(dir, scope, listOf(fast)) // the same device, now offered its own build
        assertEquals(setOf("rt"), store.installed.value) // the general build still counts as installed
        assertTrue(store.upgradable("rt"))
        var replaced = 0; store.onReplace = { replaced++ }
        // A new build that does not run on the device is thrown away and the working one is kept.
        store.verify = { _, _ -> throw IllegalStateException("library not found") }
        store.install("rt"); until("refused") { store.downloads.value["rt"]?.status == DownloadStatus.Failed }
        assertContains(store.downloads.value.getValue("rt").error!!, "nothing was changed")
        assertEquals("general", store.variant("rt")); assertEquals(0, replaced)
        var checked: File? = null
        store.verify = { _, folder -> checked = folder }
        store.cancel0("rt"); store.install("rt"); until("upgrade") { store.variant("rt") == "adreno" }
        assertTrue(checked!!.name.endsWith(".new"))
        assertFalse(store.upgradable("rt"))
        assertEquals(1, replaced)
        assertEquals(setOf("server", "libcore.so", "libdeep.so"), store.home("rt").list()!!.filter { !it.startsWith(".") }.toSet())
    }

    @Test fun `a runtime that does not match its checksum, or is built for another chip, is refused`() = test {
        val bad = spec("bad", "zip", zip, sha256 = "0".repeat(64)) { true }
        val other = spec("other", "zip", zip) { true }.copy(abi = "riscv64")
        val store = RuntimeStore(dir, CoroutineScope(SupervisorJob() + Dispatchers.IO), listOf(bad, other))
        store.install("bad"); store.install("other")
        until("refused") { store.downloads.value.values.count { it.status == DownloadStatus.Failed } == 2 }
        assertContains(store.downloads.value.getValue("bad").error!!, "checksum")
        assertContains(store.downloads.value.getValue("other").error!!, "processor")
        assertEquals(emptySet(), store.installed.value)
        assertFalse(store.home("bad").exists())
    }

    @Test fun `a runtime that is a tree of files keeps its folders, and an archive that reaches outside them is refused`() = test {
        val deep = "top/lib/python3.14/" + "a".repeat(30) + "/" + "b".repeat(30) + "/mod.py"
        trees["good"] = treeTar(
            Triple("top/", "", '5'), Triple("top/bin/", "", '5'), Triple("top/bin/python", "elf", '0'), Triple("top/lib/libz.so.1", "lib", '0'),
            Triple("top/site/pkg/__init__.py", "x = 1", '0'), Triple("top/site/pkg/_fast.so", "ext", '0'), Triple(deep, "deep", '0'), Triple("top/VERSION", "1", '0'),
        )
        trees["climbs"] = treeTar(Triple("top/ok.txt", "fine", '0'), Triple("top/../../escaped.txt", "out", '0'))
        trees["absolute"] = treeTar(Triple("top//etc/passwd", "out", '0'))
        trees["linked"] = treeTar(Triple("top/ok.txt", "fine", '0'), Triple("top/link", "", '2'))
        fun tree(id: String) = spec(id, "tar.gz", trees.getValue(id)) { true }.copy(tree = true)
        var checked: List<String>? = null
        val store = RuntimeStore(dir, CoroutineScope(SupervisorJob() + Dispatchers.IO), listOf("good", "climbs", "absolute", "linked").map(::tree))
        store.verify = { id, folder -> if (id == "good") checked = folder.walkTopDown().filter { it.isFile && !it.name.startsWith(".") }.map { it.relativeTo(folder).path }.sorted().toList() }

        store.install("good")
        until("installed") { "good" in store.installed.value }
        val home = store.home("good")
        assertEquals(listOf("VERSION", "bin/python", "lib/libz.so.1", deep.removePrefix("top/"), "site/pkg/__init__.py", "site/pkg/_fast.so"), checked)
        assertEquals("deep", File(home, deep.removePrefix("top/")).readText())
        // Programs and libraries can be run; nothing can be rewritten after it is installed.
        assertTrue(File(home, "bin/python").canExecute()); assertTrue(File(home, "lib/libz.so.1").canExecute()); assertTrue(File(home, "site/pkg/_fast.so").canExecute())
        assertFalse(File(home, "site/pkg/__init__.py").canExecute()); assertFalse(File(home, "site/pkg/__init__.py").canWrite())
        assertEquals(3L + 3 + 5 + 3 + 4 + 1 + trees.getValue("good").let { sha(it).length }, store.usedBytes("good")) // every file, in every folder, plus the marker

        for (bad in listOf("climbs", "absolute", "linked")) {
            store.install(bad)
            until("$bad refused") { store.downloads.value[bad]?.status == DownloadStatus.Failed }
            assertFalse(bad in store.installed.value); assertFalse(store.home(bad).exists())
        }
        assertFalse(File(dir.parentFile, "escaped.txt").exists()); assertFalse(File(dir, "escaped.txt").exists())

        var stopped: String? = null
        store.onReplace = { stopped = it }
        store.remove("good")
        assertEquals("good", stopped); assertFalse(home.exists())
    }
}
