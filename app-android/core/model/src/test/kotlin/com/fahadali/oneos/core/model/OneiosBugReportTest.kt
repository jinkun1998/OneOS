package com.fahadali.oneos.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader
import java.io.StringWriter

class OneiosBugReportTest {
    @Test
    fun versionLinesKeepCompatibilityAndAppendOptionalSystemAndDisplay() {
        val base = OneiosBugReport.Versions(
            appName = "0.5.189-fold",
            appCode = 318,
            phoneModel = "SM-F936B",
            phoneDevice = "q4q",
            androidRelease = "15",
            androidBuild = "AP3A.240905.015",
            runtimeVersion = "0.1.50",
            imageVersion = "27.2.1",
            imageBuild = "24B91034",
            imageKernel = "xnu-kc",
            runtimeKernel = "xnu-rt",
        )
        val baseLines = OneiosBugReport.versionLines(base)
        assertTrue(baseLines.none { it.startsWith("System:") })
        assertTrue(baseLines.none { it.startsWith("Display:") })

        val rich = base.copy(
            socModel = "SM8475",
            oneUiVersion = "7.0",
            displayInfo = "1812x2176 (420 dpi)",
            hostRepo = OneiosReleases.FOLD4_REPO,
        )
        val richLines = OneiosBugReport.versionLines(rich)
        assertTrue(richLines.any { it == "System: SoC SM8475, One UI 7.0" })
        assertTrue(richLines.any { it == "Display: 1812x2176 (420 dpi)" })
    }

    @Test
    fun isForbiddenAttachmentNameBlocksAppleArtifactsAndAllowsLogsAndMedia() {
        val forbidden = listOf(
            "iPhone19,4_27.2.1_Restore.ipsw",
            "/sdcard/Download/kernel.kc",
            "kernelcache.release.v6x-pandia",
            "C:\\temp\\dyld_shared_cache_arm64e",
            "os.img",
            "systemos.img",
            "data.img",
            "oneios-image-27.2.1.tar.zst",
            "root.dmg",
            "payload.aea",
            "firmware.im4p",
            "boot.im4m",
            "llbo.img4",
            "binary.macho",
            "disk.raw",
            "app.cryptex",
            "seed.tar",
            "DeviceTree.d63ap.im4p",
        )
        for (name in forbidden) {
            assertTrue("expected forbidden: $name", OneiosBugReport.isForbiddenAttachmentName(name))
        }

        val allowed = listOf(
            "screenshot.png",
            "xnuhost.log",
            "notes.txt",
            "clip.mp4",
            "xnuhost.conf",
            "crash.ips",
        )
        for (name in allowed) {
            assertFalse("expected allowed: $name", OneiosBugReport.isForbiddenAttachmentName(name))
        }
    }

    @Test
    fun sanitizeAttachmentNameStripsPathsAndDeduplicates() {
        val used = mutableSetOf<String>()
        assertEquals("log_with_spaces.txt", OneiosBugReport.sanitizeAttachmentName("../dir/log with spaces.txt", used))
        assertEquals("log_with_spaces-2.txt", OneiosBugReport.sanitizeAttachmentName("C:\\tmp\\log with spaces.txt", used))
        assertEquals("file.log", OneiosBugReport.sanitizeAttachmentName("...__file.log", used))
        assertEquals("attachment", OneiosBugReport.sanitizeAttachmentName("///", used))

        val longName = "a".repeat(120) + ".txt"
        val sanitizedLong = OneiosBugReport.sanitizeAttachmentName(longName, used)
        assertTrue(sanitizedLong.length <= 80)
        assertTrue(sanitizedLong.endsWith(".txt"))
        val dupLong = OneiosBugReport.sanitizeAttachmentName(longName, used)
        assertTrue(dupLong.length <= 80)
        assertTrue(dupLong.endsWith("-2.txt"))
    }

