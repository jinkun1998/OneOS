package com.fahadali.oneos.session

import android.content.Context
import android.net.Uri
import com.fahadali.oneos.BuildConfig
import com.fahadali.oneos.core.model.Json
import com.fahadali.oneos.core.model.OneiosBugReport
import com.fahadali.oneos.core.model.OneiosConf
import com.fahadali.oneos.core.model.OneiosLogFile
import com.fahadali.oneos.core.model.OneiosLogs
import com.fahadali.oneos.core.model.OneiosSystem
import com.fahadali.oneos.core.model.OneiosTool
import com.fahadali.oneos.core.model.Redactor
import com.fahadali.oneos.core.model.Units
import com.fahadali.oneos.core.root.OneiosRoot
import com.fahadali.oneos.core.root.OneiosStatus
import com.fahadali.oneos.core.root.OneiosToolSession
import com.fahadali.oneos.core.root.RootReply
import com.fahadali.oneos.core.root.RootShell
import java.io.File
import java.io.InputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Builds an all-in-one OneiOS bug-report zip under `files/logs/oneios-bug-report`: redacted xnuhost,
 * switch/return/helper logs, update receipts, xnuhost.conf, oneios-tool diagnostics, iOS's last-boot
 * unified log, hardware-check outputs, user-picked extra files (never Apple firmware/image files),
 * `issue.md`, `summary.txt`, and `redaction.txt`.
 */
object OneiosBugReportJob : BackgroundJob<OneiosBugReportJob.State>(State(), "oneos-oneios-bugreport") {
    data class Attachment(
        val uri: Uri,
        val name: String,
        val sizeBytes: Long,
    )

    data class Exported(
        val zip: File,
        val fileName: String,
        val sizeBytes: Long,
        val issueTitle: String,
        val issueMarkdown: String,
        val issueRepo: String,
        val includedFiles: List<String>,
        val warnings: List<String>,
        val redactedCount: Int,
    )

    data class State(
        val working: Boolean = false,
        val progress: String? = null,
        val exported: Exported? = null,
        val problem: String? = null,
    )

    @Volatile private var stop = false
    @Volatile private var shell: RootShell? = null
    @Volatile private var toolSession: OneiosToolSession? = null

    fun cancel() {
        stop = true
        shell?.cancel()
        runCatching { toolSession?.close() }
    }

    fun clear() {
        if (state.working) return
        update(State())
    }

