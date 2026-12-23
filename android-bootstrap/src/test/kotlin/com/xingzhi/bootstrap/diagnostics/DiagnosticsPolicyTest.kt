package com.xingzhi.bootstrap.diagnostics

import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsPolicyTest {
    @Test
    fun startupActionHandlesBlankAndTrimmedDsn() {
        assertEquals(TelemetryAction.Leave, DiagnosticsPolicy.startupAction("   "))
        assertEquals(
            TelemetryAction.Enable("https://dsn.example/1", null),
            DiagnosticsPolicy.startupAction(" https://dsn.example/1 "),
        )
    }

    @Test
    fun signedConfigActionMapsEnabledDisabledAndAbsent() {
        assertEquals(TelemetryAction.Leave, DiagnosticsPolicy.signedConfigAction(null))
        assertEquals(
            TelemetryAction.Leave,
            DiagnosticsPolicy.signedConfigAction(TelemetryConfig(dsn = "", enabled = true)),
        )
        assertEquals(
            TelemetryAction.Disable,
            DiagnosticsPolicy.signedConfigAction(TelemetryConfig(dsn = "https://dsn.example/1", enabled = false)),
        )
        assertEquals(
            TelemetryAction.Enable("https://dsn.example/2", "staging"),
            DiagnosticsPolicy.signedConfigAction(
                TelemetryConfig(dsn = " https://dsn.example/2 ", enabled = true, environment = "staging"),
            ),
        )
    }

    @Test
    fun environmentSupportsCustomReleaseDefault() {
        assertEquals("staging", DiagnosticsPolicy.environment(" staging ", debug = false))
        assertEquals("debug", DiagnosticsPolicy.environment(" ", debug = true))
        assertEquals("production", DiagnosticsPolicy.environment(null, debug = false))
        assertEquals("release", DiagnosticsPolicy.environment(null, debug = false, releaseDefault = "release"))
    }

    @Test
    fun releaseFormatsPackageVersionAndCode() {
        assertEquals(
            "com.xingzhi.robot@3.0.0+261223",
            DiagnosticsPolicy.release("com.xingzhi.robot", "3.0.0", 261223),
        )
    }

    @Test
    fun isEmptySentryIdDetectsBlankAndZeroIds() {
        assertTrue(DiagnosticsPolicy.isEmptySentryId(""))
        assertTrue(DiagnosticsPolicy.isEmptySentryId("   "))
        assertTrue(DiagnosticsPolicy.isEmptySentryId("00000000-0000-0000-0000-000000000000"))
        assertTrue(DiagnosticsPolicy.isEmptySentryId("00000000000000000000000000000000"))
        assertFalse(DiagnosticsPolicy.isEmptySentryId("1234567890abcdef1234567890abcdef"))
    }

    @Test
    fun diagnosticFileSanitizesSerialAndFormatsTimestamp() {
        val dir = File("/tmp/diag")
        val instant = Instant.parse("2026-12-23T14:05:06Z")
        assertEquals(
            "inventory-diagnostics-SN_01_AB-20261223-140506.zip",
            DiagnosticsPolicy.diagnosticFile(dir, "inventory", "SN/01:AB", instant).name,
        )
        assertEquals(
            "robotdroid-diagnostics-unknown-20261223-140506.zip",
            DiagnosticsPolicy.diagnosticFile(dir, "robotdroid", "", instant).name,
        )
    }
}