    @Test
    fun copyLinesRedactedStripsPiiWhileKeepingHostAndKernelLogs() {
        val salt = ByteArray(16) { it.toByte() }
        val redactor = Redactor(salt)
        val input = """
            [0.012] xnuhost I display 1878x2256@3x ready
            [0.100] xnuhost I user owner@example.com mac aa:bb:cc:dd:ee:ff
            dhcp.wlan0.ipaddress=192.168.1.42
            ro.serialno=R5CW1234567
            IMEI: 353912345678901
            [1.234] guest Darwin Kernel Version 25.0.0
        """.trimIndent()
        val writer = StringWriter()
        val lines = OneiosBugReport.copyLinesRedacted(StringReader(input).buffered(), writer, redactor, "session/xnuhost.log")
        assertEquals(6, lines)
        val out = writer.toString()
        assertFalse(out.contains("owner@example.com"))
        assertFalse(out.contains("192.168.1.42"))
        assertFalse(out.contains("aa:bb:cc:dd:ee:ff"))
        assertFalse(out.contains("R5CW1234567"))
        assertFalse(out.contains("353912345678901"))
        assertTrue(out.contains("display 1878x2256@3x ready"))
        assertTrue(out.contains("Darwin Kernel Version 25.0.0"))
        assertTrue(redactor.log.total >= 5)
    }

    @Test
    fun issueRepoForRoutesFold4AndNonFoldProfiles() {
        val fold4 = Profiles.BUILT_IN.first { it.id == Profiles.ID_FOLD4 }
        val s24Ultra = Profiles.BUILT_IN.first { it.id == Profiles.ID_S_ULTRA_8650 }
        assertEquals(OneiosReleases.FOLD4_REPO, OneiosBugReport.issueRepoFor(fold4, series = ""))
        assertEquals(OneiosReleases.FOLD4_REPO, OneiosBugReport.issueRepoFor(s24Ultra, series = "fold"))
        assertEquals(OneiosReleases.FOLD4_REPO, OneiosBugReport.issueRepoFor(null, series = "fold"))
        assertEquals(OneiosReleases.REPO, OneiosBugReport.issueRepoFor(s24Ultra, series = ""))
        assertEquals(OneiosReleases.REPO, OneiosBugReport.issueRepoFor(null, series = ""))
    }

    @Test
    fun fullIssueMarkdownAndNewIssueUrlFormatAndCapSafely() {
        val salt = ByteArray(16) { 1 }
        val redactor = Redactor(salt)
        val v = OneiosBugReport.Versions(
            appName = "0.5.189-fold",
            appCode = 318,
            phoneModel = "SM-F936B",
            phoneDevice = "q4q",
            androidRelease = "15",
            androidBuild = "AP3A",
            socModel = "SM8475",
            oneUiVersion = "7.0",
            displayInfo = "1812x2176 (420 dpi)",
            runtimeVersion = "0.1.50",
            imageVersion = "27.2.1",
            imageBuild = "24B91034",
        )
        val summary = OneiosLogs.summarize(listOf("[0.001] xnuhost I started", "[1.000] xnuhost I exit 0"))
        val conf = """
            # comment line
            oneios-idle-dl-fps=1
            owner-email=owner@example.com
        """.trimIndent()
        val md = OneiosBugReport.fullIssueMarkdown(
            v = v,
            title = "Home screen lag",
            notes = "Contact me at owner@example.com on Fold4",
            summary = summary,
            logName = "session/xnuhost.log",
            configText = conf,
            includedFiles = listOf("session/xnuhost.log", "config/xnuhost.conf", "ioslog-last-boot.txt"),
            redactedCount = 2,
            redactor = redactor,
        )
        assertTrue(md.contains("### Description"))
        assertFalse(md.contains("owner@example.com"))
        assertTrue(md.contains("### Environment"))
        assertTrue(md.contains("System: SoC SM8475, One UI 7.0"))
        assertTrue(md.contains("### Configuration (xnuhost.conf)"))
        assertTrue(md.contains("oneios-idle-dl-fps=1"))
        assertFalse(md.contains("# comment line"))
        assertTrue(md.contains("### Last session summary"))
        assertTrue(md.contains("### Exported zip contents"))
        assertTrue(md.contains("`config/xnuhost.conf`"))
        assertTrue(md.contains("Personal data redacted (2 values removed; see `redaction.txt`)."))

        val hugeBody = "x".repeat(OneiosBugReport.MAX_ISSUE_URL_BODY_CHARS + 500)
        val url = OneiosBugReport.newIssueUrl(OneiosReleases.FOLD4_REPO, "Lag report", hugeBody)
        assertTrue(url.startsWith("https://github.com/jinkun1998/OneiOS-fold4/issues/new?title=Lag%20report&body="))
        assertTrue(url.contains("Truncated%20for%20URL%20length"))
    }
}
