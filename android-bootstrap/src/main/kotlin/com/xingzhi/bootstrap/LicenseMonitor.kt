package com.xingzhi.bootstrap

import com.xingzhi.license.License
import com.xingzhi.license.LicenseException
import com.xingzhi.license.LicenseVerifier
import com.xingzhi.trustedtime.TrustedTimeProvider
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.datetime.LocalDate

/**
 * Re-checks [licenses] until cancelled or the upstream license changes.
 *
 * A null license is [LicenseException.MissingLicense]. Absence of a published config is not
 * represented here; callers keep that state outside this flow. Permanent licenses never read
 * [trustedTime]. Temporary licenses are valid through the inclusive UTC expiry date and become
 * invalid at the next UTC midnight. [LicenseException.TimeNotTrusted] retries after [retryDelay].
 * Other verdicts are emitted once and then suspend until the license changes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun monitorLicense(
    licenses: Flow<License?>,
    serialNumber: String,
    trustedTime: TrustedTimeProvider,
    verifier: LicenseVerifier = LicenseVerifier(),
    retryDelay: Duration = Duration.ofMinutes(1),
): Flow<Result<Unit>> = licenses.flatMapLatest { license ->
    flow {
        while (true) {
            val evaluation = evaluateLicense(license, serialNumber, trustedTime, verifier)
            emit(evaluation.result)

            when {
                evaluation.nextCheck != null -> {
                    val waitMillis = Duration.between(
                        requireNotNull(evaluation.trustedNow),
                        evaluation.nextCheck,
                    ).toMillis().coerceAtLeast(1_000L)
                    delay(waitMillis)
                }
                evaluation.retry -> delay(retryDelay.toMillis())
                else -> awaitCancellation()
            }
        }
    }
}

private suspend fun evaluateLicense(
    license: License?,
    serialNumber: String,
    trustedTime: TrustedTimeProvider,
    verifier: LicenseVerifier,
): LicenseEvaluation {
    if (license == null) {
        return LicenseEvaluation(Result.failure(LicenseException.MissingLicense))
    }

    var trustedNow: Instant? = null
    val result = verifier.verifyBoundLicense(
        license = license,
        actualSerialNumber = serialNumber,
        trustedUtcDate = {
            val trusted = trustedTime.now().getOrThrow()
            trustedNow = trusted.instant
            trusted.instant.toUtcDate()
        },
    )
    if (result.exceptionOrNull() is LicenseException.TimeNotTrusted) {
        return LicenseEvaluation(result, retry = true)
    }
    val nextCheck = if (result.isSuccess && license is License.Temporary) {
        java.time.LocalDate.parse(license.expire.toString())
            .plusDays(1)
            .atStartOfDay(ZoneOffset.UTC)
            .toInstant()
    } else {
        null
    }
    return LicenseEvaluation(result, trustedNow = trustedNow, nextCheck = nextCheck)
}

private fun Instant.toUtcDate(): LocalDate {
    val javaDate = atZone(ZoneOffset.UTC).toLocalDate()
    return LocalDate.parse(javaDate.toString())
}

private data class LicenseEvaluation(
    val result: Result<Unit>,
    val trustedNow: Instant? = null,
    val nextCheck: Instant? = null,
    val retry: Boolean = false,
)
