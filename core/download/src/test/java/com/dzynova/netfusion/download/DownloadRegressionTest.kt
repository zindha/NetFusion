package com.dzynova.netfusion.download

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Network
import com.dzynova.netfusion.model.Chunk
import com.dzynova.netfusion.model.DownloadLifecycle
import com.dzynova.netfusion.model.PauseReason
import com.dzynova.netfusion.model.DownloadStatus
import com.dzynova.netfusion.model.DownloadTask
import com.dzynova.netfusion.model.Transport
import com.dzynova.netfusion.net.AvailableLink
import com.dzynova.netfusion.net.LinkProvider
import com.dzynova.netfusion.net.TrafficLedger
import com.dzynova.netfusion.net.LinkTraffic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** Exercises the production engine with real HTTP and file I/O; Android services are absent on the JVM. */
class DownloadRegressionTest {
    @Test fun `cellular fallback requires consent even without Wi-Fi`() {
        val engine = allocate(DownloadEngine::class.java)
        val link = link(Transport.CELLULAR, OkHttpClient())
        val method = DownloadEngine::class.java.getDeclaredMethod("linkIsUsableForAutoResume",
            AvailableLink::class.java, AppSettings::class.java, Map::class.java).apply { isAccessible = true }
        assertEquals(false, method.invoke(engine, link, AppSettings(), mapOf(link.id to link)))
    }

