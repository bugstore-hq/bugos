package dev.localml.bugos.core

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostTest {
    // ----- packages built by the TypeScript bundler ----------------------------------------------

    @Test fun `signed packages from the bundler verify and install outside developer mode`() = test {
        val pkg = BugPackage.read(resource("look.bug"))
        assertEquals("com.localml.look", pkg.manifest.id)
        assertTrue(pkg.signer in TRUSTED)
        val rig = Rig(developerMode = false, trusted = TRUSTED)
        rig.host.installApp(resource("look.bug"))
        assertEquals(Trust.Trusted, rig.app("com.localml.look").trust)
        val stranger = Rig(developerMode = false) // does not trust that key
        assertFailsWith<BugOSException> { stranger.host.installApp(resource("look.bug")) }
        assertFailsWith<BugOSException> { stranger.host.installApp(pack("")) }
    }

    @Test fun `an update replaces the app in place and keeps its data, and only its publisher can update it`() = test {
        fun version(v: String, permissions: String = """["storage.private","audio.speak"]""") =
            pack("""await ctx.storage.set("seen", ((await ctx.storage.get("seen")) ?? 0) + 1); ctx.events.on("button.pressed", async () => { await ctx.audio.speak("v$v " + await ctx.storage.get("seen")); });""",
                manifestJson(permissions = permissions).replace("\"1.0.0\"", "\"$v\""))
        val rig = Rig()
        val id = rig.run(version("1.0.0"))
        rig.press(rig.phone); until { rig.phone.spoken.size == 1 }; assertEquals("v1.0.0 1", rig.phone.spoken.last())

        val plan = rig.host.reviewPackage(version("1.10.0"))
        assertEquals(PackageReview.Kind.Update, plan.kind); assertEquals("1.0.0", plan.installed); assertEquals(emptyList(), plan.newPermissions)
        rig.host.installApp(version("1.10.0"))
        // Same permissions: no new review, the app is running again, and its storage survived.
        assertEquals(AppState.Running, rig.app(id).state); assertEquals("1.10.0", rig.app(id).version)
        rig.press(rig.phone); until { rig.phone.spoken.size == 2 }; assertEquals("v1.10.0 2", rig.phone.spoken.last())

        // A version that asks for more waits for the user before it runs.
        val more = version("1.11.0", """["storage.private","audio.speak","camera.capture"]""")
        assertEquals(listOf("camera.capture"), rig.host.reviewPackage(more).newPermissions)
        rig.host.installApp(more)
        assertEquals(AppState.Validated, rig.app(id).state)

        assertTrue(compareVersions("1.10.0", "1.9.2") > 0); assertTrue(compareVersions("2.0", "2.0.0") == 0); assertTrue(compareVersions("1.0.1", "1.1.0") < 0)

        // Outside developer mode: no going back to an older version, and no replacing an app with someone else's package.
        val strict = Rig(developerMode = false, trusted = TRUSTED)
        val look = resource("look.bug"); val lookId = strict.host.installApp(look).id
        assertEquals(PackageReview.Kind.Reinstall, strict.host.reviewPackage(look).kind)
        strict.host.developerMode = true
        val files = BugPackage.read(look).files
        fun unsignedLook(v: String) = zipOf(files - "signature.json" + ("manifest.json" to files.getValue("manifest.json").decodeToString().replace(Regex("\"version\"\\s*:\\s*\"[^\"]+\""), "\"version\": \"$v\"").toByteArray()))
        strict.host.installApp(unsignedLook("99.0.0")) // a developer's own build, allowed in developer mode
        strict.host.developerMode = false
        assertContains(assertFailsWith<BugOSException> { strict.host.installApp(look) }.message!!, "different publisher")
        assertEquals("99.0.0", strict.app(lookId).version)
        strict.host.developerMode = true; strict.host.installApp(look); strict.host.developerMode = false
        val older = Rig(developerMode = false, trusted = TRUSTED).also { it.host.installApp(look) }
        assertEquals(null, older.host.reviewPackage(look).problem)
    }

    @Test fun `tampered and unsafe packages are rejected`() = test {
        val files = BugPackage.read(resource("look.bug")).files
        val tampered = zipOf(files + ("main.js" to "var __bugosApp = {default: {evil: true}}".toByteArray()))
        assertContains(assertFailsWith<BugOSException> { BugPackage.read(tampered) }.message!!, "signature does not match")
        for (bad in listOf("../escape.txt", "native.so", "/abs.js", "assets/../../x"))
            assertEquals(ErrorCode.INVALID_PACKAGE, assertFailsWith<BugOSException> { BugPackage.read(pack("", extra = mapOf(bad to byteArrayOf(1)))) }.code)
        assertFailsWith<BugOSException> { BugPackage.read("not a zip".toByteArray()) }
        assertFailsWith<BugOSException> { BugPackage.read(pack("", manifest = manifestJson(id = "Not An Id"))) }
        assertFailsWith<BugOSException> { BugPackage.read(pack("", manifest = manifestJson(permissions = """["root.everything"]"""))) }
    }

    // ----- the main loop, with the real first-party apps ------------------------------------------

    @Test fun `Look - Beetle button, Beetle camera, phone speaks`() = test {
        val rig = Rig()
        rig.run(resource("look.bug"))
        rig.press(rig.beetle)
        until("speech") { rig.phone.spoken.size == 1 }
        assertContains(rig.phone.spoken[0], "resistor")
        assertEquals("beetle_001", rig.host.state.value.activity.first { it.kind == "camera" }.deviceId)
        assertFalse(rig.beetle.recording)
        rig.host.shutdown()
    }

    @Test fun `Look runs on the phone alone with no Beetle`() = test {
        val rig = Rig()
        rig.beetle.connected = false
        rig.run(resource("look.bug"))
        rig.press(rig.phone, "double") // read text
        until("speech") { rig.phone.spoken.size == 1 }
        assertEquals("Salida de emergencia", rig.phone.spoken[0])
        assertEquals("phone_local", rig.host.state.value.activity.first { it.kind == "camera" }.deviceId)
        rig.host.shutdown()
    }

    @Test fun `Translate - text in view, language choice on its own screen, and speech`() = test {
        val rig = Rig()
        rig.beetle.scene = "sign"
        val id = rig.run(resource("translate.bug"))
        until { rig.app(id).screen != null }
        rig.press(rig.beetle)
        until { rig.phone.spoken.size == 1 }
        assertEquals("emergency exit", rig.phone.spoken[0])
        val choice = rig.app(id).screen!!.blocks.filterIsInstance<Block.Choice>().single()
        assertEquals("en", choice.value)
        assertTrue(rig.app(id).screen!!.blocks.any { it is Block.Text && it.style == "result" && it.text == "emergency exit" })
        assertFailsWith<BugOSException> { rig.host.uiAction(id, "target", "xx") } // not an option on the screen
        rig.host.uiAction(id, "target", "fr")
        until { rig.app(id).settings.first { it.spec.key == "target" }.value == JsonPrimitive("fr") }
        until { rig.app(id).screen!!.blocks.filterIsInstance<Block.Choice>().single().value == "fr" }
        rig.press(rig.beetle, "long")
        until { rig.phone.spoken.size == 2 }
        assertEquals("merci", rig.phone.spoken[1])
        rig.host.shutdown()
    }

    @Test fun `app settings have defaults, are validated, reach the app and survive a restart`() = test {
        val dir = Files.createTempDirectory("bugos-settings").toFile()
        val rig = Rig(dir)
        val id = rig.run(resource("look.bug"))
        assertEquals(JsonPrimitive(true), rig.app(id).settings.first { it.spec.key == "speak" }.value)
        assertFailsWith<BugOSException> { rig.host.setSetting(id, "speak", JsonPrimitive("yes")) }
        assertFailsWith<BugOSException> { rig.host.setSetting(id, "nope", JsonPrimitive(true)) }
        rig.host.setSetting(id, "speak", JsonPrimitive(false))
        rig.press(rig.phone, "double")
        until { rig.app(id).screen!!.blocks.any { it is Block.Text && it.text == "Salida de emergencia" } }
        assertTrue(rig.phone.spoken.isEmpty()) // the app respects its own setting
        rig.host.shutdown()
        val again = Rig(dir)
        assertEquals(JsonPrimitive(false), again.app(id).settings.first { it.spec.key == "speak" }.value)
        assertEquals("eye", again.app(id).icon!!.symbol)
        assertEquals(3, again.app(id).setup!!.highlights.size)
        again.host.uninstallApp(id)
    }

    @Test fun `screens are validated and an app cannot show another app's image`() = test {
        val rig = Rig()
        val a = rig.host.installApp(pack("""ctx.events.on("button.pressed", async () => { const image = await ctx.camera.capture(); await ctx.ui.render({ blocks: [{ type: "image", image }] }); await ctx.audio.speak(image.id); });""", manifestJson("com.test.a"))).id
        rig.host.grant(a); rig.host.setActiveApp(a); rig.host.startApp(a)
        rig.press(rig.beetle)
        until { rig.phone.spoken.size == 1 }
        assertTrue(rig.app(a).screen!!.blocks.single() is Block.Image)
        val b = rig.host.installApp(pack("", manifestJson("com.test.b"))).id
        rig.host.grant(b)
        fun screen(json: String) = buildJsonArray { add(Json.parseToJsonElement(json)) }
        suspend fun code(json: String) = assertFailsWith<BugOSException> { rig.host.call(b, "ui.render", screen(json)) }.code
        assertEquals(ErrorCode.INVALID_REQUEST, code("""{"blocks":[{"type":"image","image":{"kind":"image","id":"${rig.phone.spoken[0]}"}}]}"""))
        assertEquals(ErrorCode.INVALID_REQUEST, code("""{"blocks":[{"type":"webview","url":"https://example.com"}]}"""))
        assertEquals(ErrorCode.INVALID_REQUEST, code("""{"blocks":[{"type":"choice","id":"x","value":"c","options":[{"value":"a","label":"A"},{"value":"b","label":"B"}]}]}"""))
        // com.test.b does not declare ui.action, so it cannot show controls
        assertEquals(ErrorCode.PERMISSION_DENIED, code("""{"blocks":[{"type":"actions","items":[{"id":"go","label":"Go"}]}]}"""))
        rig.host.call(b, "ui.render", screen("""{"blocks":[{"type":"camera"},{"type":"text","text":"hi","style":"result"},{"type":"trigger","hints":["Tap"]}]}"""))
        assertEquals(3, rig.app(b).screen!!.blocks.size)
        rig.host.shutdown()
    }

    @Test fun `Explore warns about safety and saves observations`() = test {
        val rig = Rig()
        rig.beetle.scene = "mushroom"
        val id = rig.run(resource("explore.bug"))
        rig.press(rig.beetle)
        until { rig.phone.spoken.size == 1 }
        assertContains(rig.phone.spoken[0], "safe to eat")
        assertEquals(1, (rig.host.storage.get(id, "observations") as JsonArray).size)
        rig.host.shutdown()
    }

    // ----- permissions and isolation --------------------------------------------------------------

    @Test fun `apps wait for permission review, and denied or revoked permissions fail at call time`() = test {
        val rig = Rig()
        val body = """ctx.events.on("button.pressed", async () => {
            try { await ctx.camera.capture(); await ctx.audio.speak("captured"); } catch (e) { await ctx.audio.speak("error " + e.code); }
        });"""
        val id = rig.host.installApp(pack(body)).id
        assertEquals(AppState.Validated, rig.app().state)
        assertEquals(ErrorCode.PERMISSION_DENIED, assertFailsWith<BugOSException> { rig.host.startApp(id) }.code)
        rig.host.grant(id, listOf("audio.speak")) // speech allowed, camera not
        rig.host.startApp(id)
        rig.press(rig.beetle)
        until { rig.phone.spoken.size == 1 }
        assertEquals("error PERMISSION_DENIED", rig.phone.spoken[0])
        assertTrue(rig.beetle.wasRecording.isEmpty())
        rig.host.grant(id, listOf("camera.capture"))
        rig.press(rig.beetle)
        until { rig.phone.spoken.size == 2 }
        assertEquals("captured", rig.phone.spoken[1])
        rig.host.revoke(id, "camera.capture") // takes effect immediately, while running
        rig.press(rig.beetle)
        until { rig.phone.spoken.size == 3 }
        assertEquals("error PERMISSION_DENIED", rig.phone.spoken[2])
        assertFailsWith<BugOSException> { rig.host.grant(id, listOf("microphone.record")) } // never declared
        rig.host.shutdown()
    }

    @Test fun `the sandbox exposes no host, file or network APIs`() = test {
        val rig = Rig()
        rig.run(pack("""
            const names = ["process", "require", "fetch", "XMLHttpRequest", "WebSocket", "java", "Packages", "std", "os", "importScripts", "load"];
            const seen = names.filter((k) => typeof globalThis[k] !== "undefined");
            let undeclared = "";
            try { await ctx.microphone.record(); } catch (e) { undeclared = e.code; }
            await ctx.audio.speak(JSON.stringify({ seen, undeclared }));
        """))
        until { rig.phone.spoken.size == 1 }
        assertEquals("""{"seen":[],"undeclared":"PERMISSION_DENIED"}""", rig.phone.spoken[0])
        rig.host.shutdown()
    }

    @Test fun `one app cannot use another app's media handles or storage`() = test {
        val rig = Rig()
        val a = rig.host.installApp(pack("""ctx.events.on("button.pressed", async () => { const image = await ctx.camera.capture(); await ctx.storage.set("secret", "a-data"); await ctx.audio.speak(image.id); });""", manifestJson("com.test.a"))).id
        val b = rig.host.installApp(pack("""await ctx.audio.speak("b:" + String(await ctx.storage.get("secret")));""", manifestJson("com.test.b"))).id
        rig.host.grant(a); rig.host.grant(b); rig.host.setActiveApp(a); rig.host.startApp(a)
        rig.press(rig.beetle)
        until { rig.phone.spoken.size == 1 }
        val handle = buildJsonArray { add(buildJsonObject { put("image", buildJsonObject { put("id", rig.phone.spoken[0]) }) }) }
        rig.host.call(a, "ai.vision.ocr", handle) // the owner can use it
        assertEquals(ErrorCode.INVALID_REQUEST, assertFailsWith<BugOSException> { rig.host.call(b, "ai.vision.ocr", handle) }.code)
        rig.host.startApp(b)
        until { rig.phone.spoken.size == 2 }
        assertEquals("b:undefined", rig.phone.spoken[1])
        rig.host.shutdown()
    }

    // ----- resource limits and recovery -----------------------------------------------------------

    @Test fun `an app stuck in a loop is terminated and other apps keep working`() = test {
        val rig = Rig()
        val bad = rig.host.installApp(pack("""ctx.events.on("button.pressed", () => { while (true) {} });""", manifestJson("com.test.loop"))).id
        val good = rig.host.installApp(pack(DESCRIBE, manifestJson("com.test.good"))).id
        rig.host.grant(bad); rig.host.grant(good); rig.host.setActiveApp(bad); rig.host.startApp(bad)
        rig.press(rig.beetle)
        until("execution limit") { rig.app(bad).state == AppState.Crashed }
        assertContains(rig.app(bad).error!!, "execution time limit")
        rig.host.setActiveApp(good)
        rig.press(rig.beetle) // starts the good app on demand
        until { rig.phone.spoken.size == 1 }
        rig.host.shutdown()
    }

    @Test fun `an app that exhausts its memory limit is terminated`() = test {
        val rig = Rig()
        val id = rig.run(pack("""ctx.events.on("button.pressed", () => { const hog = []; while (true) hog.push(new Array(100000).fill("x")); });"""))
        rig.press(rig.beetle)
        until("memory limit", 10_000) { rig.app(id).state == AppState.Crashed }
        assertTrue(Regex("memory limit|execution time limit").containsMatchIn(rig.app(id).error!!), rig.app(id).error)
        rig.host.shutdown()
    }

    @Test fun `a crashing app is reported and can be replaced without restarting BugOS`() = test {
        val rig = Rig()
        assertContains(assertFailsWith<BugOSException> { rig.run(pack("""throw new Error("boom")""")) }.message!!, "boom")
        until { rig.app().state == AppState.Crashed }
        rig.run(pack("""ctx.log("fixed")"""))
        assertEquals(AppState.Running, rig.app().state)
        rig.host.stopApp("com.test.app")
        assertEquals(AppState.Stopped, rig.app().state)
        rig.host.run { emergencyStop() }
    }

    @Test fun `timers work, errors in handlers are contained, and emergency stop halts everything`() = test {
        val rig = Rig()
        val id = rig.run(pack("""
            ctx.events.on("button.pressed", async (e) => {
              if (e.kind === "double") throw new Error("handler bug");
              await new Promise((r) => setTimeout(r, 30));
              await ctx.audio.speak("after timer");
            });"""))
        rig.press(rig.beetle, "double")
        rig.press(rig.beetle)
        until { rig.phone.spoken.size == 1 }
        assertEquals("after timer", rig.phone.spoken[0])
        assertEquals(AppState.Running, rig.app(id).state)
        assertTrue(rig.host.logs.any { "handler bug" in it.message })
        rig.host.emergencyStop()
        assertEquals(AppState.Stopped, rig.app(id).state)
    }

    @Test fun `waiting on the host for longer than the execution limit is not counted as running`() = test {
        val rig = Rig()
        val id = rig.run(pack("""
            ctx.events.on("button.pressed", async () => {
              await new Promise((r) => setTimeout(r, 3000));
              await ctx.audio.speak("still here");
            });"""))
        rig.press(rig.beetle)
        until("slow wait", 8_000) { rig.phone.spoken.size == 1 || rig.app(id).state == AppState.Crashed }
        assertEquals(null, rig.app(id).error)
        assertEquals(AppState.Running, rig.app(id).state)
        rig.host.shutdown()
    }

    // ----- devices --------------------------------------------------------------------------------

    @Test fun `capture follows the pressed device and unsupported capabilities fail explicitly`() = test {
        val rig = Rig()
        rig.beetle.scene = "mushroom"; rig.phone.scene = "resistor"
        rig.run(pack(DESCRIBE + """
            try { await ctx.audio.speak("hi", { device: "beetle_001" }); } catch (e) { await ctx.audio.speak(e.code); }"""))
        until { rig.phone.spoken.size == 1 }
        assertEquals("CAPABILITY_UNAVAILABLE", rig.phone.spoken[0]) // the Beetle has no speaker
        rig.press(rig.phone); until { rig.phone.spoken.size == 2 }
        rig.press(rig.beetle); until { rig.phone.spoken.size == 3 }
        assertContains(rig.phone.spoken[1], "resistor")
        assertContains(rig.phone.spoken[2], "mushroom")
        rig.host.shutdown()
    }

    // ----- AI engine ------------------------------------------------------------------------------

    @Test fun `missing models, offline mode, timeouts and cancellation give the documented errors`() = test {
        val rig = Rig()
        val ai = rig.host.ai
        suspend fun code(block: suspend () -> Unit) = assertFailsWith<BugOSException> { block() }.code
        ai.removeModel("mock")
        assertEquals(ErrorCode.MODEL_NOT_INSTALLED, code { ai.request("text.chat", AiInput(), "t") })
        ai.registerModel(MockBackend.MODEL.copy(id = "cloud", offline = false))
        assertEquals(ErrorCode.OFFLINE_REQUIRED, code { ai.request("text.chat", AiInput(), "t") }) // no silent fallback
        ai.removeModel("cloud")
        ai.registerBackend(object : Backend { override val id = "slow"; override suspend fun run(model: ModelInfo, capability: String, input: AiInput) = buildJsonObject { delay(3000) } })
        ai.registerModel(ModelInfo("slow", "Slow", setOf("text.chat"), "slow", true, "x"))
        assertEquals(ErrorCode.TIMEOUT, code { ai.request("text.chat", AiInput(), "t", timeoutMs = 50) })
        coroutineScope {
            val running = async { code { ai.request("text.chat", AiInput(), "a") } }
            val queued = async { code { ai.request("text.chat", AiInput(), "a") } }
            delay(100)
            ai.cancelOwner("a")
            assertEquals(ErrorCode.CANCELLED, running.await())
            assertEquals(ErrorCode.CANCELLED, queued.await())
        }
    }

    // ----- tools for models: search, pages, code ---------------------------------------------------

    @Test fun `apps can run code in isolation and search the web through the user's search service`() = test {
        val asked = mutableListOf<String>()
        val rig = Rig(searchWeb = { r ->
            asked += r.url
            WebResponse(200, """{"results":[{"title":"<b>Aconcagua</b>","url":"https://example.org/a","content":"Highest  peak\nin the Americas."},{"title":"","url":"https://example.org/b"},{"title":"Bad","url":"javascript:alert(1)"}]}""")
        })
        var n = 0
        suspend fun out(body: String, network: Boolean = false): String {
            val before = rig.phone.spoken.size
            val manifest = manifestJson(id = "com.test.t${n++}", permissions = if (network) """["audio.speak","network"]""" else """["audio.speak"]""").replace("\"networkAccess\":false", "\"networkAccess\":$network")
            rig.run(pack("""const t = async (f) => { try { return JSON.stringify(await f()); } catch (e) { return e.code + ": " + e.message; } }; await ctx.audio.speak(await t(async () => { $body }));""", manifest))
            until { rig.phone.spoken.size > before }
            return rig.phone.spoken.last()
        }
        // A value comes back; nothing of the app or the host is reachable; broken and runaway code is refused.
        assertEquals("\"42\"", out("""return (await ctx.code.run("const a = [1, 2, 3]; a.reduce((x, y) => x + y) * 7")).result;"""))
        assertEquals("\"undefined,undefined,undefined,undefined\"", out("""return (await ctx.code.run("[typeof ctx, typeof __bugos, typeof __bugosHostCall, typeof fetch].join()")).result;"""))
        assertEquals("\"a`b\\\"d\"", out("""return (await ctx.code.run("'a`b\"d'")).result;"""))
        assertContains(out("""return await ctx.code.run("nope(");"""), "INVALID_REQUEST")
        assertContains(out("""return await ctx.code.run("for (;;) {}");"""), "TIMEOUT")

        // Search needs the network permission and a search service, is refused offline, and returns cleaned-up results.
        assertContains(out("""return await ctx.web.search("x");"""), "PERMISSION_DENIED")
        assertContains(out("""return await ctx.web.search("x");""", network = true), "OFFLINE_REQUIRED")
        rig.host.setOfflineMode(false)
        assertContains(out("""return await ctx.web.search("x");""", network = true), "CAPABILITY_UNAVAILABLE: Web search is not set up")
        assertFailsWith<BugOSException> { rig.host.setSearchUrl("search.test") }
        // With no address set, search on this device is used when it is installed (the app says where it listens).
        var started = 0
        rig.host.localSearch = { null }
        assertContains(out("""return await ctx.web.search("x");""", network = true), "CAPABILITY_UNAVAILABLE: Web search is not set up")
        rig.host.localSearch = { started++; "http://127.0.0.1:4000/secret" }
        assertContains(out("""return await ctx.web.search("on device");""", network = true), "Aconcagua")
        assertEquals(listOf("http://127.0.0.1:4000/secret/search?format=json&q=on+device"), asked); assertEquals(1, started)
        asked.clear()
        rig.host.localSearch = { throw BugOSException(ErrorCode.TIMEOUT, "On-device search took too long to start.") }
        assertContains(out("""return await ctx.web.search("x");""", network = true), "TIMEOUT: On-device search took too long")
        // An address the user set wins over on-device search.
        rig.host.setSearchUrl(" http://192.168.1.5:8888/ ")
        assertEquals("http://192.168.1.5:8888", rig.host.state.value.searchUrl)
        assertEquals("""[{"title":"Aconcagua","url":"https://example.org/a","text":"Highest peak in the Americas."}]""", out("""return await ctx.web.search("tallest mountain?");""", network = true))
        assertEquals(listOf("http://192.168.1.5:8888/search?format=json&q=tallest+mountain%3F"), asked)
        assertTrue(rig.host.state.value.activity.any { it.kind == "search" && it.detail == "tallest mountain?" })
    }

    @Test fun `Chat lets the chosen model search, read a page and calculate before it answers`() = test {
        val fetched = mutableListOf<String>()
        val rig = Rig(
            trusted = TRUSTED,
            web = { r -> fetched += r.url; WebResponse(200, "<html><head><title>Aconcagua facts</title></head><body><nav>menu</nav><article><h1>Aconcagua</h1><p>It stands 6,961 metres tall.</p></article></body></html>") },
            searchWeb = { r -> fetched += r.url; WebResponse(200, """{"results":[{"title":"Aconcagua","url":"https://example.org/aconcagua","content":"Mountain in Argentina."}]}""") },
        )
        val prompts = mutableListOf<Pair<String, String>>()
        rig.host.ai.registerBackend(object : Backend {
            override val id = "script"
            override suspend fun run(model: ModelInfo, capability: String, input: AiInput) = buildJsonObject {
                val prompt = (input.json["prompt"] as? JsonPrimitive)?.content.orEmpty(); val system = (input.json["system"] as? JsonPrimitive)?.content.orEmpty()
                prompts += prompt to system
                val question = prompt.substringBefore("\n\nWhat you have found so far:").lines().last()
                if ("slowly" in question) { input.onText?.invoke("plain answer"); kotlinx.coroutines.delay(400) }
                put("text", when {
                    "tall" !in question -> "plain answer to: $question"
                    "Do not use another tool" !in system && "web_search(" !in prompt -> "Let me check.\n{\"tool\":\"web_search\",\"query\":\"Aconcagua height\"}"
                    "Do not use another tool" !in system && "web_fetch(" !in prompt -> "{\"tool\":\"web_fetch\",\"url\":\"r1\"}"
                    "Do not use another tool" !in system && "run_javascript(" !in prompt -> "{\"tool\":\"run_javascript\",\"code\":\"Math.round(6961 * 3.28084)\"}"
                    "6,961 metres" in prompt && "returned:\n22838" in prompt -> "Aconcagua is 6,961 metres, about 22,838 feet."
                    else -> "I could not find out."
                })
            }
        })
        rig.host.ai.registerModel(ModelInfo("script-1", "Scripted", setOf("text.chat"), "script", offline = true, license = "x"))
        rig.host.setSearchUrl("http://search.test:8888")
        val id = rig.run(resource("chat.bug"))
        fun blocks() = rig.app(id).screen?.blocks.orEmpty()
        fun messages() = blocks().filterIsInstance<Block.Messages>().firstOrNull()?.items.orEmpty().filter { !it.pending && !it.streaming }
        fun input() = blocks().filterIsInstance<Block.Input>().firstOrNull()
        suspend fun say(text: String) { val n = messages().size; rig.host.uiAction(id, "say", text); until("an answer to $text") { messages().size == n + 2 && input()?.busy == false } }

        until { input() != null }
        assertEquals(listOf("Mock", "Scripted"), blocks().filterIsInstance<Block.Choice>().first().options.map { it.label })
        assertFailsWith<BugOSException> { rig.host.uiAction(id, "say", "   ") }
        rig.host.uiAction(id, "model", "1")
        until { blocks().filterIsInstance<Block.Choice>().first().value == "1" }

        run {
            say("what is two plus two?")
            assertEquals("plain answer to: what is two plus two?" to "Scripted", messages().last().let { it.text to it.note }) // it knew, so no tool
            assertEquals(listOf(Block.Action("retry", "Try again", false)), messages().last().actions)
            assertTrue(messages().first().fromUser)
        }

        // Offline mode: the model asks to search, is told it cannot, and the user is told why.
        say("how tall is Aconcagua?")
        assertEquals(emptyList(), fetched)
        assertTrue(blocks().filterIsInstance<Block.Text>().any { "offline mode is on" in it.text })

        // Allowed: search, read the page it picked, calculate, then answer with what it did and its sources.
        rig.host.setOfflineMode(false)
        say("how tall is Aconcagua in feet?")
        assertEquals(listOf("http://search.test:8888/search?format=json&q=Aconcagua+height", "https://example.org/aconcagua"), fetched)
        assertEquals("Aconcagua is 6,961 metres, about 22,838 feet." to "Scripted · searched the web · read 1 page · ran a calculation", messages().last().let { it.text to it.note })
        assertEquals(listOf(Block.Source("Aconcagua", "https://example.org/aconcagua")), messages().last().sources)
        assertContains(prompts.last().first, "web_fetch(r1) returned:\nAconcagua facts\n# Aconcagua\n\nIt stands 6,961 metres tall.")

        // The conversation is kept across a restart.
        val kept = messages().size
        rig.host.stopApp(id); rig.host.startApp(id)
        until { messages().size == kept }

        // An answer is shown while it is being written.
        rig.host.uiAction(id, "say", "answer slowly")
        until("a streamed part") { blocks().filterIsInstance<Block.Messages>().firstOrNull()?.items.orEmpty().any { it.streaming && it.text == "plain answer" } }
        until { input()?.busy == false }

        // Its conversations are listed on an inner screen, which goes back inside the app.
        rig.host.uiAction(id, "chats")
        until { rig.app(id).screen?.back == "close" }
        assertTrue(blocks().filterIsInstance<Block.Items>().last().items.single().let { it.id!!.startsWith("open:") && it.remove!!.startsWith("del:") })
        rig.host.uiAction(id, "close")
        until { rig.app(id).screen?.back == null }

        // A text file arrives as text, a photo as a handle the app can show and have looked at; anything else is refused.
        val n = messages().size
        rig.host.uiAction(id, "say", "when is the launch?", listOf(Picked("notes.txt", "text/plain", "The launch is on Friday.".toByteArray())))
        until("an answer about the file") { messages().size == n + 2 && input()?.busy == false }
        assertContains(prompts.last().first, "[Attached file \"notes.txt\"]\nThe launch is on Friday.\n[End of file]\n\nwhen is the launch?")
        assertEquals(listOf("notes.txt"), messages()[n].attachments.map { it.name })
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==")
        rig.host.uiAction(id, "say", "", listOf(Picked("photo.png", "image/png", png)))
        until("an answer about the photo") { messages().size == n + 4 && input()?.busy == false }
        assertEquals("What is in this photo?", messages()[n + 2].text)
        assertTrue(messages()[n + 2].attachments.single().media!!.bytes.contentEquals(png))
        assertFailsWith<BugOSException> { rig.host.uiAction(id, "say", "x", listOf(Picked("a.bin", "", byteArrayOf(0, 1, 2, -1)))) }
        assertFailsWith<BugOSException> { rig.host.uiAction(id, "say", "x", List(5) { Picked("a.txt", "", "a".toByteArray()) }) }
    }

    // ----- persistence ----------------------------------------------------------------------------

    @Test fun `apps and grants survive a restart, and uninstall removes data`() = test {
        val dir = Files.createTempDirectory("bugos-persist").toFile()
        val first = Rig(dir)
        val id = first.run(pack("""await ctx.storage.set("k", 1);"""))
        until { first.host.storage.get(id, "k") == JsonPrimitive(1) }
        first.host.shutdown()
        val second = Rig(dir)
        assertEquals(AppState.Ready, second.app(id).state)
        assertTrue(second.host.permissions.has(id, "camera.capture"))
        assertEquals(JsonPrimitive(1), second.host.storage.get(id, "k"))
        second.host.uninstallApp(id)
        assertTrue(second.host.state.value.apps.isEmpty())
        assertNull(second.host.storage.get(id, "k"))
        assertFalse(second.host.permissions.has(id, "camera.capture"))
    }
}
