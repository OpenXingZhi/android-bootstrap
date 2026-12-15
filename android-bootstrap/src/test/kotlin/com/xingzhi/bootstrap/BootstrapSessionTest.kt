package com.xingzhi.bootstrap

import com.xingzhi.license.License
import com.xingzhi.license.LicenseException
import com.xingzhi.trustedtime.TrustedTime
import com.xingzhi.trustedtime.TrustedTimeProvider
import java.io.IOException
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BootstrapSessionTest {
    private val serial = MutableStateFlow(Result.success("A"))
    private val config = MutableStateFlow<License?>(null)
    private val clock = object : TrustedTimeProvider {
        override suspend fun now(): Result<TrustedTime> = error("permanent license read the clock")
        override suspend fun refresh() = now()
    }

    private fun TestScope.session(bootstrap: suspend (String) -> Unit) = BootstrapSession(
        scope = backgroundScope,
        serialNumbers = { serial },
        config = config,
        licenseOf = { it },
        trustedTime = clock,
        bootstrap = bootstrap,
        storedRevision = { 5L },
        reuseFor = 1.minutes,
    )

    @Test
    fun `eager check opens before refresh and closes on a trusted rejection`() = runTest {
        val remote = CompletableDeferred<Unit>()
        val session = session {
            config.value = License.Permanent(it)
            remote.await()
            config.value = null
            throw LicenseException.MissingLicense
        }
        runCurrent()
        assertEquals(BootstrapState.Valid, session.state.value)
        remote.complete(Unit)
        runCurrent()
        assertEquals(BootstrapState.Failed(LicenseException.MissingLicense, "A", 5L), session.state.value)
    }

    @Test
    fun `worker coalesces with startup and never borrows a result from a different serial`() = runTest {
        val requests = mutableListOf<String>()
        val session = session { requests += it; config.value = License.Permanent(it) }
        val worker = async { session.refresh("A") }
        runCurrent()
        assertTrue(worker.await().isSuccess)
        assertEquals(listOf("A"), requests)
        serial.value = Result.success("B")
        runCurrent()
        assertEquals(listOf("A", "B"), requests)
        assertEquals(BootstrapState.Valid, session.state.value)
    }

    @Test
    fun `a cleared snapshot cannot reuse an earlier success`() = runTest {
        var calls = 0
        val session = session {
            calls++
            config.value = License.Permanent(it)
        }
        runCurrent()
        config.value = null
        runCurrent()
        assertEquals(BootstrapState.Checking, session.state.value)
        session.refresh("A")
        runCurrent()
        assertEquals(2, calls)
        assertEquals(BootstrapState.Valid, session.state.value)
    }

    @Test
    fun `an explicit retry bypasses the automatic refresh window and ignores repeated taps`() = runTest {
        var calls = 0
        val session = session {
            if (++calls == 1) throw IOException("offline")
            config.value = License.Permanent(it)
        }
        runCurrent()
        assertTrue(session.state.value is BootstrapState.Failed)
        session.retry()
        session.retry()
        assertEquals(BootstrapState.Checking, session.state.value)
        runCurrent()
        assertEquals(BootstrapState.Valid, session.state.value)
        assertEquals(2, calls)
    }
}