    @Test fun `one tap recovers interrupted and system paused files only once`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, _, _, _ ->
            val paused = DownloadTask(id = "manual", status = DownloadStatus.PAUSED)
            repo.add(paused)
            repo.add(paused.copy(id = "timeout", error = PauseReason.FOREGROUND_BUDGET))
            repo.add(paused.copy(id = "blocked", error = PauseReason.SERVICE_REFUSED))
            repo.add(paused.copy(id = "restored", autoResume = true))
            repo.add(paused.copy(id = "failed", status = DownloadStatus.FAILED, autoResume = true))
            repo.add(paused.copy(id = "canceled", status = DownloadStatus.CANCELED, autoResume = true))
            engine.pauseAllForSystem(PauseReason.FOREGROUND_BUDGET)
            assertTrue(engine.resumeInterrupted())
            engine.resumeInterrupted()
            withTimeout(3000) { engine.state.first { it.queuedCount == 3 } }
            assertEquals(setOf("timeout", "blocked", "restored"), repo.tasks.value
                .filter { it.status == DownloadStatus.QUEUED }.map { it.id }.toSet())
            assertEquals(DownloadStatus.PAUSED, repo.find("manual")?.status)
        }
    }

    @Test fun `one tap leaves system pause intact without cellular consent`() = runBlocking {
        withEngine(Transport.CELLULAR) { engine, repo, _, _, _, _ ->
            val task = DownloadTask(id = "blocked", status = DownloadStatus.PAUSED, error = PauseReason.SERVICE_REFUSED)
            repo.add(task)
            assertFalse(engine.resumeInterrupted())
            assertEquals(task, repo.find(task.id))
            assertEquals(0, engine.state.value.queuedCount)
        }
    }

    @Test fun `initial connectivity observation preserves manual pause`() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("pause-regression").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val context = testContext(root)
            val repo = DownloadRepository(context)
            repo.add(DownloadTask(id = "paused", status = DownloadStatus.PAUSED))
            val engine = DownloadEngine(context, repo, provider(link(Transport.WIFI, OkHttpClient())),
                TrafficLedger(context), SettingsStore(context), scope)
            DownloadEngine::class.java.getDeclaredMethod("watchConnectivity").apply {
                isAccessible = true
                invoke(engine)
            }
            assertNull(withTimeoutOrNull(300) { repo.tasks.first { tasks ->
                tasks.any { it.id == "paused" && it.status != DownloadStatus.PAUSED }
            } })
            assertEquals(DownloadStatus.PAUSED, repo.find("paused")?.status)
        } finally { scope.cancel(); root.deleteRecursively() }
    }

    @Test fun `connectivity resumes interrupted tasks`() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("resume-regression").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val context = testContext(root)
            val repo = DownloadRepository(context)
            repo.add(DownloadTask(id = "interrupted", status = DownloadStatus.PAUSED, autoResume = true))
            val engine = DownloadEngine(context, repo, provider(link(Transport.WIFI, OkHttpClient())),
                TrafficLedger(context), SettingsStore(context), scope)
            DownloadEngine::class.java.getDeclaredMethod("watchConnectivity").apply {
                isAccessible = true; invoke(engine)
            }
            withTimeout(2000) { repo.tasks.first { it.single().status == DownloadStatus.QUEUED } }
            Unit
        } finally { scope.cancel(); root.deleteRecursively() }
    }

    @Test fun `process restart restores interrupted tasks as boot-resumable`() = runBlocking {
        val root = kotlin.io.path.createTempDirectory("boot-resume").toFile()
        try {
            val context = testContext(root)
            val before = DownloadRepository(context)
            before.add(DownloadTask(id = "interrupted", status = DownloadStatus.DOWNLOADING))
            before.add(DownloadTask(id = "user-paused", status = DownloadStatus.PAUSED))

            val after = DownloadRepository(context)
            after.load()

            val interrupted = requireNotNull(after.find("interrupted"))
            assertEquals(DownloadStatus.PAUSED, interrupted.status)
            assertTrue(interrupted.autoResume)
            assertTrue(DownloadLifecycle.isBootResumeCandidate(interrupted))

            val userPaused = requireNotNull(after.find("user-paused"))
            assertEquals(DownloadStatus.PAUSED, userPaused.status)
            assertFalse(userPaused.autoResume)
            assertFalse(DownloadLifecycle.isBootResumeCandidate(userPaused))
        } finally { root.deleteRecursively() }
    }

    @Test fun `startup clears yesterday counters from memory and disk`() {
        val values = mutableMapOf<String, Any>("day" to LocalDate.now().minusDays(1).toEpochDay(),
            "bytes_today_cellular" to 999L)
        val context = testContext(traffic = values)
        val ledger = TrafficLedger(context)
        assertEquals(0L, ledger.bytesToday("cellular"))
        ledger.flush()
        assertEquals(0L, TrafficLedger(context).bytesToday("cellular"))
    }

    @Test fun `same day usage survives process restart`() {
        val values = mutableMapOf<String, Any>("day" to LocalDate.now().toEpochDay(),
            "bytes_today_cellular" to 999L)
        assertEquals(999L, TrafficLedger(testContext(traffic = values)).bytesToday("cellular"))
    }

    @Test fun `concurrent read reservations cannot overspend a shared budget`() {
        val ledger = TrafficLedger(testContext())
        val first = ledger.reserveRead("cellular", 800, 1024)
        val second = ledger.reserveRead("cellular", 800, 1024)
        assertEquals(800, first.bytes)
        assertEquals(224, second.bytes)
        first.complete(400)
        second.complete(224)
        val third = ledger.reserveRead("cellular", 800, 1024)
        assertEquals(400, third.bytes)
        third.complete(400)
        val exhausted = ledger.reserveRead("cellular", 1, 1024)
        assertEquals(0, exhausted.bytes)
        exhausted.complete(0)
        assertEquals(1024L, ledger.bytesToday("cellular"))
    }

    @Test fun `disabling a link stops the next body read`() = runBlocking {
        withEngine(Transport.WIFI) { engine, _, ledger, settings, _, _ ->
            settings.setWifiEnabled(false)
            val failure = runCatching {
                invokeSuspend(engine, "readFromLink", "DATA".byteInputStream(), ByteArray(4), 4,
                    link(Transport.WIFI, serverClient))
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(0L, ledger.bytesToday("wifi"))
        }
    }

    @Test fun `large read pays for all bytes at low rate`() = runBlocking {
        assertNull(withTimeoutOrNull(200) { RateGate(1024).acquire(65536); true })
    }

    @Test fun `settings store persists and clears the global speed cap`() {
        val root = kotlin.io.path.createTempDirectory("settings-test").toFile()
        try {
            val context = testContext(root)
            SettingsStore(context).setGlobalCap(2L * 1024 * 1024)
            assertEquals(2L * 1024 * 1024, SettingsStore(context).settings.value.globalCapBytesPerSecond)
            SettingsStore(context).setGlobalCap(null)
            assertNull(SettingsStore(context).settings.value.globalCapBytesPerSecond)
        } finally { root.deleteRecursively() }
    }

    @Test fun `settings store persists and clears the chosen download folder`() {
        val root = kotlin.io.path.createTempDirectory("settings-folder-test").toFile()
        try {
            val context = testContext(root)
            val tree = "content://com.android.externalstorage.documents/tree/primary%3ADownload%2FNetFusion"
            SettingsStore(context).setDownloadTreeUri(tree)
            assertEquals(tree, SettingsStore(context).settings.value.downloadTreeUri)
            SettingsStore(context).setDownloadTreeUri("   ")
            assertNull(SettingsStore(context).settings.value.downloadTreeUri)
        } finally { root.deleteRecursively() }
    }

    @Test fun `adaptive routing defaults on and persists the even rotation override`() {
        val context = testContext()
        val store = SettingsStore(context)
        assertTrue(store.settings.value.adaptiveRouting)
        store.setAdaptiveRouting(false)
        store.setFusionRouting(false)
        assertFalse(SettingsStore(context).settings.value.adaptiveRouting)
    }

    @Test fun `routing app selection survives a service stop and reload`() {
        val context = testContext()
        val store = SettingsStore(context)
        assertEquals(RoutingApps(false, emptySet()), store.settings.value.routingApps)
        val apps = RoutingApps(true, setOf("org.browser", "org.music"))
        store.setRoutingApps(apps)
        store.setFusionRouting(false)
        assertEquals(apps, SettingsStore(context).settings.value.routingApps)
    }

    @Test fun `routing exclusions always include the vpn itself`() {
        val apps = RoutingApps(false, setOf("org.browser", "org.vpn"))
        assertEquals(setOf("org.browser", "org.vpn"), apps.filterPackages("org.vpn"))
        assertEquals(setOf("org.vpn"), RoutingApps().filterPackages("org.vpn"))
    }

    @Test fun `routing includes exclude self and require a successfully added app`() {
        val apps = RoutingApps(true, setOf("org.browser", "org.vpn"))
        assertEquals(setOf("org.browser"), apps.filterPackages("org.vpn"))
        assertFalse(apps.canStart(0))
        assertTrue(apps.canStart(1))
    }

    @Test fun `settings store persists fusion routing preference`() {
        val root = kotlin.io.path.createTempDirectory("settings-routing-test").toFile()
        try {
            val context = testContext(root)
            assertFalse(SettingsStore(context).settings.value.fusionRouting)
            SettingsStore(context).setFusionRouting(true)
            assertTrue(SettingsStore(context).settings.value.fusionRouting)
            SettingsStore(context).setFusionRouting(false)
            assertFalse(SettingsStore(context).settings.value.fusionRouting)
        } finally { root.deleteRecursively() }
    }

    @Test fun `live traffic combines completed reads and VPN charges by direction and link`() {
        val ledger = TrafficLedger(testContext())
        ledger.add("wifi", 600)
        val start = ledger.sample(100L)
        assertEquals(LinkTraffic(0, 0, 600), start.ratesSince(null)["wifi"])
        val first = ledger.reserveRead("wifi", 400, null)
        val second = ledger.reserveRead("wifi", 200, null)
        second.complete(150)
        first.complete(350)
        ledger.tryCharge("wifi", 100, null, upload = false)
        ledger.tryCharge("wifi", 200, null, upload = true)
        ledger.tryCharge("cellular", 40, 50, upload = true)
        assertFalse(ledger.tryCharge("cellular", 20, 50, upload = true))
        val end = ledger.sample(2100L)
        val rates = end.ratesSince(start)
        assertEquals(LinkTraffic(300, 100, 1400), rates["wifi"])
        assertEquals(LinkTraffic(0, 20, 40), rates["cellular"])
        assertEquals(LinkTraffic(0, 0, 1400), ledger.sample(3100L).ratesSince(end)["wifi"])
    }

    @Test fun `ledger sleeps when clean and wakes for traffic and rollover`() = runBlocking {
        var day = LocalDate.now().toEpochDay()
        val ledger = TrafficLedger(testContext()) { day }
        ledger.flush()
        assertNull(withTimeoutOrNull(100) { ledger.awaitChanges() })
        ledger.add("wifi", 7)
        withTimeout(1000) { ledger.awaitChanges() }
        ledger.flush()
        assertEquals(7L, ledger.today.value["wifi"])
        assertTrue(ledger.tryCharge("wifi", 3, null, upload = true))
        withTimeout(1000) { ledger.awaitChanges() }
        ledger.flush()
        assertEquals(10L, ledger.today.value["wifi"])
        day++
        ledger.flush()
        assertTrue(ledger.today.value.isEmpty())
        assertNull(withTimeoutOrNull(100) { ledger.awaitChanges() })
    }

    @Test fun `manual reset and midnight discard previous rate baselines`() {
        var day = LocalDate.now().toEpochDay()
        val ledger = TrafficLedger(testContext()) { day }
        ledger.tryCharge("wifi", 100, null, upload = true)
        val before = ledger.sample(0)
        ledger.resetToday()
        ledger.add("wifi", 500)
        val reset = ledger.sample(1000)
        assertEquals(LinkTraffic(0, 0, 500), reset.ratesSince(before)["wifi"])
        day++
        ledger.add("wifi", 800)
        val midnight = ledger.sample(2000)
        assertEquals(LinkTraffic(0, 0, 800), midnight.ratesSince(reset)["wifi"])
        ledger.tryCharge("wifi", 50, null, upload = true)
        assertEquals(LinkTraffic(0, 100, 850), ledger.sample(2500).ratesSince(midnight)["wifi"])
    }

    @Test fun `traffic ledger tryCharge respects a daily budget atomically`() {
        val ledger = TrafficLedger(testContext())
        assertTrue(ledger.tryCharge("cellular", 600, 1000))
        assertFalse(ledger.tryCharge("cellular", 500, 1000))
        assertEquals(600L, ledger.bytesToday("cellular"))
        assertTrue(ledger.tryCharge("cellular", 400, 1000))
        assertFalse(ledger.tryCharge("cellular", 1, 1000))
        assertEquals(1000L, ledger.bytesToday("cellular"))
        assertTrue(ledger.tryCharge("wifi", 2048, null))
        assertEquals(2048L, ledger.bytesToday("wifi"))
    }

    @Test fun `global cap throttles a single stream`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, settings, server, _ ->
            settings.setGlobalCap(8L * 1024)
            server.enqueue(MockResponse().setBody("X".repeat(16 * 1024)))
            val task = DownloadTask(id = "global-cap", url = server.url("/file").toString(),
                fileName = "global-cap.bin", totalBytes = 16L * 1024, supportsRanges = false)
            repo.add(task)
            val started = System.nanoTime()
            invokeSuspend(engine, "runSingleStream", task)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertEquals(DownloadStatus.COMPLETED, repo.find(task.id)?.status)
            assertTrue("Global cap should throttle the read loop, took ${elapsedMs}ms", elapsedMs >= 700)
        }
    }

    @Test fun `global cap throttles a ranged chunk`() = runBlocking {
        withEngine(Transport.WIFI) { engine, _, _, _, server, root ->
            server.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-16383/16384").setBody("X".repeat(16384)))
            val task = DownloadTask(id = "global-cap-range", url = server.url("/file").toString(),
                totalBytes = 16384)
            val file = File(root, "chunk")
            RandomAccessFile(file, "rw").channel.use { channel ->
                val started = System.nanoTime()
                invokeSuspend(engine, "fetchChunk", task, link(Transport.WIFI, serverClient), Chunk(0, 0, 16383),
                    channel, AtomicLong(), ConcurrentHashMap<String, AtomicLong>(), emptyMap<String, RateGate>(),
                    RateGate(8192), ConcurrentHashMap<Int, Long>(), emptyMap<Int, Long>())
                val elapsedMs = (System.nanoTime() - started) / 1_000_000
                assertTrue("Global cap should throttle ranged reads, took ${elapsedMs}ms", elapsedMs >= 700)
            }
            assertEquals(16384L, file.length())
        }
    }

    @Test fun `single stream stops at budget and removes incomplete output`() = runBlocking {
        withEngine(Transport.CELLULAR) { engine, repo, ledger, settings, server, root ->
            settings.setCellularAssist(true)
            settings.setCellularDailyBudget(1024)
            server.enqueue(MockResponse().setBody("X".repeat(65536)))
            val task = DownloadTask(id = "budget", url = server.url("/file").toString(),
                fileName = "budget.bin", totalBytes = 65536, supportsRanges = false)
            repo.add(task)
            val failure = runCatching { invokeSuspend(engine, "runSingleStream", task) }.exceptionOrNull()
            assertTrue("Transfer should stop at its budget: $failure", failure is IOException)
            assertEquals(1024L, ledger.bytesToday("cellular"))
            assertNotEquals(DownloadStatus.COMPLETED, repo.find(task.id)?.status)
            assertFalse(File(root, "downloads/budget.part").exists())
        }
    }

    private val dataSha = "c97c29c7a71b392b437ee03fd17f09bb10b75e879466fc0eb757b2c4a78ac938"

    @Test fun `scheduled links survive restart without probing and verify once due`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, _, server, root ->
            val due = System.currentTimeMillis() + 60000
            val task = engine.submit(server.url("/file").toString(), expectedSha256 = dataSha, scheduledAt = due)
            val restored = DownloadRepository(testContext(root))
            restored.load()
            assertEquals(task, restored.find(task.id))
            engine.start()
            engine.startDue(due - 1)
            assertEquals(task, repo.find(task.id))
            assertEquals(0, server.requestCount)
            repeat(2) { server.enqueue(MockResponse().setBody("DATA")) }
            engine.startDue(due)
            engine.startDue(due)
            val done = withTimeout(5000) { repo.tasks.first { it.single().isFinished }.single() }
            assertEquals(DownloadStatus.COMPLETED, done.status)
            assertNull(done.scheduledAt)
            assertEquals(dataSha, done.expectedSha256)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun `starting a scheduled link clears its persisted start time`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, _, server, _ ->
            val due = System.currentTimeMillis() + 60000
            val task = engine.submit(server.url("/file").toString(), scheduledAt = due)
            // The first request is the probe, the second the transfer itself.
            server.enqueue(MockResponse().setBody("DATA"))
            server.enqueue(MockResponse().setBody("DATA"))
            engine.start()
            engine.startDue(due)
            val done = withTimeout(5000) { repo.tasks.first { it.single().isFinished }.single() }
            assertNull(done.scheduledAt)
            assertNull(repo.find(task.id)?.scheduledAt)
        }
    }

    @Test fun `stale alarms ignore moved and canceled schedules and start now clears the date`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, _, server, _ ->
            val due = System.currentTimeMillis() + 60000
            val url = server.url("/later").toString()
            val first = engine.submit(url, scheduledAt = due)
            val second = engine.submit(url, scheduledAt = due)
            engine.reschedule(first.id, due + 1000)
            engine.cancel(second.id)
            withTimeout(2000) { repo.tasks.first { it.size == 1 } }
            engine.startDue(due)
            assertEquals(due + 1000, repo.find(first.id)?.scheduledAt)
            assertEquals(0, engine.state.value.queuedCount)
            engine.resume(first.id)
            withTimeout(2000) { engine.state.first { it.queuedCount == 1 } }
            assertNull(repo.find(first.id)?.scheduledAt)
            assertNull(repo.find(second.id))
        }
    }

    @Test fun `scheduling works offline and rejects invalid dates and addresses`() = runBlocking {
        withEngine(Transport.CELLULAR) { engine, repo, _, _, server, _ ->
            val due = System.currentTimeMillis() + 60000
            val url = server.url("/file").toString()
            assertTrue(runCatching { engine.submit(url, scheduledAt = 1L) }.isFailure)
            assertTrue(runCatching { engine.submit("https://", scheduledAt = due) }.isFailure)
            engine.submit(url, scheduledAt = due)
            assertEquals(1, repo.tasks.value.size)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun `malformed checksums fail before probing`() = runBlocking {
        withEngine(Transport.WIFI) { engine, _, _, _, server, _ ->
            for (invalid in listOf(dataSha.drop(1), dataSha + "0", "z".repeat(64))) {
                val failure = runCatching { engine.submit(server.url("/file").toString(), expectedSha256 = invalid) }
                assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun `submitted checksum survives reload and verifies a stream`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, _, server, root ->
            repeat(2) { server.enqueue(MockResponse().setBody("DATA")) }
            val task = engine.submit(server.url("/file").toString(), expectedSha256 = " ${dataSha.uppercase()} ")
            val restored = DownloadRepository(testContext(root))
            restored.load()
            assertEquals(dataSha, restored.find(task.id)?.expectedSha256)
            assertFalse(task.supportsRanges)
            invokeSuspend(engine, "runTask", task)
            assertEquals(DownloadStatus.COMPLETED, repo.find(task.id)?.status)
        }
    }

    @Test fun `checksum mismatch removes output and disables automatic retry for both transfer paths`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, _, server, root ->
            for (ranges in listOf(false, true)) {
                val response = MockResponse().setBody("BAD!")
                if (ranges) response.setResponseCode(206).setHeader("Content-Range", "bytes 0-3/4")
                server.enqueue(response)
                val task = DownloadTask(id = "bad-$ranges", url = server.url("/file").toString(), fileName = "bad.bin",
                    totalBytes = 4, chunkSize = 4, totalChunks = 1, supportsRanges = ranges, expectedSha256 = dataSha)
                repo.add(task)
                invokeSuspend(engine, "runTask", task)
                val failed = requireNotNull(repo.find(task.id))
                assertEquals(DownloadStatus.FAILED, failed.status)
                assertTrue(failed.error.orEmpty().contains("SHA-256"))
                assertFalse(failed.autoResume)
                assertNull(failed.localPath)
                assertEquals(0L, failed.downloadedBytes)
                assertEquals(dataSha, failed.expectedSha256)
                assertFalse(File(root, "downloads").walk().any { it.isFile && (it.name.startsWith(task.id) || it.name == "bad.bin") })
            }
        }
    }

    @Test fun `resumed verification includes previously completed chunks in file order`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, _, server, root ->
            val first = "A".repeat(256 * 1024)
            val expected = "680317e0b37c59928f937b690e5db39512e214d42ea6ddd7315af7c395dcba1a"
            val task = DownloadTask(id = "resumed", url = server.url("/file").toString(), fileName = "data.bin",
                totalBytes = 262146, chunkSize = 262144, totalChunks = 2, expectedSha256 = expected)
            repo.add(task)
            val dir = File(root, "downloads").apply { mkdirs() }
            File(dir, "resumed.part").writeText("-".repeat(first.length) + "TA")
            JournalStore(dir).save(task.id, DownloadJournal(url = task.url, totalBytes = task.totalBytes, chunkSize = task.chunkSize,
                completed = mutableListOf(1)))
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-262143/262146").setBody(first))
            invokeSuspend(engine, "runTask", task)
            assertEquals(repo.find(task.id)?.error, DownloadStatus.COMPLETED, repo.find(task.id)?.status)
            assertEquals(first + "TA", File(requireNotNull(repo.find(task.id)?.localPath)).readText())
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun `exact budget permits a complete single stream`() = runBlocking {
        withEngine(Transport.CELLULAR) { engine, repo, ledger, settings, server, _ ->
            settings.setCellularAssist(true)
            settings.setCellularDailyBudget(4)
            server.enqueue(MockResponse().setBody("DATA"))
            val task = DownloadTask(id = "exact", url = server.url("/file").toString(),
                fileName = "exact.bin", totalBytes = 4, supportsRanges = false)
            repo.add(task)
            invokeSuspend(engine, "runSingleStream", task)
            assertEquals(DownloadStatus.COMPLETED, repo.find(task.id)?.status)
            assertEquals(4L, ledger.bytesToday("cellular"))
        }
    }

    @Test fun `changed last modified rejects bytes before writing`() = runBlocking {
        withEngine(Transport.WIFI) { engine, _, _, _, server, root ->
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-3/4")
                .setHeader("Last-Modified", "Tue, 02 Jan 2024 00:00:00 GMT").setBody("NEW!"))
            val task = DownloadTask(id = "changed", url = server.url("/file").toString(), totalBytes = 4,
                lastModified = "Mon, 01 Jan 2024 00:00:00 GMT")
            val file = File(root, "chunk")
            RandomAccessFile(file, "rw").channel.use { channel ->
                val failure = runCatching {
                    invokeSuspend(engine, "fetchChunk", task, link(Transport.WIFI, serverClient), Chunk(0, 0, 3),
                        channel, AtomicLong(), ConcurrentHashMap<String, AtomicLong>(), emptyMap<String, RateGate>(),
                        null, ConcurrentHashMap<Int, Long>(), emptyMap<Int, Long>())
                }.exceptionOrNull()
                assertTrue("Changed representation must fail: $failure", failure is RemoteChangedException)
            }
            assertEquals(0L, file.length())
            assertEquals(task.lastModified, server.takeRequest().getHeader("If-Range"))
        }
    }

    @Test fun `ranged worker cannot read past the daily budget`() = runBlocking {
        withEngine(Transport.CELLULAR) { engine, _, ledger, settings, server, root ->
            settings.setCellularAssist(true)
            settings.setCellularDailyBudget(1024)
            server.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-65535/65536").setBody("X".repeat(65536)))
            val task = DownloadTask(id = "range-budget", url = server.url("/file").toString(), totalBytes = 65536)
            val file = File(root, "chunk")
            RandomAccessFile(file, "rw").channel.use { channel ->
                val failure = runCatching {
                    invokeSuspend(engine, "fetchChunk", task, link(Transport.CELLULAR, serverClient), Chunk(0, 0, 65535),
                        channel, AtomicLong(), ConcurrentHashMap<String, AtomicLong>(), emptyMap<String, RateGate>(),
                        null, ConcurrentHashMap<Int, Long>(), emptyMap<Int, Long>())
                }.exceptionOrNull()
                assertTrue(failure is IOException)
            }
            assertEquals(1024L, ledger.bytesToday("cellular"))
            assertEquals(1024L, file.length())
        }
    }

    @Test fun `unchanged last modified allows the complete range`() = runBlocking {
        withEngine(Transport.WIFI) { engine, _, _, _, server, root ->
            val modified = "Mon, 01 Jan 2024 00:00:00 GMT"
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-3/4")
                .setHeader("Last-Modified", modified).setBody("DATA"))
            val task = DownloadTask(id = "unchanged", url = server.url("/file").toString(), totalBytes = 4,
                lastModified = modified)
            val file = File(root, "chunk")
            RandomAccessFile(file, "rw").channel.use { channel ->
                invokeSuspend(engine, "fetchChunk", task, link(Transport.WIFI, serverClient), Chunk(0, 0, 3),
                    channel, AtomicLong(), ConcurrentHashMap<String, AtomicLong>(), emptyMap<String, RateGate>(),
                    null, ConcurrentHashMap<Int, Long>(), emptyMap<Int, Long>())
            }
            assertEquals("DATA", file.readText())
        }
    }

    @Test fun `remote change removes saved output and forces a new probe`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, _, server, root ->
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-3/4")
                .setHeader("ETag", "\"new\"").setBody("NEW!"))
            val task = DownloadTask(id = "remote-change", url = server.url("/file").toString(), totalBytes = 4,
                chunkSize = 4, totalChunks = 1, etag = "\"old\"")
            repo.add(task)
            invokeSuspend(engine, "runTask", task)
            val failed = requireNotNull(repo.find(task.id))
            assertEquals(DownloadStatus.FAILED, failed.status)
            assertEquals(0L, failed.totalBytes)
            assertNull(failed.etag)
            assertFalse(File(root, "downloads/remote-change.part").exists())
            assertFalse(File(root, "downloads/remote-change.nfmeta").exists())
        }
    }

    @Test fun `failed single stream removes its temporary output`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, _, server, root ->
            server.enqueue(MockResponse().setResponseCode(403))
            val task = DownloadTask(id = "failed-stream", url = server.url("/file").toString(),
                fileName = "failed.bin", totalBytes = 4, supportsRanges = false)
            repo.add(task)
            assertTrue(runCatching { invokeSuspend(engine, "runSingleStream", task) }.exceptionOrNull() is IOException)
            assertFalse(File(root, "downloads/failed-stream.part").exists())
            assertNull(repo.find(task.id)?.localPath)
        }
    }

    @Test fun `browser session reaches probe and transfer without being persisted`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, _, server, root ->
            val modified = "Mon, 01 Jan 2024 00:00:00 GMT"
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-0/4")
                .setHeader("Last-Modified", modified).setBody("D"))
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-3/4")
                .setHeader("Last-Modified", modified).setBody("DATA"))
            val url = server.url("/file").toString()
            val task = engine.submit(url, DownloadRequestContext(url, "session=test-only-secret", "Browser/123"))
            invokeSuspend(engine, "runTask", task)
            assertEquals(DownloadStatus.COMPLETED, repo.find(task.id)?.status)
            assertEquals("DATA", File(requireNotNull(repo.find(task.id)?.localPath)).readText())
            repeat(2) {
                val request = server.takeRequest()
                assertEquals("session=test-only-secret", request.getHeader("Cookie"))
                assertEquals("Browser/123", request.getHeader("User-Agent"))
            }
            assertFalse(File(root, "downloads.json").readText().contains("test-only-secret"))
        }
    }

    @Test fun `cancelling a blocked single stream closes the socket and removes output`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, ledger, _, server, root ->
            // Keep the read blocked beyond the 1.5 s assertion, with time left for server teardown.
            server.enqueue(MockResponse().setBody("X".repeat(65536)).throttleBody(1024, 2, TimeUnit.SECONDS))
            val task = DownloadTask(id = "cancel-stream", url = server.url("/file").toString(),
                fileName = "cancel.bin", totalBytes = 65536, supportsRanges = false)
            repo.add(task)
            val transfer = launch(Dispatchers.IO) { invokeSuspend(engine, "runSingleStream", task) }
            try {
                withTimeout(2000) { while (ledger.bytesToday("wifi") == 0L) delay(10) }
                // The next socket read is blocked while the server throttles the response.
                withTimeout(1500) { transfer.cancelAndJoin() }
                assertFalse(File(root, "downloads/cancel-stream.part").exists())
            } finally { transfer.cancel() }
        }
    }

    @Test fun `redirect guard blocks loopback before the target receives a request`() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/private")))
            server.enqueue(MockResponse().setBody("should never be requested"))
            val field = Class.forName("com.dzynova.netfusion.net.LinkProviderKt")
                .getDeclaredField("redirectGuard").apply { isAccessible = true }
            val guard = field.get(null) as Interceptor
            val client = OkHttpClient.Builder().addNetworkInterceptor(guard).build()
            try {
                val failure = runCatching {
                    client.newCall(Request.Builder().url(server.url("/entry")).build()).execute().use { it.body?.string() }
                }.exceptionOrNull()
                assertTrue("Redirect should fail: $failure", failure is IOException)
                assertEquals(1, server.requestCount)
            } finally { closeClient(client) }
        }
    }

    @Test fun `parallel slots run multiple downloads at once`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, _, server, _ ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val payload = if (request.path?.endsWith("/one") == true) "A" else "B"
                    return MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-1023/1024")
                        .setBody(payload.repeat(1024))
                        .throttleBody(128, 100, TimeUnit.MILLISECONDS)
                }
            }
            val first = DownloadTask(id = "parallel-1", url = server.url("/one").toString(),
                fileName = "one.bin", totalBytes = 1024, chunkSize = 1024, totalChunks = 1)
            val second = DownloadTask(id = "parallel-2", url = server.url("/two").toString(),
                fileName = "two.bin", totalBytes = 1024, chunkSize = 1024, totalChunks = 1)
            repo.add(first)
            repo.add(second)
            engine.start()
            engine.enqueue(first.id)
            engine.enqueue(second.id)

            withTimeout(3000) { engine.state.first { it.activeTransfers.size == 2 } }
            val completed = withTimeout(6000) {
                repo.tasks.first { tasks -> tasks.all { it.status == DownloadStatus.COMPLETED } }
            }
            val paths = completed.associate { it.id to File(requireNotNull(it.localPath)) }
            assertEquals("A".repeat(1024), paths.getValue("parallel-1").readText())
            assertEquals("B".repeat(1024), paths.getValue("parallel-2").readText())
        }
    }

    @Test fun `parallel limit defaults to three and persists within bounds`() {
        val context = testContext()
        val settings = SettingsStore(context)
        assertEquals(3, settings.settings.value.parallelDownloads)
        assertFalse(settings.settings.value.adaptiveDownloads)
        settings.setAdaptiveDownloads(true)
        assertTrue(SettingsStore(context).settings.value.adaptiveDownloads)
        for ((input, expected) in listOf(0 to 1, 4 to 4, 12 to 5)) {
            settings.setParallelDownloads(input)
            assertEquals(expected, SettingsStore(context).settings.value.parallelDownloads)
        }
    }

    @Test fun `raising the limit wakes queued files and lowering drains active files`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, settings, server, _ ->
            settings.setParallelDownloads(1)
            engine.start()
            for (index in 1..6) {
                server.enqueue(MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-1023/1024")
                    .setBody("A".repeat(1024)).throttleBody(64, 100, TimeUnit.MILLISECONDS))
                val task = DownloadTask(id = "live-$index", url = server.url("/$index").toString(),
                    fileName = "$index.bin", totalBytes = 1024, chunkSize = 1024, totalChunks = 1)
                repo.add(task)
                engine.enqueue(task.id)
            }
            suspend fun awaitSlots(active: Int, queued: Int) = withTimeout(3000) {
                engine.state.first { it.activeTransfers.size == active && it.queuedCount == queued }
            }
            awaitSlots(1, 5)
            settings.setParallelDownloads(5)
            awaitSlots(5, 1)
            settings.setParallelDownloads(1)
            engine.pause("live-1")
            awaitSlots(4, 1)
            assertNull(withTimeoutOrNull(250) { engine.state.first { it.queuedCount == 0 } })
            withTimeout(8000) {
                repo.tasks.first { tasks -> tasks.count { it.status == DownloadStatus.COMPLETED } == 5 }
            }
            assertEquals(DownloadStatus.PAUSED, repo.find("live-1")?.status)
        }
    }

    @Test fun `parallel slots default to three active downloads`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, _, server, _ ->
            repeat(4) { index ->
                server.enqueue(MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-1023/1024")
                    .setBody(('A' + index).toString().repeat(1024))
                    .throttleBody(128, 100, TimeUnit.MILLISECONDS))
            }
            val tasks = (1..4).map { index ->
                DownloadTask(id = "slot-$index", url = server.url("/slot-$index").toString(),
                    fileName = "slot-$index.bin", totalBytes = 1024, chunkSize = 1024, totalChunks = 1)
            }
            tasks.forEach { repo.add(it) }
            engine.start()
            tasks.forEach { engine.enqueue(it.id) }

            withTimeout(3000) {
                engine.state.first { it.activeTransfers.size == 3 && it.queuedCount == 1 }
            }
            withTimeout(8000) {
                repo.tasks.first { list -> list.all { it.status == DownloadStatus.COMPLETED } }
            }
            assertEquals(4, repo.tasks.value.size)
        }
    }

    @Test fun `adaptive mode ramps up a busy download queue`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, settings, server, _ ->
            settings.setAdaptiveDownloads(true)
            repeat(2) { index ->
                server.enqueue(MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-16383/16384")
                    .setBody("X".repeat(16384)).throttleBody(128, 100, TimeUnit.MILLISECONDS))
                val task = DownloadTask(id = "adaptive-$index", url = server.url("/$index").toString(),
                    fileName = "$index.bin", totalBytes = 16384, chunkSize = 16384, totalChunks = 1)
                repo.add(task)
                engine.enqueue(task.id)
            }
            engine.start()
            withTimeout(3000) {
                engine.state.first { it.activeTransfers.size == 1 && it.queuedCount == 1 }
            }
            withTimeout(9000) { engine.state.first { it.activeTransfers.size == 2 } }
            repeat(2) { engine.pause("adaptive-$it") }
            withTimeout(3000) { engine.state.first { it.activeTransfers.isEmpty() } }
        }
    }

    @Test fun `pausing one parallel task leaves the other running`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, _, server, _ ->
            repeat(2) {
                server.enqueue(MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-1023/1024")
                    .setBody("A".repeat(1024))
                    .throttleBody(128, 100, TimeUnit.MILLISECONDS))
            }
            val first = DownloadTask(id = "pause-a", url = server.url("/a").toString(),
                fileName = "a.bin", totalBytes = 1024, chunkSize = 1024, totalChunks = 1)
            val second = DownloadTask(id = "pause-b", url = server.url("/b").toString(),
                fileName = "b.bin", totalBytes = 1024, chunkSize = 1024, totalChunks = 1)
            repo.add(first)
            repo.add(second)
            engine.start()
            engine.enqueue(first.id)
            engine.enqueue(second.id)

            withTimeout(3000) { engine.state.first { it.activeTransfers.size == 2 } }
            engine.pause(first.id)
            withTimeout(3000) { repo.tasks.first { list -> list.first { it.id == first.id }.status == DownloadStatus.PAUSED } }
            withTimeout(6000) {
                repo.tasks.first { list -> list.first { it.id == second.id }.status == DownloadStatus.COMPLETED }
            }
            assertEquals(DownloadStatus.PAUSED, repo.find(first.id)?.status)
            assertEquals(0, engine.state.value.queuedCount)
        }
    }

    @Test fun `parallel single streams share the global cap`() = runBlocking {
        withEngine(Transport.WIFI) { engine, repo, _, settings, server, _ ->
            settings.setGlobalCap(16L * 1024)
            repeat(2) { server.enqueue(MockResponse().setBody("X".repeat(16 * 1024))) }
            val first = DownloadTask(id = "shared-1", url = server.url("/shared-1").toString(),
                fileName = "shared-1.bin", totalBytes = 16L * 1024, supportsRanges = false)
            val second = DownloadTask(id = "shared-2", url = server.url("/shared-2").toString(),
                fileName = "shared-2.bin", totalBytes = 16L * 1024, supportsRanges = false)
            repo.add(first)
            repo.add(second)
            val started = System.nanoTime()
            val jobOne = launch(Dispatchers.IO) { invokeSuspend(engine, "runSingleStream", first) }
            val jobTwo = launch(Dispatchers.IO) { invokeSuspend(engine, "runSingleStream", second) }
            jobOne.join()
            jobTwo.join()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertEquals(DownloadStatus.COMPLETED, repo.find(first.id)?.status)
            assertEquals(DownloadStatus.COMPLETED, repo.find(second.id)?.status)
            assertTrue("One shared 16 KB/s bucket should pace 32 KB, took ${elapsedMs}ms", elapsedMs >= 700)
        }
    }

    private lateinit var serverClient: OkHttpClient

    private suspend fun withEngine(transport: Transport, block: suspend (DownloadEngine, DownloadRepository,
        TrafficLedger, SettingsStore, MockWebServer, File) -> Unit) {
        val root = kotlin.io.path.createTempDirectory("download-regression").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = OkHttpClient()
        serverClient = client
        try {
            MockWebServer().use { server ->
                server.start()
                val context = testContext(root)
                val repo = DownloadRepository(context)
                val ledger = TrafficLedger(context)
                val settings = SettingsStore(context)
                val engine = DownloadEngine(context, repo, provider(link(transport, client)), ledger, settings, scope)
                block(engine, repo, ledger, settings, server, root)
            }
        } finally { scope.cancel(); closeClient(client); root.deleteRecursively() }
    }

    private fun link(transport: Transport, client: OkHttpClient) = AvailableLink(
        if (transport == Transport.CELLULAR) "cellular" else "wifi", transport.name, transport,
        allocate(Network::class.java), transport == Transport.CELLULAR, true, 0, 0, client)

    private fun provider(link: AvailableLink): LinkProvider {
        val result = allocate(LinkProvider::class.java)
        val flow = MutableStateFlow(mapOf(link.id to link))
        listOf("_links", "links").forEach { name ->
            LinkProvider::class.java.getDeclaredField(name).apply { isAccessible = true; set(result, flow) }
        }
        return result
    }

    private suspend fun invokeSuspend(target: Any, name: String, vararg args: Any?): Any? =
        suspendCoroutineUninterceptedOrReturn { continuation ->
            val method = target.javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }
            try { method.invoke(target, *args, continuation) }
            catch (failure: InvocationTargetException) { throw failure.targetException }
        }

    private fun <T> allocate(type: Class<T>): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return requireNotNull(type.cast(unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type)))
    }

    private fun closeClient(client: OkHttpClient) {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }

    private fun testContext(root: File? = null, traffic: MutableMap<String, Any> = mutableMapOf()): Context {
        val stores = mutableMapOf("netfusion_traffic" to traffic)
        return object : ContextWrapper(null) {
            override fun getFilesDir(): File = requireNotNull(root)
            override fun getExternalFilesDir(type: String?): File? = root
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val values = stores.getOrPut(name) { mutableMapOf() }
                val editor = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
                    arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
                    when (method.name) {
                        "putLong", "putBoolean", "putString", "putInt", "putFloat", "putStringSet" -> {
                            if (args!![1] == null) values.remove(args[0]) else values[args[0] as String] = args[1]
                            proxy
                        }
                        "clear" -> { values.clear(); proxy }
                        "remove" -> { values.remove(args!![0]); proxy }
                        "apply" -> null
                        "commit" -> true
                        else -> null
                    }
                } as SharedPreferences.Editor
                return Proxy.newProxyInstance(SharedPreferences::class.java.classLoader,
                    arrayOf(SharedPreferences::class.java)) { _, method, args ->
                    when (method.name) {
                        "edit" -> editor
                        "getAll" -> values.toMap()
                        "contains" -> values.containsKey(args!![0])
                        "getLong", "getBoolean", "getString", "getInt", "getFloat", "getStringSet" -> values[args!![0]] ?: args[1]
                        else -> null
                    }
                } as SharedPreferences
            }
        }
    }
}
