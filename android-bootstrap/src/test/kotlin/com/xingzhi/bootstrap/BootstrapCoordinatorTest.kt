package com.xingzhi.bootstrap

import com.xingzhi.license.License
import com.xingzhi.license.LicenseException
import com.xingzhi.remoteconfig.ConfigDecoder
import com.xingzhi.remoteconfig.ConfigSnapshot
import com.xingzhi.remoteconfig.ConfigSource
import com.xingzhi.remoteconfig.ConfigStore
import com.xingzhi.remoteconfig.ConfigValidator
import com.xingzhi.remoteconfig.MonotonicLongRevisionPolicy
import com.xingzhi.remoteconfig.RemoteConfigClient
import com.xingzhi.remoteconfig.RemoteConfigException
import com.xingzhi.trustedtime.TrustedTime
import com.xingzhi.trustedtime.TrustedTimeProvider
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail

class BootstrapCoordinatorTest {
    private val applied = mutableListOf<SampleConfig>()

    @Test
    fun `uses refreshed config when valid`(): Unit = runBlocking {
        val store = MemoryConfigStore()
        val source = FakeConfigSource(signed("remote"))
        val result = coordinator(source, store).bootstrap("device")

        assertTrue(result.refreshed)
        assertEquals("device", result.config.license?.sn)
        assertEquals(listOf(result.config), applied)
    }

    @Test
    fun `retains validated local config when refresh fails`(): Unit = runBlocking {
        val local = signed("local")
        val store = MemoryConfigStore(local)
        val source = FakeConfigSource(error = IllegalStateException("offline"))

        val result = coordinator(source, store).bootstrap("device")

        assertFalse(result.refreshed)
        assertEquals(local, store.snapshot)
        assertEquals(1, applied.size)
    }

    @Test
    fun `refreshNow does not fall back when fetch fails`(): Unit = runBlocking {
        val local = signed("local")
        val store = MemoryConfigStore(local)
        val source = FakeConfigSource(error = IllegalStateException("offline"))

        try {
            coordinator(source, store).refreshNow("device")
            fail("refreshNow should fail closed")
        } catch (error: Throwable) {
            assertTrue(error is RemoteConfigException)
        }
        assertEquals(local, store.snapshot)
        assertTrue(applied.isEmpty())
    }

    @Test
    fun `expired refreshed license is stored and not applied`(): Unit = runBlocking {
        val local = ConfigSnapshot("local-permanent".toByteArray(), "sig".toByteArray())
        val remote = ConfigSnapshot("remote-expired".toByteArray(), "sig".toByteArray())
        val store = MemoryConfigStore(local)
        val decoder = ConfigDecoder<SampleConfig> { bytes ->
            when (bytes.decodeToString()) {
                "local-permanent" -> SampleConfig(license = License.Permanent("device"))
                "remote-expired" -> SampleConfig(
                    revision = 2L,
                    license = License.Temporary("device", LocalDate.parse("2020-01-01")),
                )
                else -> error(bytes.decodeToString())
            }
        }
        val clock = FakeTrustedTime().also { it.succeedAt(1_777_766_400_000L) }

        try {
            coordinator(FakeConfigSource(remote), store, clock, decoder).bootstrap("device")
            fail("expired refreshed license must fail closed")
        } catch (error: LicenseException.Expired) {
            assertEquals(LocalDate.parse("2020-01-01"), error.expiresOn)
        }
        assertEquals(remote, store.snapshot)
        assertTrue(applied.isEmpty())
    }

    @Test
    fun `fails closed when unprovisioned`(): Unit = runBlocking {
        try {
            coordinator(
                FakeConfigSource(error = RemoteConfigException.NotFound()),
                MemoryConfigStore(),
            ).bootstrap("device")
            fail("unprovisioned device must fail closed")
        } catch (_: RemoteConfigException.NotFound) {
        }
        assertTrue(applied.isEmpty())
    }

    @Test
    fun `local first applies a licensed snapshot once when refresh fails`(): Unit = runBlocking {
        val local = signed("local")
        val store = MemoryConfigStore(local)
        val trace = mutableListOf<String>()
        val source = FakeConfigSource(error = IllegalStateException("offline"))
        source.beforeFetch = { trace += "refresh" }
        var cleared = false

        val result = coordinator(
            source,
            store,
            onApply = { trace += "apply:${it.revision}" },
        ).bootstrapLocalFirst("device") { cleared = true }

        assertFalse(result.refreshed)
        assertEquals(local, store.snapshot)
        assertEquals(listOf("apply:1", "refresh"), trace)
        assertEquals(1, store.loads)
        assertFalse(cleared)
    }

