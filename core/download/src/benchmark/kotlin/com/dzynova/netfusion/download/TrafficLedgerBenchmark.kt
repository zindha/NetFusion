package com.dzynova.netfusion.download

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.dzynova.netfusion.net.TrafficLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy

/**
 * JVM-only probes for per-link traffic accounting. These run on the desktop JVM
 * and are NOT representative of on-device Android throughput.
 */
class TrafficLedgerBenchmark {

    /** In-memory preferences so the ledger constructs without an Android device. */
    private fun testContext(): Context {
        val stores = mutableMapOf<String, MutableMap<String, Any>>()
        return object : ContextWrapper(null) {
            override fun getFilesDir(): File =
                File(System.getProperty("java.io.tmpdir"), "ledger-benchmark")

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

    private fun measure(label: String, floorOpsPerSecond: Long, block: () -> Unit): Long {
        repeat(2_000) { block() }
        val runs = 50_000
        val start = System.nanoTime()
        repeat(runs) { block() }
        val elapsedNanos = System.nanoTime() - start
        val opsPerSecond = runs * 1_000_000_000L / elapsedNanos.coerceAtLeast(1)
        println("TrafficLedgerBenchmark $label: $opsPerSecond ops/s")
        assert(opsPerSecond >= floorOpsPerSecond) {
            "$label regressed: $opsPerSecond ops/s is below the $floorOpsPerSecond floor."
        }
        return opsPerSecond
    }

    @Test fun `charging and sampling stay fast`() {
        val ledger = TrafficLedger(testContext()) { 100L }
        measure("tryCharge", 100_000) {
            ledger.tryCharge("wifi", 1_000, null)
        }
        measure("sample", 100_000) {
            ledger.sample(1_000)
        }
    }

    @Test fun `rates since a sample stay fast`() {
        val ledger = TrafficLedger(testContext()) { 100L }
        ledger.add("wifi", 1_000)
        val before = ledger.sample(0)
        measure("ratesSince", 100_000) {
            before.ratesSince(ledger.sample(1_000))
        }
    }

    @Test fun `charging and sampling keep consistent totals`() {
        val ledger = TrafficLedger(testContext()) { 100L }
        assertTrue(ledger.tryCharge("wifi", 100, null))
        assertTrue(ledger.tryCharge("cellular", 50, 1_000))
        assertFalse(ledger.tryCharge("cellular", 9_000, 1_000))
        val sample = ledger.sample(2000)
        assertEquals(100L, sample.ratesSince(null)["wifi"]?.bytesToday)
        assertEquals(50L, sample.ratesSince(null)["cellular"]?.bytesToday)
    }
}
