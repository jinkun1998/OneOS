package com.fahadali.oneos.core.model

import java.io.BufferedReader
import java.io.Writer
import java.net.URLEncoder
import java.util.Locale

/**
 * Plain bug-report text and safe export helpers for sharing OneiOS session logs or creating an issue on GitHub
 * (the owner, 2026-11-28: "sharing of logs needs to be better and simpler"). Carries only versions, phone
 * model/build, config, and session summaries/logs: no email address, no serial/IMEI, no personal data and
 * nothing from Apple's firmware or image files.
 */
object OneiosBugReport {
    const val MAX_USER_ATTACHMENT_BYTES = 25L * 1024 * 1024
    const val MAX_USER_ATTACHMENTS_TOTAL_BYTES = 64L * 1024 * 1024
    const val MAX_USER_ATTACHMENTS = 10
    const val MAX_ISSUE_URL_BODY_CHARS = 3_500

    private val FORBIDDEN_EXTENSIONS = setOf(
        ".ipsw", ".dmg", ".aea", ".im4p", ".im4m", ".img4",
        ".kc", ".macho", ".img", ".raw", ".zst", ".cryptex",
    )

    private val FORBIDDEN_NAMES = setOf(
        "kernel.kc", "os.img", "systemos.img", "data.img", "seed.tar",
    )

    private val FORBIDDEN_PREFIXES = listOf(
        "kernelcache", "dyld_shared_cache", "devicetree",
    )

    private val TEXT_EXTENSIONS = setOf(
        ".txt", ".log", ".conf", ".cfg", ".json", ".toml", ".md",
        ".csv", ".tsv", ".sh", ".xml", ".yml", ".yaml", ".ini",
        ".prop", ".crash", ".ips",
    )

    data class Versions(
        val appName: String,
        val appCode: Int,
        val phoneModel: String,
        val phoneDevice: String,
        val androidRelease: String,
        val androidBuild: String,
        val runtimeVersion: String? = null,
        val imageVersion: String? = null,
        val imageBuild: String? = null,
        val imageKernel: String? = null,
        val runtimeKernel: String? = null,
        val socModel: String? = null,
        val oneUiVersion: String? = null,
        val displayInfo: String? = null,
        val hostRepo: String? = null,
    )

    data class Options(
        val title: String = "",
        val notes: String = "",
        val includeLatestSession: Boolean = true,
        val includeEarlierSessions: Boolean = false,
        val includeHelperLogs: Boolean = true,
        val includeConfig: Boolean = true,
        val includeIosLog: Boolean = true,
        val includeToolAnalysis: Boolean = true,
        val includeChecks: Boolean = true,
        val redactPersonalData: Boolean = true,
    )

    /** Short version lines for the zip's `summary.txt` and share-sheet body. */
    fun versionLines(v: Versions): List<String> = buildList {
        add("App: OneOS ${v.appName} (versionCode ${v.appCode})")
        add("Phone: ${v.phoneModel} (${v.phoneDevice}), Android ${v.androidRelease}, ${v.androidBuild}")
        val sys = listOfNotNull(
            v.socModel?.trim()?.takeIf { it.isNotEmpty() }?.let { "SoC $it" },
            v.oneUiVersion?.trim()?.takeIf { it.isNotEmpty() }?.let { "One UI $it" },
        )
        if (sys.isNotEmpty()) add("System: ${sys.joinToString(", ")}")
        v.displayInfo?.trim()?.takeIf { it.isNotEmpty() }?.let { add("Display: $it") }
        add("Runtime: ${v.runtimeVersion ?: "not staged"}")
        val img = when {
            v.imageVersion != null && v.imageBuild != null -> "iOS ${v.imageVersion} (${v.imageBuild})"
            v.imageVersion != null -> "iOS ${v.imageVersion}"
            else -> "not staged"
        }
        add("Image: $img")
        if (v.imageKernel != null || v.runtimeKernel != null) {
            add("Kernel: image ${v.imageKernel ?: "unknown"}, runtime ${v.runtimeKernel ?: "none"}")
        }
    }

    /** True when [name] matches Apple firmware, kernelcache, DSC, or image-set files that must never be exported. */
    fun isForbiddenAttachmentName(name: String): Boolean {
        val base = name.substringAfterLast('/').substringAfterLast('\\').trim().lowercase(Locale.ROOT)
        if (base.isEmpty()) return false
        if (base in FORBIDDEN_NAMES) return true
        if (FORBIDDEN_PREFIXES.any { base.startsWith(it) }) return true
        return FORBIDDEN_EXTENSIONS.any { base.endsWith(it) }
    }