    @Test
    fun `local first applies the committed refresh after the early snapshot`(): Unit = runBlocking {
        val local = signed("local")
        val remote = signed("remote")
        val store = MemoryConfigStore(local)
        val trace = mutableListOf<String>()
        val source = FakeConfigSource(remote)
        source.beforeFetch = { trace += "refresh" }
        val decoder = ConfigDecoder<SampleConfig> { bytes ->
            when (bytes.decodeToString()) {
                "local" -> SampleConfig(revision = 1L, license = License.Permanent("device"))
                "remote" -> SampleConfig(revision = 2L, license = License.Permanent("device"))
                else -> error(bytes.decodeToString())
            }
        }
        var cleared = false

        val result = coordinator(
            source,
            store,
            decoder = decoder,
            onApply = { trace += "apply:${it.revision}" },
        ).bootstrapLocalFirst("device") { cleared = true }

        assertTrue(result.refreshed)
        assertEquals(2L, result.config.revision)
        assertEquals(remote, store.snapshot)
        assertEquals(listOf("apply:1", "refresh", "apply:2"), trace)
        assertFalse(cleared)
    }

    @Test
    fun `local first applies a passing refresh that matches the local snapshot`(): Unit = runBlocking {
        val snapshot = signed("same")
        val store = MemoryConfigStore(snapshot)
        var cleared = false

        val result = coordinator(FakeConfigSource(snapshot), store)
            .bootstrapLocalFirst("device") { cleared = true }

        assertTrue(result.refreshed)
        assertEquals(2, applied.size)
        assertEquals(snapshot, store.snapshot)
        assertFalse(cleared)
    }

    @Test
    fun `local first still refreshes when the local license fails`(): Unit = runBlocking {
        val local = signed("local")
        val remote = signed("remote")
        val store = MemoryConfigStore(local)
        val trace = mutableListOf<String>()
        val source = FakeConfigSource(remote)
        source.beforeFetch = { trace += "refresh" }
        val decoder = ConfigDecoder<SampleConfig> { bytes ->
            when (bytes.decodeToString()) {
                "local" -> SampleConfig(
                    revision = 1L,
                    license = License.Temporary("device", LocalDate.parse("2020-01-01")),
                )
                "remote" -> SampleConfig(revision = 2L, license = License.Permanent("device"))
                else -> error(bytes.decodeToString())
            }
        }
        var cleared = false

        val result = coordinator(
            source,
            store,
            decoder = decoder,
            onApply = { trace += "apply:${it.revision}" },
        ).bootstrapLocalFirst("device") { cleared = true }

        assertTrue(result.refreshed)
        assertEquals(License.Permanent("device"), result.config.license)
        assertEquals(listOf("refresh", "apply:2"), trace)
        assertEquals(remote, store.snapshot)
        assertTrue(cleared)
    }

    @Test
    fun `local license failure is thrown when refresh also fails`(): Unit = runBlocking {
        val store = MemoryConfigStore(signed("local"))
        val source = FakeConfigSource(error = IllegalStateException("offline"))
        var fetched = false
        source.beforeFetch = { fetched = true }
        var cleared = false
        val decoder = ConfigDecoder<SampleConfig> {
            SampleConfig(license = License.Temporary("device", LocalDate.parse("2020-01-01")))
        }

        try {
            coordinator(source, store, decoder = decoder)
                .bootstrapLocalFirst("device") { cleared = true }
            fail("expired local license must fail closed when refresh fails")
        } catch (error: LicenseException.Expired) {
            assertEquals(LocalDate.parse("2020-01-01"), error.expiresOn)
        }
        assertTrue(fetched)
        assertTrue(cleared)
        assertTrue(applied.isEmpty())
    }

    @Test
    fun `revoked refresh clears the early publish and throws the license error`(): Unit = runBlocking {
        val local = signed("local")
        val remote = signed("remote")
        val store = MemoryConfigStore(local)
        var visible: SampleConfig? = null
        val decoder = ConfigDecoder<SampleConfig> { bytes ->
            when (bytes.decodeToString()) {
                "local" -> SampleConfig(revision = 1L, license = License.Permanent("device"))
                "remote" -> SampleConfig(
                    revision = 2L,
                    license = License.Temporary("device", LocalDate.parse("2020-01-01")),
                )
                else -> error(bytes.decodeToString())
            }
        }

        try {
            coordinator(
                FakeConfigSource(remote),
                store,
                decoder = decoder,
                onApply = { visible = it },
            ).bootstrapLocalFirst("device") { visible = null }
            fail("authoritative license rejection must fail closed")
        } catch (error: LicenseException.Expired) {
            assertEquals(LocalDate.parse("2020-01-01"), error.expiresOn)
        }
        assertEquals(null, visible)
        assertEquals(remote, store.snapshot)
        assertEquals(listOf(SampleConfig(revision = 1L, license = License.Permanent("device"))), applied)
    }

