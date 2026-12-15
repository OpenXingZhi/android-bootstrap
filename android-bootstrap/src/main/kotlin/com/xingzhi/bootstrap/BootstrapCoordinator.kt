package com.xingzhi.bootstrap

import com.xingzhi.license.findLicenseException
import com.xingzhi.remoteconfig.ConfigValidator
import com.xingzhi.remoteconfig.RemoteConfigClient
import com.xingzhi.remoteconfig.RemoteConfigException
import com.xingzhi.remoteconfig.StoredConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class BootstrapResult<T>(
    @JvmField val config: T,
    @JvmField val refreshed: Boolean,
)

/**
 * Loads last-known-good config and attempts a signed refresh.
 *
 * Cryptographic, schema, and revision validity decide whether a refresh is authoritative.
 * [licensePolicy] then gates startup and preference application. A trusted signed
 * revocation or expiry is never replaced by an older local license.
 *
 * [bootstrap] chooses a snapshot and only then applies it. [bootstrapLocalFirst] may
 * publish a licensed local snapshot before that refresh.
 */
class BootstrapCoordinator<T>(
    private val client: RemoteConfigClient<T>,
    private val licensePolicy: ConfigValidator<T>,
    private val applyConfig: suspend (T) -> Unit,
    private val revisionOf: (T) -> Long,
) {
    suspend fun bootstrap(serialNumber: String): BootstrapResult<T> = withContext(Dispatchers.IO) {
        val local = client.load()
        val localConfig = local.getOrNull()
        val refreshed = client.refresh(serialNumber)
        val chosen: StoredConfig<T> = when {
            refreshed.isSuccess -> refreshed.getOrThrow()
            localConfig != null -> localConfig
            else -> throw unwrap(refreshed.exceptionOrNull() ?: local.exceptionOrNull())
        }

        licensePolicy.validate(chosen.snapshot, chosen.value)
        applyConfig(chosen.value)
        BootstrapResult(
            config = chosen.value,
            refreshed = refreshed.isSuccess,
        )
    }

    /**
     * Fetches and applies a signed snapshot without falling back to local on failure.
     * [BootstrapResult.refreshed] is true when the committed revision changed.
     */
    suspend fun refreshNow(serialNumber: String): BootstrapResult<T> = withContext(Dispatchers.IO) {
        val localRevision = client.load().getOrNull()?.value?.let(revisionOf)
        val stored = client.refresh(serialNumber).getOrThrow()
        licensePolicy.validate(stored.snapshot, stored.value)
        applyConfig(stored.value)
        BootstrapResult(
            config = stored.value,
            refreshed = localRevision != revisionOf(stored.value),
        )
    }

    /**
     * Applies a licensed local snapshot, then always attempts [client.refresh].
     *
     * Configure [client] so [RemoteConfigClient.load] and [RemoteConfigClient.refresh] only
     * perform offline signature and structure checks. [licensePolicy] is the license gate.
     * This method calls [RemoteConfigClient.load] once, then [RemoteConfigClient.refresh].
     *
     * A signed local snapshot that passes [licensePolicy] is applied before the refresh.
     * If refresh fails, that snapshot stays in effect and is not applied again. A local
     * license failure clears stale memory and still refreshes. If refresh fails, that local error
     * is thrown, matching [bootstrap]. A refresh that commits and then fails [licensePolicy]
     * is authoritative: [clearConfig] runs (including a snapshot already applied in memory)
     * and the license error propagates. The older snapshot is not restored.
     *
     * [clearConfig] runs in a non-cancellable context after rejection or cancellation
     * of a committed refresh. Cancellation during a fetch leaves a valid local snapshot intact.
     *
     * [BootstrapResult.refreshed] is true only when the committed refresh passed
     * [licensePolicy]. A passing refresh is applied even if it matches the local snapshot,
     * so post-commit side effects still run.
     */
    suspend fun bootstrapLocalFirst(
        serialNumber: String,
        clearConfig: suspend () -> Unit,
    ): BootstrapResult<T> = withContext(Dispatchers.IO) {
        val local = client.load()
        val snapshot = local.getOrNull()
        val localFailure = snapshot?.let {
            try {
                licensePolicy.validate(it.snapshot, it.value)
                null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                clearAuthoritativeRejection(clearConfig, error)
                error
            }
        }
        if (snapshot != null && localFailure == null) applyConfig(snapshot.value)

        val stored = client.refresh(serialNumber).getOrElse { error ->
            if (snapshot != null && localFailure == null) {
                return@withContext BootstrapResult(snapshot.value, refreshed = false)
            }
            throw unwrap(localFailure ?: error)
        }
        // The new revision is durable. Never leave the old one visible if the gate
        // rejects the replacement or the caller cancels its verification.
        try {
            licensePolicy.validate(stored.snapshot, stored.value)
            applyConfig(stored.value)
        } catch (error: Throwable) {
            clearAuthoritativeRejection(clearConfig, error)
            throw error
        }
        BootstrapResult(stored.value, refreshed = true)
    }

    private suspend fun clearAuthoritativeRejection(
        clearConfig: suspend () -> Unit,
        licenseError: Throwable,
    ) {
        try {
            withContext(NonCancellable) { clearConfig() }
        } catch (cancel: CancellationException) {
            cancel.addSuppressed(licenseError)
            throw cancel
        } catch (clearError: Throwable) {
            licenseError.addSuppressed(clearError)
        }
    }

    private fun unwrap(error: Throwable?): Throwable =
        error?.findLicenseException()
            ?: error
            ?: RemoteConfigException.NotFound()
}