    /** Sanitizes a user-picked attachment file name to a safe zip entry basename and deduplicates against [used]. */
    fun sanitizeAttachmentName(raw: String, used: MutableSet<String>): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .replace(Regex("\\.{2,}"), ".")
            .trimStart('.', '_')
            .ifEmpty { "attachment" }
        val dot = base.lastIndexOf('.')
        val hasExt = dot in 1 until base.length - 1 && base.length - dot <= 16
        val stem = (if (hasExt) base.substring(0, dot) else base).ifEmpty { "attachment" }
        val ext = if (hasExt) base.substring(dot) else ""
        val maxStem = (80 - ext.length).coerceAtLeast(1)
        val trimmedStem = stem.take(maxStem)
        val first = trimmedStem + ext
        if (used.add(first)) return first
        var n = 2
        while (true) {
            val suffix = "-$n"
            val s = trimmedStem.take((maxStem - suffix.length).coerceAtLeast(1))
            val candidate = "$s$suffix$ext"
            if (used.add(candidate)) return candidate
            n++
        }
    }

    /** True when [name] is a plain text / log format safe to stream line-by-line through [Redactor]. */
    fun isLikelyTextName(name: String): Boolean {
        val base = name.substringAfterLast('/').substringAfterLast('\\').trim().lowercase(Locale.ROOT)
        return TEXT_EXTENSIONS.any { base.endsWith(it) }
    }

    /** Streams lines from [reader] to [writer], applying [redactor] line-by-line when provided. Returns lines written. */
    fun copyLinesRedacted(reader: BufferedReader, writer: Writer, redactor: Redactor?, fileName: String): Int {
        var count = 0
        while (true) {
            val line = reader.readLine() ?: break
            val out = redactor?.redactText(line, fileName) ?: line
            writer.write(out)
            writer.write("\n")
            count++
        }
        return count
    }

    /** Target GitHub repository (`owner/repo`) for issues matching [profile] or [series]. */
    fun issueRepoFor(profile: PhoneProfile?, series: String = ""): String =
        if (series.trim().equals("fold", ignoreCase = true) || profile?.id == Profiles.ID_FOLD4) OneiosReleases.FOLD4_REPO
        else OneiosReleases.repoFor(profile)

    /** Ready-to-paste Markdown summary for a GitHub issue (versions + last session summary). */
    fun issueMarkdown(v: Versions, summary: OneiosLogs.Summary?, logName: String? = null, iosLogIncluded: Boolean = false): String = buildString {
        appendLine("### Environment")
        for (line in versionLines(v)) appendLine("- $line")
        appendLine()
        appendLine("### Last session summary")
        if (summary != null) {
            logName?.let { appendLine("- Log: `$it`") }
            for (line in OneiosLogs.summaryLines(summary)) appendLine("- $line")
        } else {
            appendLine("- No xnuhost session log was found on this phone.")
        }
        if (iosLogIncluded) appendLine("- iOS unified log (`ioslog-last-boot.txt`) is included in the zip.")
    }.trimEnd()

    /** Full GitHub issue Markdown (`issue.md` in the zip and pre-filled browser issue body). */
    fun fullIssueMarkdown(
        v: Versions,
        title: String,
        notes: String,
        summary: OneiosLogs.Summary?,
        logName: String? = null,
        configText: String? = null,
        includedFiles: List<String> = emptyList(),
        redactedCount: Int? = null,
        redactor: Redactor? = null,
    ): String = buildString {
        val descSource = notes.trim().ifEmpty { title.trim() }
        if (descSource.isNotEmpty()) {
            val cleanDesc = redactor?.redactText(descSource, "issue-description.md") ?: descSource
            appendLine("### Description")
            appendLine(cleanDesc)
            appendLine()
        }
        appendLine("### Environment")
        for (line in versionLines(v)) appendLine("- $line")
        appendLine()
        val activeConf = configText
            ?.lineSequence()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && !it.startsWith("#") }
            ?.toList()
            .orEmpty()
        if (activeConf.isNotEmpty()) {
            val capped = activeConf.take(60).joinToString("\n") { line ->
                redactor?.redactText(line, "config/xnuhost.conf") ?: line
            }
            val clipped = if (capped.length > 4_000) capped.take(4_000) + "\n# ... (truncated)"
            else if (activeConf.size > 60) "$capped\n# ... (${activeConf.size - 60} more lines in config/xnuhost.conf)"
            else capped
            appendLine("### Configuration (xnuhost.conf)")
            appendLine("```ini")
            appendLine(clipped)
            appendLine("```")
            appendLine()
        }
        appendLine("### Last session summary")
        if (summary != null) {
            logName?.let { appendLine("- Log: `$it`") }
            for (line in OneiosLogs.summaryLines(summary)) appendLine("- $line")
        } else {
            appendLine("- No xnuhost session log was found on this phone.")
        }
        appendLine()
        if (includedFiles.isNotEmpty()) {
            appendLine("### Exported zip contents")
            for (f in includedFiles) appendLine("- `$f`")
            appendLine()
        }
        if (redactedCount != null) {
            appendLine("Personal data redacted ($redactedCount values removed; see `redaction.txt`).")
        }
    }.trimEnd()

    /** Pre-filled GitHub new-issue URL for [repo], truncating long [body] text safely for browser intent limits. */
    fun newIssueUrl(repo: String, title: String, body: String): String {
        val t = title.trim().ifEmpty { "OneiOS bug report" }.take(200)
        val b = if (body.length > MAX_ISSUE_URL_BODY_CHARS) {
            body.take(MAX_ISSUE_URL_BODY_CHARS) +
                "\n\n_(Truncated for URL length — attach the exported .zip and paste full details from issue.md)_"
        } else {
            body
        }
        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        return "https://github.com/$repo/issues/new?title=${enc(t)}&body=${enc(b)}"
    }
}
