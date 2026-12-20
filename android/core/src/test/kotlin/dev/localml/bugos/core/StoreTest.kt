package dev.localml.bugos.core

import java.io.FileNotFoundException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StoreTest {
    private val url = "https://apps.example.org/repo"

    /** A web server made of the fixture folders. [stage] picks which moment of the repository it serves. */
    private class Web(var stage: String = "a") {
        var down = false
        var tamper: (String, ByteArray) -> ByteArray = { _, b -> b }
        val requests = ArrayList<String>()
        @Suppress("UNUSED_PARAMETER")
        suspend fun fetch(address: String, limit: Int): ByteArray {
            requests += address
            if (down) throw java.io.IOException("no connection")
            val path = address.substringAfter("/repo/")
            val bytes = StoreTest::class.java.getResourceAsStream("/store/$stage/$path")?.readBytes() ?: throw FileNotFoundException(path)
            return tamper(path, bytes)
        }
    }

    private fun rig(trusted: Set<String> = emptySet()) = Rig(developerMode = false, trusted = trusted)
    // Other repositories are switched off in the app; these tests turn them on to exercise that machinery.
    private fun store(rig: Rig, web: Web, dir: java.io.File = Files.createTempDirectory("bugstore").toFile()) = BugStore(dir, rig.host, null, true, web::fetch) { 42 }
    private val orgKey = StoreTest::class.java.getResourceAsStream("/store/key.txt")!!.readBytes().decodeToString()

    @Test fun `Bug uses the Bugstore catalogue it was built with, and no other source can be added`() = test {
        val dir = Files.createTempDirectory("bugstore").toFile()
        // A phone that had added a repository under an earlier build.
        val before = Rig(developerMode = false); val web = Web("b")
        BugStore(dir, before.host, null, true, web::fetch) { 42 }.addRepo("https://elsewhere.example.org/repo")

        val rig = rig()
        val store = BugStore(dir, rig.host, StoreSource(url, orgKey), false, web::fetch) { 42 }
        assertEquals(listOf(url), store.state.value.repos.map { it.url }) // the old one is gone
        assertEquals("Bugstore", store.state.value.repos.single().name)
        assertEquals(emptyList(), store.state.value.apps)                 // and so is its catalogue
        assertContains(assertFailsWith<StoreException> { store.addRepo("https://other.example.org/repo") }.message!!, "only installs from Bugstore")
        assertFailsWith<StoreException> { store.removeRepo(url) }

        store.refresh()
        assertNull(store.state.value.repos.single().error)
        assertEquals(listOf("Look", "Notes"), store.state.value.apps.map { it.app.name })
        assertEquals("1.1.0", store.install("com.test.notes").version)

        // The key is the one built in, not whichever key the server presents first.
        val wrong = BugStore(Files.createTempDirectory("bugstore").toFile(), rig().host, StoreSource(url, orgKey), false, Web("forged")::fetch) { 42 }
        wrong.refresh()
        assertContains(wrong.state.value.repos.single().error!!, "different key")
        assertEquals(emptyList(), wrong.state.value.apps)

        // Built without a catalogue: the store is simply empty.
        val none = BugStore(Files.createTempDirectory("bugstore").toFile(), rig().host, null, false, web::fetch) { 42 }
        none.refresh(); assertEquals(emptyList(), none.state.value.repos)
    }

    @Test fun `a repository is added, catalogued and searched, and its apps install outside developer mode`() = test {
        val rig = rig(); val web = Web("b"); val store = store(rig, web)
        val repo = store.addRepo("$url/")
        assertEquals("Test repository", repo.name); assertEquals(2, repo.apps); assertEquals(64, repo.fingerprint.length)
        assertEquals(listOf("Look", "Notes"), store.state.value.apps.map { it.app.name })
        assertEquals(listOf("Tools", "Vision"), store.state.value.categories)
        assertEquals(listOf("Notes"), store.state.value.search("note").map { it.app.name })
        assertEquals(listOf("Look"), store.state.value.search("", "Vision").map { it.app.name })
        assertEquals(listOf("Look"), store.state.value.search("vision").map { it.app.name })
        assertEquals(emptyList(), store.state.value.search("zebra"))
        assertEquals("1.1.0", store.state.value.find("com.test.notes")!!.app.latest!!.version)

        // The repository vouches for its developers, so no developer mode is needed.
        val m = store.install("com.test.notes")
        assertEquals("1.1.0", m.version)
        until { rig.app("com.test.notes").trust == Trust.Trusted }
        assertEquals(emptyMap(), store.state.value.busy)
        assertFailsWith<StoreException> { store.install("com.nobody.nothing") }
        assertFailsWith<StoreException> { store.addRepo(url) } // already added
    }

    @Test fun `updates are found, quiet ones install on their own, and ones that ask for more wait`() = test {
        val rig = rig(); val web = Web("a"); val store = store(rig, web)
        store.addRepo(url)
        val id = store.install("com.test.notes").id
        rig.host.grant(id); rig.host.startApp(id)
        assertEquals(emptyList(), store.state.value.updates(rig.host.state.value.apps))

        web.stage = "b"; store.refresh()
        val update = store.state.value.updates(rig.host.state.value.apps).single()
        assertEquals("1.0.0", update.from); assertEquals("1.1.0", update.to.version); assertEquals("Speaks faster.", update.to.changes); assertTrue(update.quiet)
        // "Later" silences the prompt for that version, not the update itself.
        store.skip(id, "1.1.0")
        assertEquals(emptyList(), store.state.value.prompts(rig.host.state.value.apps))
        assertEquals(1, store.state.value.updates(rig.host.state.value.apps).size)

        assertEquals(listOf("1.1.0"), store.installQuietUpdates().map { it.getOrThrow().to.version })
        assertEquals("1.1.0", rig.app(id).version); assertEquals(AppState.Running, rig.app(id).state)
        rig.press(rig.phone); until { rig.phone.spoken.lastOrNull() == "notes 1.1.0" }

        web.stage = "c"; store.refresh()
        val bigger = store.state.value.prompts(rig.host.state.value.apps).single() // a new version is asked about again
        assertEquals(listOf("camera.capture"), bigger.newPermissions)
        assertEquals(emptyList(), store.installQuietUpdates()) // not without the user
        assertEquals("1.1.0", rig.app(id).version)
        store.install(id)
        assertEquals("1.2.0", rig.app(id).version); assertEquals(AppState.Validated, rig.app(id).state) // waits for review
    }

    @Test fun `a forged, altered or rolled-back repository is refused and the last good catalogue is kept`() = test {
        val rig = rig(); val web = Web("b"); val store = store(rig, web)
        // The fingerprint in an address has to match.
        assertContains(assertFailsWith<StoreException> { store.addRepo("$url?fingerprint=${"0".repeat(64)}") }.message!!, "fingerprint")
        val added = store.addRepo(url)
        store.removeRepo(url); assertEquals(emptyList(), store.state.value.apps)
        store.addRepo("$url?fingerprint=${added.fingerprint}")

        web.stage = "forged"; store.refresh() // same content, someone else's key
        assertContains(store.state.value.repos.single().error!!, "different key")
        web.stage = "a"; store.refresh() // an old, validly signed index
        assertContains(store.state.value.repos.single().error!!, "older catalogue")
        web.stage = "b"
        web.tamper = { path, b -> if (path == "index.json") b.decodeToString().replace("Notes", "Nodes").toByteArray() else b }
        store.refresh()
        assertContains(store.state.value.repos.single().error!!, "does not match its signature")
        assertEquals(listOf("Look", "Notes"), store.state.value.apps.map { it.app.name }) // untouched throughout

        // A package that is not the one in the catalogue is not installed.
        web.tamper = { path, b -> if (path.endsWith(".bug")) b.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() } else b }
        assertContains(assertFailsWith<StoreException> { store.install("com.test.notes") }.message!!, "does not match the catalogue")
        assertNull(rig.host.state.value.apps.firstOrNull { it.id == "com.test.notes" })
        web.tamper = { _, b -> b }

        // No connection: the error is shown, the catalogue stays, and it survives a restart.
        web.down = true; store.refresh()
        assertContains(store.state.value.repos.single().error!!, "Could not reach")
        assertEquals(2, store.state.value.apps.size)

        for (bad in listOf("http://apps.example.org/repo", "ftp://x/y", "https://")) assertFailsWith<StoreException> { store.addRepo(bad) }
        assertEquals("http://127.0.0.1:8787" to null, BugStore.parseAddress("http://127.0.0.1:8787/index.json"))
        assertEquals("https://apps.example.org/repo", BugStore.parseAddress("apps.example.org/repo/").first)
    }

    @Test fun `the store remembers its repositories and settings, and will not replace an app from another publisher`() = test {
        val dir = Files.createTempDirectory("bugstore").toFile()
        val rig = rig(TRUSTED); val web = Web("b")
        val first = store(rig, web, dir)
        first.addRepo(url); first.configure { it.copy(auto = true) }
        web.down = true
        val again = store(rig, web, dir) // a restart with no connection
        assertEquals(2, again.state.value.apps.size); assertTrue(again.state.value.settings.auto)
        assertEquals(url, again.state.value.repos.single().url)

        // Look is already here from Bug itself, signed by the same developer: the store sees it as up to date.
        rig.host.installApp(resource("look.bug"))
        assertEquals(emptyList(), again.state.value.updates(rig.host.state.value.apps))
        // An app someone built themselves is not offered the store's version, and cannot be replaced by it.
        val own = Rig(developerMode = true)
        val mine = store(own, Web("b"))
        mine.addRepo(url)
        own.host.installApp(pack("", manifestJson(id = "com.test.notes").replace("\"1.0.0\"", "\"0.1.0\"")))
        own.host.developerMode = false
        assertEquals(emptyList(), mine.state.value.updates(own.host.state.value.apps))
        assertContains(assertFailsWith<BugOSException> { mine.install("com.test.notes") }.message!!, "different publisher")
    }
}
