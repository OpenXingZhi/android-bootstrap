package com.xingzhi.bootstrap

import com.xingzhi.license.License
import com.xingzhi.license.findLicenseException
import com.xingzhi.trustedtime.TrustedTimeProvider
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One eagerly started check per application scope. [serialNumbers] requests a new device
 * response only on retry after a serial failure. [bootstrap] must publish or clear [config]
 * before returning. All refreshes, including scheduled ones, go through [refresh].
 */
class BootstrapSession<T : Any>(
    scope: CoroutineScope,
    private val serialNumbers: (retry: Boolean) -> Flow<Result<String>>,
    private val config: StateFlow<T?>,
    private val licenseOf: (T) -> License?,
    private val trustedTime: TrustedTimeProvider,
    private val bootstrap: suspend (String) -> Unit,
    private val storedRevision: () -> Long?,
    private val reuseFor: Duration = Duration.ZERO,
) {
    private val retries = Channel<BootstrapState.Failed?>(Channel.CONFLATED)
    private val current = MutableStateFlow<BootstrapState>(BootstrapState.Checking)
    private val mutex = Mutex()
    private val lastRefresh = MutableStateFlow<Refresh?>(null)
    val state = current.asStateFlow()

    init {
        scope.launch {
            retries.receiveAsFlow().onStart { emit(null) }.collectLatest { retry ->
                try {
                    serialNumbers(retry != null && retry.serialNumber == null)
                        .distinctUntilChanged().collectLatest reading@{ result ->
                            val serial = result.getOrElse {
                                current.value = failure(it, null)
                                return@reading
                            }
                            current.value = BootstrapState.Checking
                            observe(serial, retry?.serialNumber == serial)
                        }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    current.value = failure(error, null)
                }
            }
        }
    }

    fun retry() {
        val failed = current.value as? BootstrapState.Failed ?: return
        if (current.compareAndSet(failed, BootstrapState.Checking)) retries.trySend(failed)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun observe(serial: String, retry: Boolean) = coroutineScope {
        // A manual check must not replay the config which just failed. On startup a valid
        // local config can open the gate while the network request is still running.
        if (retry) refresh(serial, force = true) else launch { refresh(serial) }
        config.flatMapLatest { value ->
            if (value == null) flowOf(null)
            else monitorLicense(flowOf(licenseOf(value)), serial, trustedTime)
        }.combine(lastRefresh) { license, last ->
            license?.fold(
                onSuccess = { BootstrapState.Valid },
                onFailure = { failure(it, serial) },
            ) ?: last?.failure?.takeIf { it.serialNumber == serial } ?: BootstrapState.Checking
        }.collect { current.value = it }
    }

    /** Coalesce automatic refreshes for this device. A manual request always checks again. */
    suspend fun refresh(serial: String, force: Boolean = false): Result<Unit> = mutex.withLock {
        val last = lastRefresh.value
        if (!force && last?.serial == serial && last.completed.elapsedNow() < reuseFor) {
            // A cancelled refresh may have cleared the previously accepted snapshot.
            if (last.failure != null || config.value?.let(licenseOf)?.sn == serial) {
                return@withLock last.result
            }
        }
        val failed = try {
            bootstrap(serial)
            null
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            failure(error.findLicenseException() ?: error, serial)
        }
        val refresh = Refresh(serial, failed)
        lastRefresh.value = refresh
        refresh.result
    }

    private fun failure(error: Throwable, serial: String?): BootstrapState.Failed {
        val revision = try {
            storedRevision()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null // A diagnostic read must never hide the original check failure.
        }
        return BootstrapState.Failed(error, serial, revision)
    }

    private class Refresh(val serial: String, val failure: BootstrapState.Failed?) {
        val completed = TimeSource.Monotonic.markNow()
        val result = failure?.let { Result.failure<Unit>(it.error) } ?: Result.success(Unit)
    }
}
