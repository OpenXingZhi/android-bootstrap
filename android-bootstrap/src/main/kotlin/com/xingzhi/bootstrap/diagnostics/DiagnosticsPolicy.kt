package com.xingzhi.bootstrap.diagnostics

import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

sealed interface TelemetryAction {
    data object Leave : TelemetryAction
    data object Disable : TelemetryAction
    data class Enable(val dsn: String, val environment: String?) : TelemetryAction
}

object DiagnosticsPolicy {
    private val fileStamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)
    private val emptyIds = setOf(
        "00000000-0000-0000-0000-000000000000",
        "00000000000000000000000000000000",
    )
    private val unsafeSerial = Regex("[^0-9A-Za-z._-]")

    fun startupAction(buildDsn: String): TelemetryAction {
        val dsn = buildDsn.trim()
        return if (dsn.isEmpty()) TelemetryAction.Leave else TelemetryAction.Enable(dsn, null)
    }

    fun signedConfigAction(telemetry: TelemetryConfig?): TelemetryAction = when {
        telemetry?.enabled == false -> TelemetryAction.Disable
        telemetry?.isActive == true -> TelemetryAction.Enable(
            dsn = telemetry.dsn!!.trim(),
            environment = telemetry.environment,
        )
        else -> TelemetryAction.Leave
    }

    fun environment(
        configured: String?,
        debug: Boolean,
        releaseDefault: String = "production",
    ): String = configured?.trim()?.takeIf { it.isNotEmpty() }
        ?: if (debug) "debug" else releaseDefault

    fun release(packageName: String, versionName: String, versionCode: Int): String =
        "$packageName@$versionName+$versionCode"

    fun isEmptySentryId(id: String): Boolean {
        val trimmed = id.trim()
        return trimmed.isEmpty() || emptyIds.any { it.equals(trimmed, ignoreCase = true) }
    }

    fun diagnosticFile(
        cacheDirectory: File,
        prefix: String,
        serial: String,
        instant: Instant,
    ): File {
        val safeSerial = serial.ifBlank { "unknown" }.replace(unsafeSerial, "_")
        return File(cacheDirectory, "$prefix-diagnostics-$safeSerial-${fileStamp.format(instant)}.zip")
    }
}