    @Test
    fun `unlicensed refresh clears memory even when nothing was applied`(): Unit = runBlocking {
        val remote = signed("remote")
        val store = MemoryConfigStore()
        var cleared = false
        val decoder = ConfigDecoder<SampleConfig> {
            SampleConfig(
                revision = 2L,
                license = License.Temporary("device", LocalDate.parse("2020-01-01")),
            )
        }

        try {
            coordinator(FakeConfigSource(remote), store, decoder = decoder)
                .bootstrapLocalFirst("device") { cleared = true }
            fail("signed expiry must fail closed")
        } catch (error: LicenseException.Expired) {
            assertEquals(LocalDate.parse("2020-01-01"), error.expiresOn)
        }
        assertTrue(cleared)
        assertEquals(remote, store.snapshot)
        assertTrue(applied.isEmpty())
    }

    @Test
    fun `cancellation during refresh keeps the licensed local snapshot`(): Unit = runBlocking {
        val local = signed("local")
        val store = MemoryConfigStore(local)
        val started = CompletableDeferred<Unit>()
        val source = FakeConfigSource()
        source.beforeFetch = {
            started.complete(Unit)
            awaitCancellation()
        }
        var cleared = false
        var outcome = "not-finished"
        val job = launch {
            try {
                coordinator(source, store).bootstrapLocalFirst("device") { cleared = true }
                outcome = "success"
            } catch (error: CancellationException) {
                outcome = "cancelled"
                throw error
            } catch (error: Throwable) {
                outcome = "error:${error::class.simpleName}"
                throw error
            }
        }

        withTimeout(5_000) { started.await() }
        job.cancel()
        job.join()

        assertEquals("cancelled", outcome)
        assertFalse(cleared)
        assertEquals(local, store.snapshot)
        assertEquals(1, applied.size)
    }

