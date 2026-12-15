@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.xingzhi.bootstrap

import com.xingzhi.license.License
import com.xingzhi.license.LicenseException
import com.xingzhi.trustedtime.TrustedTime
import com.xingzhi.trustedtime.TrustedTimeProvider
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LicenseMonitorTest {
    @Test
    fun `temporary license becomes invalid at first UTC instant after expiry`() = runTest {
        val licenses = MutableStateFlow<License?>(
            License.Temporary("device", LocalDate(2026, 8, 13)),
        )
        val trustedTime = FakeTrustedTime(Instant.parse("2026-08-13T23:59:59Z"))
        val results = async {
            monitorLicense(
                licenses = licenses,
                serialNumber = "device",
                trustedTime = trustedTime,
            ).take(2).toList()
        }

        runCurrent()
        trustedTime.instant = Instant.parse("2026-08-14T00:00:00Z")
        advanceTimeBy(1_000)
        runCurrent()

        val values = results.await()
        assertTrue(values[0].isSuccess)
        assertTrue(values[1].exceptionOrNull() is LicenseException.Expired)
    }

    @Test
    fun `permanent license does not require trusted time`() = runTest {
        val trustedTime = FakeTrustedTime(Instant.EPOCH, fail = true)

        val result = monitorLicense(
            licenses = MutableStateFlow(License.Permanent("device")),
            serialNumber = "device",
            trustedTime = trustedTime,
        ).take(1).toList().single()

        assertTrue(result.isSuccess)
        assertEquals(0, trustedTime.calls)
    }

    @Test
    fun `permanent license rejects a different serial without trusted time`() = runTest {
        val trustedTime = FakeTrustedTime(Instant.EPOCH, fail = true)

        val result = monitorLicense(
            licenses = MutableStateFlow(License.Permanent("other")),
            serialNumber = "device",
            trustedTime = trustedTime,
        ).take(1).toList().single()

        assertTrue(result.exceptionOrNull() is LicenseException.SerialNumberMismatch)
        assertEquals(0, trustedTime.calls)
    }

    @Test
    fun `null license is MissingLicense`() = runTest {
        val result = monitorLicense(
            licenses = MutableStateFlow(null),
            serialNumber = "device",
            trustedTime = FakeTrustedTime(Instant.EPOCH),
        ).take(1).toList().single()

        assertEquals(LicenseException.MissingLicense, result.exceptionOrNull())
    }

    @Test
    fun `a new license restarts evaluation`() = runTest {
        val licenses = MutableStateFlow<License?>(null)
        val results = async {
            monitorLicense(
                licenses = licenses,
                serialNumber = "device",
                trustedTime = FakeTrustedTime(Instant.EPOCH),
            ).take(2).toList()
        }

        runCurrent()
        licenses.value = License.Permanent("device")
        runCurrent()

        val values = results.await()
        assertEquals(LicenseException.MissingLicense, values[0].exceptionOrNull())
        assertTrue(values[1].isSuccess)
    }

    @Test
    fun `temporary license retries trusted time failure`() = runTest {
        val trustedTime = FakeTrustedTime(Instant.EPOCH, fail = true)
        val results = async {
            monitorLicense(
                licenses = MutableStateFlow(
                    License.Temporary("device", LocalDate(2026, 8, 13)),
                ),
                serialNumber = "device",
                trustedTime = trustedTime,
                retryDelay = Duration.ofMinutes(1),
            ).take(2).toList()
        }

        runCurrent()
        advanceTimeBy(Duration.ofMinutes(1).toMillis())
        runCurrent()

        val values = results.await()
        assertTrue(values[0].exceptionOrNull() is LicenseException.TimeNotTrusted)
        assertTrue(values[1].exceptionOrNull() is LicenseException.TimeNotTrusted)
        assertTrue(trustedTime.calls >= 2)
    }

    private class FakeTrustedTime(
        var instant: Instant,
        private val fail: Boolean = false,
    ) : TrustedTimeProvider {
        var calls = 0
        override suspend fun now(): Result<TrustedTime> {
            calls++
            return if (fail) Result.failure(IllegalStateException("offline"))
            else Result.success(TrustedTime(instant))
        }

        override suspend fun refresh(): Result<TrustedTime> = now()
    }
}
