package com.metrolist.android.custom

import com.metrolist.shared.crash.redactCrashReport
import com.metrolist.shared.utils.redactDiagnosticText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class VolnaSecurityTest {
    @Test
    fun customAppConfigToStringRedactsAllSecrets() {
        val cfg =
            CustomAppConfig(
                yandexToken = "y0_secret_yandex_token_value",
                vkToken = "vkcookie::remixsid=1234567890abcdef",
                geminiApiKey = "AIzaSyTestSecretKeyValue123456789012345",
            )
        val printed = cfg.toString()
        assertFalse(printed.contains("y0_secret_yandex_token_value"))
        assertFalse(printed.contains("remixsid"))
        assertFalse(printed.contains("AIzaSyTestSecretKeyValue"))
        assertTrue(printed.contains("<redacted>"))
    }

    @Test
    fun diagnosticAndCrashRedactionMasksVolnaCredentials() {
        val sample =
            """
            Authorization: OAuth y0_secret_yandex_token
            x-goog-api-key: AIzaSyTestKey1234567890123456789012345
            token=vkcookie::remixsid=abcdef1234567890;remixdsid=deadbeef987654321
            """.trimIndent()

        val diag = redactDiagnosticText(sample)
        assertFalse(diag.contains("y0_secret_yandex_token"))
        assertFalse(diag.contains("AIzaSyTestKey"))
        assertFalse(diag.contains("abcdef1234567890"))
        assertFalse(diag.contains("deadbeef987654321"))

        val crash = redactCrashReport(sample)
        assertFalse(crash.contains("y0_secret_yandex_token"))
        assertFalse(crash.contains("AIzaSyTestKey"))
        assertFalse(crash.contains("abcdef1234567890"))
        assertFalse(crash.contains("deadbeef987654321"))
    }

    @Test
    fun decodeBackupBytesAcceptsValidGzipAndRejectsGzipBomb() {
        val validJson = """{"schemaVersion":9,"localAccountName":"Test"}"""
        val validGz = gzip(validJson.toByteArray(Charsets.UTF_8))
        assertEquals(validJson, TelegramSyncManager.decodeBackupBytes(validGz))

        // 17 MB of zeros compresses to ~17 KB gzip bomb -> must be rejected at 16 MB cap
        val bombRaw = ByteArray(17 * 1024 * 1024) { 'A'.code.toByte() }
        val bombGz = gzip(bombRaw)
        val result = runCatching { TelegramSyncManager.decodeBackupBytes(bombGz) }
        assertTrue(result.isFailure)
    }

    private fun gzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }
}