    fun export(
        ctx: Context,
        options: OneiosBugReport.Options,
        header: List<String>,
        versions: OneiosBugReport.Versions,
        attachments: List<Attachment>,
    ) {
        if (state.working) return
        val app = ctx.applicationContext
        stop = false
        update(State(working = true, progress = "Preparing bug report…"))
        executor.execute {
            val dir = File(File(app.filesDir, "logs"), "oneios-bug-report").apply {
                deleteRecursively()
                mkdirs()
            }
            val work = File(dir, "work").apply { mkdirs() }
            val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now())
            val fileName = "oneios-bug-report-$stamp.zip"
            val zip = File(dir, fileName)
            var succeeded = false
            val warnings = ArrayList<String>()
            val included = ArrayList<String>()

            val out = runCatching {
                val redactor = if (options.redactPersonalData) Redactor.forBundle() else null
                val summary = StringBuilder()
                for (line in header) {
                    summary.append(redactor?.redactText(line, "summary.txt") ?: line).append('\n')
                }
                summary.append('\n')
                OneiosBugReport.versionLines(versions).forEach { summary.append(it).append('\n') }

                val cleanTitle = options.title.trim()
                val cleanNotes = options.notes.trim()
                if (cleanTitle.isNotEmpty() || cleanNotes.isNotEmpty()) {
                    summary.append("\n== Report notes\n")
                    if (cleanTitle.isNotEmpty()) {
                        summary.append("Title: ").append(redactor?.redactText(cleanTitle, "summary.txt") ?: cleanTitle).append('\n')
                    }
                    if (cleanNotes.isNotEmpty()) {
                        summary.append(redactor?.redactText(cleanNotes, "summary.txt") ?: cleanNotes).append('\n')
                    }
                }

                var lastSummary: OneiosLogs.Summary? = null
                var lastLogName: String? = null
                var redactedConfigText: String? = null
                val checksRows = if (options.includeChecks) OneiosChecksJob.state.rows else emptyMap()
                val timeFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

                ZipOutputStream(zip.outputStream().buffered(1 shl 16)).use { z ->
                    fun addEntry(entryPath: String, writerBlock: () -> Unit) {
                        z.putNextEntry(ZipEntry(entryPath))
                        writerBlock()
                        z.closeEntry()
                        included += entryPath
                    }

                    fun addTextEntry(entryPath: String, text: String, alreadyRedacted: Boolean = false) {
                        val content = if (!alreadyRedacted && redactor != null) {
                            redactor.redactText(text, entryPath)
                        } else {
                            text
                        }
                        addEntry(entryPath) {
                            z.write(content.toByteArray(Charsets.UTF_8))
                        }
                    }

                    // 1. Logs (session logs, earlier session logs, switch/return/display/feeder/update receipts)
                    val wantLogs = options.includeLatestSession || options.includeEarlierSessions || options.includeHelperLogs
                    if (wantLogs) {
                        check(!stop) { "Stopped." }
                        update(state.copy(progress = "Listing session logs…"))
                        val listingRes = listAllLogs(app)
                        if (listingRes.problem != null) {
                            warnings += "Could not list session logs: ${listingRes.problem}"
                        } else {
                            val selected = selectLogFiles(listingRes.allFiles, options)
                            val returnLogFile = listingRes.allFiles.firstOrNull { it.id == "return" }
                            val returnNotes = if (returnLogFile != null) {
                                runCatching { readReturnNotes(app) }.getOrNull()
                            } else null

                            for ((index, file) in selected.withIndex()) {
                                check(!stop) { "Stopped." }
                                val entryPath = OneiosLogs.path(file.id)
                                update(state.copy(progress = "Reading ${index + 1} of ${selected.size}: $entryPath"))
                                val tmp = File(work, "log-${file.id}")
                                val note = try {
                                    whole(app, file.id, tmp)
                                } catch (e: Exception) {
                                    tmp.delete()
                                    if (stop) throw e
                                    warnings += "Skipped $entryPath: ${e.message ?: e.javaClass.simpleName}"
                                    continue
                                }
                                summary.append("\n== ").append(entryPath)
                                    .append(": ").append(tmp.length()).append(" bytes, last written ")
                                    .append(timeFmt.format(Instant.ofEpochSecond(file.modified).atZone(ZoneId.systemDefault())))
                                note?.let { summary.append(" (").append(it).append(')') }
                                summary.append('\n')

                                if (file.session) {
                                    val retNote = returnNotes?.let { notes ->
                                        val at = Instant.ofEpochSecond(file.modified).atZone(ZoneId.systemDefault())
                                        OneiosLogs.returnFor(
                                            notes,
                                            at.toLocalDate().toString(),
                                            at.toLocalTime().toSecondOfDay(),
                                            newest = file.id == OneiosLogs.SESSION && !listingRes.sessionOpen,
                                        )
                                    }
                                    val s = tmp.bufferedReader(Charsets.UTF_8).useLines {
                                        OneiosLogs.summarize(it.asIterable(), complete = note == null, returned = retNote)
                                    }
                                    if (lastSummary == null || file.id == OneiosLogs.SESSION) {
                                        lastSummary = s
                                        lastLogName = entryPath
                                    }
                                    OneiosLogs.summaryLines(s).forEach { line ->
                                        summary.append(redactor?.redactText(line, "summary.txt") ?: line).append('\n')
                                    }
                                }

                                addEntry(entryPath) {
                                    if (redactor != null) {
                                        val w = z.bufferedWriter(Charsets.UTF_8)
                                        tmp.bufferedReader(Charsets.UTF_8).use { r ->
                                            OneiosBugReport.copyLinesRedacted(r, w, redactor, entryPath)
                                        }
                                        w.flush()
                                    } else {
                                        tmp.inputStream().use { it.copyTo(z, 1 shl 16) }
                                    }
                                }
                                tmp.delete()
                            }
                        }
                    }

                    // 2. Mutable xnuhost.conf (read-only)
                    if (options.includeConfig) {
                        check(!stop) { "Stopped." }
                        update(state.copy(progress = "Reading xnuhost.conf…"))
                        val confRes = readConfig(app)
                        val text = confRes.first
                        val err = confRes.second
                        if (err != null) {
                            warnings += "xnuhost.conf: $err"
                        } else if (!text.isNullOrBlank()) {
                            val cleanConf = redactor?.redactText(text, "config/xnuhost.conf") ?: text
                            redactedConfigText = cleanConf
                            addTextEntry("config/xnuhost.conf", cleanConf, alreadyRedacted = true)
                            summary.append("\n== config/xnuhost.conf: ").append(cleanConf.length).append(" chars\n")
                        }
                    }

                    // 3. Runtime oneios-tool diagnostics & iOS unified log
                    if (options.includeToolAnalysis || options.includeIosLog) {
                        check(!stop) { "Stopped." }
                        if (OneiosToolJob.state.busy) {
                            warnings += "Skipped oneios-tool diagnostics and ioslog while another oneios-tool task was running."
                        } else {
                            collectToolDiagnostics(work, options, warnings) { entryPath, file, noteLine ->
                                addEntry(entryPath) {
                                    if (redactor != null) {
                                        val w = z.bufferedWriter(Charsets.UTF_8)
                                        file.bufferedReader(Charsets.UTF_8).use { r ->
                                            OneiosBugReport.copyLinesRedacted(r, w, redactor, entryPath)
                                        }
                                        w.flush()
                                    } else {
                                        file.inputStream().use { it.copyTo(z, 1 shl 16) }
                                    }
                                }
                                summary.append("\n== ").append(entryPath).append(": ").append(noteLine).append('\n')
                            }
                        }
                    }

                    // 4. Hardware checks from the current session state
                    if (options.includeChecks && checksRows.isNotEmpty()) {
                        check(!stop) { "Stopped." }
                        update(state.copy(progress = "Writing hardware checks…"))
                        val checksText = formatChecks(checksRows)
                        addTextEntry("diagnostics/hardware-checks.txt", checksText)
                        summary.append("\n== diagnostics/hardware-checks.txt: ").append(checksRows.size).append(" check(s)\n")
                    }

                    // 5. User-picked attachments (blocking Apple files and enforcing size/count caps)
                    if (attachments.isNotEmpty()) {
                        check(!stop) { "Stopped." }
                        val usedNames = HashSet<String>()
                        var totalUserBytes = 0L
                        var addedCount = 0
                        for (att in attachments) {
                            check(!stop) { "Stopped." }
                            if (addedCount >= OneiosBugReport.MAX_USER_ATTACHMENTS) {
                                warnings += "Skipped '${att.name}': at most ${OneiosBugReport.MAX_USER_ATTACHMENTS} extra attachments allowed."
                                continue
                            }
                            if (OneiosBugReport.isForbiddenAttachmentName(att.name)) {
                                warnings += "Blocked '${att.name}': Apple firmware and iOS image files cannot be exported."
                                continue
                            }
                            if (att.sizeBytes > OneiosBugReport.MAX_USER_ATTACHMENT_BYTES) {
                                warnings += "Skipped '${att.name}': ${Units.bytes(att.sizeBytes)} exceeds ${Units.bytes(OneiosBugReport.MAX_USER_ATTACHMENT_BYTES)}."
                                continue
                            }
                            val safeName = OneiosBugReport.sanitizeAttachmentName(att.name, usedNames)
                            val entryPath = "attachments/$safeName"
                            update(state.copy(progress = "Adding $safeName…"))
                            val tmpAtt = File(work, "att-$addedCount")
                            val copyResult = copyUriWithLimit(
                                app = app,
                                uri = att.uri,
                                out = tmpAtt,
                                maxBytes = minOf(
                                    OneiosBugReport.MAX_USER_ATTACHMENT_BYTES,
                                    OneiosBugReport.MAX_USER_ATTACHMENTS_TOTAL_BYTES - totalUserBytes,
                                ),
                            )
                            val copiedBytes = copyResult.getOrNull()
                            if (copiedBytes == null) {
                                tmpAtt.delete()
                                if (stop) throw copyResult.exceptionOrNull()!!
                                warnings += "Skipped '${att.name}': ${copyResult.exceptionOrNull()?.message ?: "could not read"}"
                                continue
                            }
                            totalUserBytes += copiedBytes
                            addedCount += 1
                            addEntry(entryPath) {
                                if (redactor != null && OneiosBugReport.isLikelyTextName(safeName)) {
                                    val w = z.bufferedWriter(Charsets.UTF_8)
                                    tmpAtt.bufferedReader(Charsets.UTF_8).use { r ->
                                        OneiosBugReport.copyLinesRedacted(r, w, redactor, entryPath)
                                    }
                                    w.flush()
                                } else {
                                    tmpAtt.inputStream().use { it.copyTo(z, 1 shl 16) }
                                }
                            }
                            tmpAtt.delete()
                            summary.append("\n== ").append(entryPath).append(": ").append(Units.bytes(copiedBytes)).append('\n')
                        }
                    }

                    check(!stop) { "Stopped." }
                    update(state.copy(progress = "Writing issue summary…"))
                    val anticipatedEntries = included + buildList {
                        add("issue.md")
                        add("summary.txt")
                        if (redactor != null) add("redaction.txt")
                    }

                    // Build issue.md before writing redaction.txt so notes redaction counts are reflected there.
                    val issueMd = OneiosBugReport.fullIssueMarkdown(
                        v = versions,
                        title = cleanTitle,
                        notes = cleanNotes,
                        summary = lastSummary,
                        logName = lastLogName,
                        configText = redactedConfigText,
                        includedFiles = anticipatedEntries,
                        redactedCount = null,
                        redactor = redactor,
                    )
                    val finalIssueMd = if (redactor != null) {
                        "$issueMd\n\nPersonal data redacted (${redactor.log.total} values removed; see `redaction.txt`)."
                    } else {
                        issueMd
                    }
                    addTextEntry("issue.md", finalIssueMd, alreadyRedacted = true)

                    if (warnings.isNotEmpty()) {
                        summary.append("\n== Warnings\n")
                        for (w in warnings) summary.append("- ").append(w).append('\n')
                    }
                    summary.append("\n== Included files (${anticipatedEntries.size})\n")
                    for (entry in anticipatedEntries) summary.append("- ").append(entry).append('\n')
                    addTextEntry("summary.txt", summary.toString(), alreadyRedacted = true)

                    val redactedCount = redactor?.log?.total ?: 0
                    if (redactor != null) {
                        addTextEntry("redaction.txt", redactor.log.render(), alreadyRedacted = true)
                    }

                    val issueRepo = versions.hostRepo?.takeIf { it.isNotBlank() }
                        ?: OneiosBugReport.issueRepoFor(null, BuildConfig.SERIES)
                    succeeded = true
                    Exported(
                        zip = zip,
                        fileName = fileName,
                        sizeBytes = 0L, // populated once ZipOutputStream closes
                        issueTitle = cleanTitle.ifEmpty { "OneiOS bug report" },
                        issueMarkdown = finalIssueMd,
                        issueRepo = issueRepo,
                        includedFiles = included.toList(),
                        warnings = warnings.toList(),
                        redactedCount = redactedCount,
                    )
                }
            }

            work.deleteRecursively()
            if (!succeeded) zip.delete()
            val finalExported = out.getOrNull()?.copy(sizeBytes = zip.length())
            val problem = out.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
            update(State(working = false, progress = null, exported = finalExported, problem = problem))
        }
    }

    private data class LogListingResult(
        val sessionOpen: Boolean = false,
        val allFiles: List<OneiosLogFile> = emptyList(),
        val problem: String? = null,
    )

    private class Answer(val reply: RootReply, val lines: List<String>, val end: RootShell.End) {
        val ok: Boolean get() = end.exitCode == 0 && reply.ok != null && end.error == null
        val problem: String get() = end.error ?: reply.problem(end.exitCode) ?: "no answer from root"
    }

    private fun root(
        app: Context,
        verb: OneiosRoot.Verb,
        args: List<String>,
        limitMs: Long,
        stdinData: ByteArray = ByteArray(0),
    ): Answer {
        val command = OneiosRoot.launcher(verb, args, BuildConfig.ONEIOS_ROOT_SHA256, BuildConfig.ONEIOS_ROOT_BYTES)
        val input = when (verb.stdin) {
            OneiosRoot.Stdin.SCRIPT -> {
                val script = OneiosJob.rootScript(app)
                RootShell.Feed { it.write(script) }
            }
            OneiosRoot.Stdin.DATA -> RootShell.Feed { it.write(stdinData) }
            OneiosRoot.Stdin.NONE -> null
        }
        val sh = RootShell(command)
        shell = sh
        val reply = RootReply()
        val lines = ArrayList<String>()
        val end = try {
            sh.run(input, { line ->
                reply.accept(line)
                if (!line.startsWith("@@") && lines.size < MAX_LINES) {
                    lines += if (line.length > MAX_LINE) line.substring(0, MAX_LINE) else line
                }
            }, { limitMs }, limitMs)
        } finally {
            shell = null
        }
        return Answer(reply, lines, end)
    }

    private fun logVerb(
        app: Context,
        verb: OneiosRoot.Verb,
        args: List<String>,
        stdinData: ByteArray = ByteArray(0),
    ): Answer? {
        val a = root(app, verb, args, READ_LIMIT_MS, stdinData)
        if (a.ok || a.reply.refused?.contains("not in the stage") != true) return a
        val st = root(app, OneiosRoot.Verb.STATUS, emptyList(), 180_000)
        if (!st.ok) return st
        if (!OneiosStatus.parse(st.reply.results).staged) return null
        return root(app, verb, args, READ_LIMIT_MS, stdinData)
    }

    private fun listAllLogs(app: Context): LogListingResult = try {
        val a = logVerb(app, OneiosRoot.Verb.LOGS, emptyList())
        when {
            a == null -> LogListingResult(problem = "OneiOS is not set up on this phone.")
            !a.ok -> LogListingResult(problem = a.problem)
            else -> {
                val standard = OneiosLogs.parseList(a.reply.results, a.lines)
                val standardIds = standard.files.map { it.id }.toSet()
                val tails = HashMap<String, MutableList<String>>()
                for (l in a.lines) {
                    if (!l.startsWith("| ")) continue
                    val rest = l.substring(2)
                    val id = rest.substringBefore(' ')
                    if (id.startsWith("update-") && OneiosLogs.validId(id)) {
                        tails.getOrPut(id) { mutableListOf() } += rest.substringAfter(' ', "")
                    }
                }
                val updates = ArrayList<OneiosLogFile>()
                for (r in a.reply.results) {
                    val w = r.trim().split(' ')
                    if (w.size == 4 && w[0] == "log") {
                        val id = w[1]
                        if (id !in standardIds && id.startsWith("update-") && OneiosLogs.validId(id)) {
                            val bytes = w[2].toLongOrNull() ?: continue
                            val modified = w[3].toLongOrNull() ?: continue
                            if (updates.none { it.id == id }) updates += OneiosLogFile(id, bytes, modified, tails[id].orEmpty())
                        }
                    }
                }
                LogListingResult(sessionOpen = standard.sessionOpen, allFiles = standard.files + updates)
            }
        }
    } catch (e: Exception) {
        if (stop) throw e
        LogListingResult(problem = e.message ?: e.javaClass.simpleName)
    }

    private fun selectLogFiles(all: List<OneiosLogFile>, options: OneiosBugReport.Options): List<OneiosLogFile> =
        all.filter { file ->
            when {
                file.id == OneiosLogs.SESSION -> options.includeLatestSession
                file.id.startsWith("xnuhost-") -> options.includeEarlierSessions
                else -> options.includeHelperLogs
            }
        }

    private fun chunk(app: Context, id: String, end: Long, bytes: Int): Pair<OneiosLogs.Chunk?, String?> {
        val a = logVerb(app, OneiosRoot.Verb.LOGFILE, listOf(id, end.toString(), bytes.toString()))
        return when {
            a == null -> null to "OneiOS is not set up on this phone."
            !a.ok -> null to a.problem
            else -> OneiosLogs.parseChunk(id, a.reply.results, a.lines)?.let { it to null }
                ?: (null to "root's answer could not be read")
        }
    }

    private fun readReturnNotes(app: Context): List<OneiosLogs.ReturnNote>? {
        val (c, _) = chunk(app, "return", 0, OneiosLogs.FIRST_CHUNK)
        return c?.lines?.let { OneiosLogs.returns(it) }
    }

    private fun whole(app: Context, id: String, out: File): String? {
        val parts = ArrayList<File>()
        var end = 0L
        var read = 0L
        var cut: String? = null
        try {
            while (true) {
                check(!stop) { "Stopped." }
                val (c, problem) = chunk(app, id, end, OneiosLogs.CHUNK_MAX)
                checkNotNull(c) { "${OneiosLogs.path(id)}: $problem" }
                val part = File(out.parentFile, "${out.name}.part${parts.size}")
                part.bufferedWriter(Charsets.UTF_8).use { w ->
                    c.lines.forEach { line ->
                        w.write(line)
                        w.write("\n")
                    }
                }
                parts += part
                read += c.end - c.start
                if (c.first || c.end == c.start) break
                if (read >= SHARE_BYTES) {
                    cut = "the last ${read shr 20} MiB of ${c.size shr 20} MiB"
                    break
                }
                end = c.start
            }
            out.outputStream().buffered(1 shl 16).use { o ->
                parts.asReversed().forEach { p -> p.inputStream().use { it.copyTo(o, 1 shl 16) } }
            }
        } finally {
            parts.forEach { it.delete() }
        }
        return cut
    }

    private fun readConfig(app: Context): Pair<String?, String?> = try {
        val command = OneiosRoot.launcher(OneiosRoot.Verb.CONF, listOf("show"), BuildConfig.ONEIOS_ROOT_SHA256, BuildConfig.ONEIOS_ROOT_BYTES)
        val first = runConfShow(command)
        val ans = if (!first.ok && first.reply.refused?.contains("not in the stage") == true) {
            val st = root(app, OneiosRoot.Verb.STATUS, emptyList(), 180_000)
            if (st.ok && OneiosStatus.parse(st.reply.results).staged) runConfShow(command) else first
        } else first
        if (!ans.ok) {
            null to ans.problem
        } else {
            val show = OneiosConf.Reply.parse(ans.lines).show
            if (show == null || show.exists == false || show.text.isBlank()) {
                null to null
            } else {
                show.text to null
            }
        }
    } catch (e: Exception) {
        if (stop) throw e
        null to (e.message ?: e.javaClass.simpleName)
    }

    private fun runConfShow(command: String): Answer {
        val sh = RootShell(command)
        shell = sh
        val reply = RootReply()
        val lines = ArrayList<String>()
        val end = try {
            sh.run(
                RootShell.Feed { /* conf show takes empty stdin */ },
                { line ->
                    reply.accept(line)
                    if (lines.size < MAX_CONF_LINES) {
                        lines += if (line.length > MAX_CONF_LINE) line.substring(0, MAX_CONF_LINE) else line
                    }
                },
                { READ_LIMIT_MS },
                READ_LIMIT_MS,
            )
        } finally {
            shell = null
        }
        return Answer(reply, lines, end)
    }

    private fun collectToolDiagnostics(
        work: File,
        options: OneiosBugReport.Options,
        warnings: MutableList<String>,
        addFile: (entryPath: String, file: File, noteLine: String) -> Unit,
    ) {
        update(state.copy(progress = "Starting oneios-tool diagnostics…"))
        val session = OneiosToolSession(
            OneiosRoot.launcher(OneiosRoot.Verb.TOOL, listOf("read"), BuildConfig.ONEIOS_ROOT_SHA256, BuildConfig.ONEIOS_ROOT_BYTES),
            silenceMs = 45_000,
            helloMs = 15_000,
            closeWaitMs = 5_000,
        )
        toolSession = session
        try {
            val start = session.start()
            check(!stop) { "Stopped." }
            val cmds = when (start) {
                is OneiosToolSession.Start.Ready -> start.hello.cmds
                is OneiosToolSession.Start.Refused -> {
                    warnings += "Skipped oneios-tool diagnostics: ${start.reason}"
                    return
                }
                is OneiosToolSession.Start.Failed -> {
                    warnings += "Skipped oneios-tool diagnostics: ${start.reason}"
                    return
                }
            }

            if (options.includeToolAnalysis) {
                if (OneiosTool.Cmd.LOG in cmds) {
                    runToolToFile(
                        session = session,
                        work = work,
                        tmpName = "tool-log.txt",
                        entryPath = "diagnostics/oneios-tool-log.txt",
                        progress = "Running oneios-tool log analysis…",
                        cmd = OneiosTool.Cmd.LOG,
                        keys = mapOf("file" to "xnuhost", "tail" to 4000),
                        maxLines = 20_000,
                        maxBytes = 4L * 1024 * 1024,
                        warnings = warnings,
                        addFile = addFile,
                    )
                }
                if (OneiosTool.Cmd.CPU in cmds) {
                    runToolToFile(
                        session = session,
                        work = work,
                        tmpName = "tool-cpu.txt",
                        entryPath = "diagnostics/oneios-tool-cpu.txt",
                        progress = "Reading CPU layout (oneios-tool cpu)…",
                        cmd = OneiosTool.Cmd.CPU,
                        keys = emptyMap(),
                        maxLines = 10_000,
                        maxBytes = 2L * 1024 * 1024,
                        warnings = warnings,
                        addFile = addFile,
                    )
                }
            }

            if (options.includeIosLog) {
                if (OneiosTool.Cmd.IOSLOG_BOOTS in cmds) {
                    runToolToFile(
                        session = session,
                        work = work,
                        tmpName = "ioslog-boots.txt",
                        entryPath = "diagnostics/ioslog-boots.txt",
                        progress = "Listing iOS unified log boots…",
                        cmd = OneiosTool.Cmd.IOSLOG_BOOTS,
                        keys = mapOf("source" to "${OneiosSystem.STAGE}/data/data.img"),
                        maxLines = 10_000,
                        maxBytes = 2L * 1024 * 1024,
                        warnings = warnings,
                        addFile = addFile,
                    )
                }
                if (OneiosTool.Cmd.IOSLOG_SHOW in cmds) {
                    runToolToFile(
                        session = session,
                        work = work,
                        tmpName = "ioslog-last-boot.txt",
                        entryPath = "ioslog-last-boot.txt",
                        progress = "Reading iOS's last-boot unified log (ioslog)…",
                        cmd = OneiosTool.Cmd.IOSLOG_SHOW,
                        keys = mapOf("source" to "${OneiosSystem.STAGE}/data/data.img", "boot" to "last", "format" to "text"),
                        maxLines = IOSLOG_MAX_LINES,
                        maxBytes = IOSLOG_MAX_BYTES,
                        warnings = warnings,
                        addFile = addFile,
                    )
                }
            }
        } catch (e: Exception) {
            if (stop) throw e
            warnings += "oneios-tool diagnostics incomplete: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            toolSession = null
            runCatching { session.close() }
        }
    }

    private fun runToolToFile(
        session: OneiosToolSession,
        work: File,
        tmpName: String,
        entryPath: String,
        progress: String,
        cmd: String,
        keys: Map<String, Any?>,
        maxLines: Int,
        maxBytes: Long,
        warnings: MutableList<String>,
        addFile: (entryPath: String, file: File, noteLine: String) -> Unit,
    ) {
        check(!stop) { "Stopped." }
        update(state.copy(progress = progress))
        val tmp = File(work, tmpName)
        var linesWritten = 0
        var bytesWritten = 0L
        var truncated = false
        try {
            tmp.bufferedWriter(Charsets.UTF_8).use { w ->
                fun appendText(text: String) {
                    if (truncated) return
                    if (linesWritten < maxLines && bytesWritten < maxBytes) {
                        w.write(text)
                        w.write("\n")
                        linesWritten += 1
                        bytesWritten += text.length + 1
                    } else {
                        truncated = true
                        w.write("... (truncated at $linesWritten lines / ${bytesWritten shr 20} MiB)\n")
                    }
                }
                val end = session.call(cmd, keys) { e ->
                    if (stop) {
                        runCatching { session.close() }
                        return@call
                    }
                    when (e) {
                        is OneiosTool.Event.Line -> {
                            val text = if (e.stream == "err") "[stderr] ${e.text}" else e.text
                            appendText(text)
                        }
                        is OneiosTool.Event.Row -> {
                            appendText(Json.write(e.raw).trimEnd())
                        }
                        else -> Unit
                    }
                }
                when (end) {
                    is OneiosTool.Event.Ok -> {
                        end.text?.takeIf { it.isNotBlank() }?.let { appendText(it) }
                        if (linesWritten == 0 && end.raw.isNotEmpty()) {
                            appendText(Json.write(end.raw).trimEnd())
                        }
                    }
                    is OneiosTool.Event.Refused -> warnings += "$entryPath: ${end.text}"
                    is OneiosTool.Event.Failed -> warnings += "$entryPath: ${end.text}"
                    null -> if (!stop) warnings += "$entryPath: tool ended early"
                    else -> Unit
                }
            }
            check(!stop) { "Stopped." }
            if (linesWritten > 0 && tmp.length() > 0) {
                addFile(entryPath, tmp, "${tmp.length()} bytes ($linesWritten lines)")
            }
        } finally {
            tmp.delete()
        }
    }

    private fun formatChecks(rows: Map<String, OneiosChecksJob.Row>): String = buildString {
        for ((id, row) in rows) {
            append("== ").append(id)
            row.result?.let { r ->
                append(" [").append(r.outcome.word).append("] ").append(r.line)
                r.hint?.takeIf { it.isNotBlank() }?.let { append(" (hint: ").append(it).append(')') }
            }
            append('\n')
            for (line in row.output) append("  ").append(line).append('\n')
            append('\n')
        }
    }.trimEnd() + "\n"

    private fun copyUriWithLimit(app: Context, uri: Uri, out: File, maxBytes: Long): Result<Long> = runCatching {
        if (maxBytes <= 0L) error("total extra attachments size limit reached")
        val input: InputStream = app.contentResolver.openInputStream(uri) ?: error("cannot open selected file")
        var total = 0L
        input.use { src ->
            out.outputStream().buffered(1 shl 16).use { dst ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    check(!stop) { "Stopped." }
                    val n = src.read(buf)
                    if (n < 0) break
                    total += n
                    check(total <= maxBytes) { "exceeds attachment size limit (${Units.bytes(maxBytes)})" }
                    dst.write(buf, 0, n)
                }
            }
        }
        total
    }

    private const val READ_LIMIT_MS = 45_000L
    private const val SHARE_BYTES = 32L * 1024 * 1024
    private const val MAX_LINES = 600_000
    private const val MAX_LINE = 4000
    private const val MAX_CONF_LINES = 20_000
    private const val MAX_CONF_LINE = 262_144
    private const val IOSLOG_MAX_LINES = 100_000
    private const val IOSLOG_MAX_BYTES = 16L * 1024 * 1024
}