    @Test
    fun `cancelling verification after commit clears the old license`(): Unit = runBlocking {
        val local = signed("local")
        val remote = signed("remote")
        val store = MemoryConfigStore(local)
        val started = CompletableDeferred<Unit>()
        val policy = ConfigValidator<SampleConfig> { snapshot, _ ->
            if (snapshot == remote) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        var visible: SampleConfig? = null
        val job = launch {
            coordinator(
                FakeConfigSource(remote), store,
                decoder = ConfigDecoder { bytes ->
                    SampleConfig(revision = if (bytes.contentEquals(remote.content)) 2L else 1L)
                },
                licensePolicy = policy,
                onApply = { visible = it },
            ).bootstrapLocalFirst("device") { visible = null }
        }
        withTimeout(5_000) { started.await() }
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(remote, store.snapshot)
        assertEquals(null, visible)
    }

    @Test
    fun `cancellation during load does not refresh or clear`(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val store = MemoryConfigStore()
        store.beforeLoad = {
            started.complete(Unit)
            awaitCancellation()
        }
        val source = FakeConfigSource(signed("remote"))
        var fetched = false
        source.beforeFetch = { fetched = true }
        var cleared = false
        var outcome = "not-finished"
        val job = launch {
            try {
                coordinator(source, store).bootstrapLocalFirst("device") { cleared = true }
                outcome = "success"
            } catch (error: CancellationException) {
                outcome = "cancelled"
                throw error
            }
        }

        withTimeout(5_000) { started.await() }
        job.cancel()
        job.join()

        assertEquals("cancelled", outcome)
        assertFalse(fetched)
        assertFalse(cleared)
        assertTrue(applied.isEmpty())
        assertEquals(1, store.loads)
    }

    @Test
    fun `cancellation racing a persisted rejection still clears and throws the license error`(): Unit =
        runBlocking {
            val local = signed("local")
            val remote = signed("remote")
            val store = MemoryConfigStore(local)
            var visible: SampleConfig? = null
            var cleared = false
            val decoder = ConfigDecoder<SampleConfig> { bytes ->
                when (bytes.decodeToString()) {
                    "local" -> SampleConfig(revision = 1L, license = License.Permanent("device"))
                    "remote" -> SampleConfig(
                        revision = 2L,
                        license = License.Temporary("device", LocalDate.parse("2020-01-01")),
                    )
                    else -> error(bytes.decodeToString())
                }
            }
            var error: Throwable? = null
            supervisorScope {
                lateinit var job: Job
                val policy = ConfigValidator<SampleConfig> { _, config ->
                    if (config.revision == 2L) {
                        job.cancel()
                        throw LicenseException.Expired(LocalDate.parse("2020-01-01"))
                    }
                }
                job = launch {
                    try {
                        coordinator(
                            FakeConfigSource(remote),
                            store,
                            decoder = decoder,
                            licensePolicy = policy,
                            onApply = { visible = it },
                        ).bootstrapLocalFirst("device") {
                            yield()
                            visible = null
                            cleared = true
                        }
                    } catch (thrown: Throwable) {
                        error = thrown
                    }
                }
                job.join()
            }

            assertTrue(error is LicenseException.Expired)
            assertEquals(LocalDate.parse("2020-01-01"), (error as LicenseException.Expired).expiresOn)
            assertTrue(cleared)
            assertEquals(null, visible)
            assertEquals(remote, store.snapshot)
        }

    @Test
    fun `permanent license skips trusted time`(): Unit = runBlocking {
        val clock = FakeTrustedTime()
        coordinator(
            source = FakeConfigSource(signed("permanent")),
            store = MemoryConfigStore(),
            clock = clock,
            decoder = ConfigDecoder { SampleConfig(license = License.Permanent("device")) },
        ).bootstrap("device")

        assertEquals(0, clock.calls)
        assertEquals(1, applied.size)
    }

    private fun coordinator(
        source: FakeConfigSource,
        store: MemoryConfigStore,
        clock: FakeTrustedTime = FakeTrustedTime().also { it.succeedAt(1_777_766_400_000L) },
        decoder: ConfigDecoder<SampleConfig> = ConfigDecoder {
            SampleConfig(license = License.Permanent("device"))
        },
        validator: ConfigValidator<SampleConfig> = ConfigValidator { _, _ -> },
        licensePolicy: ConfigValidator<SampleConfig> = BoundLicensePolicy(
            trustedTime = clock,
            serialNumber = { "device" },
            licenseOf = { it.license },
        ),
        onApply: suspend (SampleConfig) -> Unit = {},
    ): BootstrapCoordinator<SampleConfig> {
        val client = RemoteConfigClient(
            source = source,
            store = store,
            decoder = decoder,
            validator = validator,
            revisionPolicy = MonotonicLongRevisionPolicy(SampleConfig::revision),
        )
        return BootstrapCoordinator(
            client = client,
            licensePolicy = licensePolicy,
            applyConfig = { config ->
                applied += config
                onApply(config)
            },
            revisionOf = SampleConfig::revision,
        )
    }

    private fun signed(label: String): ConfigSnapshot =
        ConfigSnapshot(label.toByteArray(), "sig".toByteArray())

    private class MemoryConfigStore(
        var snapshot: ConfigSnapshot? = null,
    ) : ConfigStore {
        var loads = 0
        var beforeLoad: suspend () -> Unit = {}
        override suspend fun load(): ConfigSnapshot? {
            loads += 1
            beforeLoad()
            return snapshot
        }
        override suspend fun save(snapshot: ConfigSnapshot) {
            this.snapshot = snapshot
        }
    }

    private class FakeConfigSource(
        var snapshot: ConfigSnapshot? = null,
        var error: Throwable? = null,
    ) : ConfigSource {
        var beforeFetch: suspend () -> Unit = {}
        override suspend fun fetch(key: String): ConfigSnapshot {
            beforeFetch()
            error?.let { throw it }
            return snapshot ?: error("No remote configuration for $key")
        }
    }

    private class FakeTrustedTime(
        var time: Result<TrustedTime> = Result.failure(IllegalStateException("offline")),
    ) : TrustedTimeProvider {
        var calls = 0
        override suspend fun now(): Result<TrustedTime> {
            calls += 1
            return time
        }
        override suspend fun refresh(): Result<TrustedTime> = now()
        fun succeedAt(epochMilli: Long) {
            time = Result.success(TrustedTime(Instant.ofEpochMilli(epochMilli)))
        }
    }
}

internal data class SampleConfig(
    val revision: Long = 1L,
    val license: License? = null,
)
