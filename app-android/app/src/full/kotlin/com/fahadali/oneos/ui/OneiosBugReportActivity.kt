package com.fahadali.oneos.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.widget.NestedScrollView
import com.fahadali.oneos.R
import com.fahadali.oneos.core.model.OneiosBugReport
import com.fahadali.oneos.core.model.OneiosLogs
import com.fahadali.oneos.core.model.Units
import com.fahadali.oneos.session.OneiosBugReportJob
import com.fahadali.oneos.session.OneiosChecksJob
import com.fahadali.oneos.session.OneiosLogsJob
import dev.oneuiproject.oneui.layout.ToolbarLayout
import dev.oneuiproject.oneui.widget.CardItemView
import dev.oneuiproject.oneui.widget.SwitchItemView
import java.io.File
import java.util.concurrent.Executors

/**
 * In-app OneiOS bug-report & log-export screen: bundles redacted session logs, config, iOS last-boot
 * log, runtime diagnostics, hardware check output, device info, user notes, and extra attachments
 * (never Apple firmware/image files) into one `.zip` for Share / Save / GitHub Issues.
 */
class OneiosBugReportActivity : EdgeToEdgeActivity() {
    private lateinit var toolbar: ToolbarLayout
    private lateinit var titleEdit: EditText
    private lateinit var notesEdit: EditText
    private lateinit var primaryButton: Button
    private lateinit var primarySpinner: View
    private lateinit var primaryColors: ColorStateList

    private var includeLatestSession = true
    private var includeHelperLogs = true
    private var includeEarlierSessions = false
    private var includeConfig = true
    private var includeIosLog = true
    private var includeToolAnalysis = true
    private var includeChecks = true
    private var redactPersonalData = true
    private val attachments = ArrayList<OneiosBugReportJob.Attachment>()

    private var pendingSaveZip: File? = null
    private var unsubscribeReport: (() -> Unit)? = null
    private var unsubscribeLogs: (() -> Unit)? = null
    private val saveExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "oneos-bug-save") }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val pickAttachments = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) addAttachments(uris)
    }

    private val saveZip = registerForActivityResult(CreateZipDocument()) { uri ->
        val src = pendingSaveZip ?: OneiosBugReportJob.state.exported?.zip
        pendingSaveZip = null
        if (uri != null && src != null) copyZipToDocument(src, uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_oneios_bug_report)
        toolbar = findViewById(R.id.oneios_toolbar)
        OneiosScreens.setUp(this, toolbar, getString(R.string.oneios_bug_report))
        applyEdgeToEdgeInsets(toolbar)

        Cards.round(findViewById(R.id.oneios_bug_details_card))
        titleEdit = findViewById(R.id.oneios_bug_title)
        notesEdit = findViewById(R.id.oneios_bug_notes)
        primaryButton = findViewById(R.id.oneios_primary)
        primarySpinner = findViewById(R.id.oneios_primary_spinner)
        primaryColors = primaryButton.textColors

        val v = OneiosLogsActivity.versions(this)
        val repo = v.hostRepo ?: OneiosBugReport.issueRepoFor(null)
        toolbar.expandedSubtitle = "${Build.MODEL} · $repo"

        savedInstanceState?.let(::restoreUiState)

        primaryButton.setOnClickListener { startExport() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(K_LATEST, includeLatestSession)
        outState.putBoolean(K_HELPERS, includeHelperLogs)
        outState.putBoolean(K_EARLIER, includeEarlierSessions)
        outState.putBoolean(K_CONF, includeConfig)
        outState.putBoolean(K_IOSLOG, includeIosLog)
        outState.putBoolean(K_TOOL, includeToolAnalysis)
        outState.putBoolean(K_CHECKS, includeChecks)
        outState.putBoolean(K_REDACT, redactPersonalData)
        outState.putStringArrayList(K_ATT_URIS, ArrayList(attachments.map { it.uri.toString() }))
        outState.putStringArrayList(K_ATT_NAMES, ArrayList(attachments.map { it.name }))
        outState.putLongArray(K_ATT_SIZES, attachments.map { it.sizeBytes }.toLongArray())
    }

    private fun restoreUiState(s: Bundle) {
        includeLatestSession = s.getBoolean(K_LATEST, true)
        includeHelperLogs = s.getBoolean(K_HELPERS, true)
        includeEarlierSessions = s.getBoolean(K_EARLIER, false)
        includeConfig = s.getBoolean(K_CONF, true)
        includeIosLog = s.getBoolean(K_IOSLOG, true)
        includeToolAnalysis = s.getBoolean(K_TOOL, true)
        includeChecks = s.getBoolean(K_CHECKS, true)
        redactPersonalData = s.getBoolean(K_REDACT, true)
        val uris = s.getStringArrayList(K_ATT_URIS).orEmpty()
        val names = s.getStringArrayList(K_ATT_NAMES).orEmpty()
        val sizes = s.getLongArray(K_ATT_SIZES) ?: LongArray(0)
        attachments.clear()
        for (i in uris.indices) {
            val uri = Uri.parse(uris[i])
            val name = names.getOrNull(i) ?: "attachment"
            val size = sizes.getOrNull(i) ?: 0L
            attachments += OneiosBugReportJob.Attachment(uri, name, size)
        }
    }

    override fun onStart() {
        super.onStart()
        unsubscribeReport = OneiosBugReportJob.observe { render() }
        unsubscribeLogs = OneiosLogsJob.observeBy({ listOf(it.listing, it.list, it.noStage) }) { render() }
        if (OneiosLogsJob.state.list == null && !OneiosLogsJob.state.listing) {
            OneiosLogsJob.refresh(this)
        }
    }

    override fun onStop() {
        unsubscribeReport?.invoke()
        unsubscribeReport = null
        unsubscribeLogs?.invoke()
        unsubscribeLogs = null
        super.onStop()
    }

    override fun onDestroy() {
        saveExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun startExport() {
        if (OneiosBugReportJob.state.working) return
        val opts = OneiosBugReport.Options(
            title = titleEdit.text?.toString().orEmpty(),
            notes = notesEdit.text?.toString().orEmpty(),
            includeLatestSession = includeLatestSession,
            includeEarlierSessions = includeEarlierSessions,
            includeHelperLogs = includeHelperLogs,
            includeConfig = includeConfig,
            includeIosLog = includeIosLog,
            includeToolAnalysis = includeToolAnalysis,
            includeChecks = includeChecks,
            redactPersonalData = redactPersonalData,
        )
        OneiosBugReportJob.export(
            ctx = this,
            options = opts,
            header = OneiosLogsActivity.header(this),
            versions = OneiosLogsActivity.versions(this),
            attachments = attachments.toList(),
        )
    }

    private fun render() {
        if (isDestroyed) return
        val job = OneiosBugReportJob.state
        val logs = OneiosLogsJob.state
        val working = job.working
        val column = findViewById<LinearLayout>(R.id.oneios_column)
        val scroll = findViewById<NestedScrollView>(R.id.oneios_scroll)
        val at = scroll.scrollY
        column.removeAllViews()

        titleEdit.isEnabled = !working
        notesEdit.isEnabled = !working
        primaryButton.isEnabled = !working
        primarySpinner.visibility = if (working) View.VISIBLE else View.GONE
        primaryButton.setTextColor(if (working) ColorStateList.valueOf(Color.TRANSPARENT) else primaryColors)

        if (working) {
            val statusCard = PrebootCards.section(column, gap = false)
            PrebootCards.row(statusCard, getString(R.string.oneios_bug_working), job.progress)
            PrebootCards.row(statusCard, getString(R.string.oneios_logs_stop_share)) { OneiosBugReportJob.cancel() }
        }

        job.problem?.let { err ->
            val errCard = PrebootCards.section(column, gap = column.childCount > 0)
            PrebootCards.row(errCard, getString(R.string.oneios_bug_failed, err))
        }

        job.exported?.let { exp ->
            val card = PrebootCards.section(column, getString(R.string.oneios_bug_exported), gap = column.childCount > 0)
            val details = buildList {
                if ("redaction.txt" in exp.includedFiles) add(getString(R.string.oneios_bug_redacted_count, exp.redactedCount))
                exp.warnings.forEach { add("Note: $it") }
            }.joinToString("\n").takeIf { it.isNotEmpty() }
            PrebootCards.row(
                card,
                exp.fileName,
                listOfNotNull(
                    getString(R.string.oneios_bug_exported_summary, Units.bytes(exp.sizeBytes), exp.includedFiles.size),
                    details,
                ).joinToString("\n"),
            )
            PrebootCards.row(
                card,
                getString(R.string.oneios_bug_share_zip),
                getString(R.string.oneios_bug_share_zip_line),
                chevron = true,
            ) {
                OneiosLogsActivity.share(
                    this,
                    OneiosLogsJob.Shared(exp.zip, "application/zip", exp.fileName, exp.issueMarkdown),
                )
            }
            PrebootCards.row(
                card,
                getString(R.string.oneios_bug_save_zip),
                getString(R.string.oneios_bug_save_zip_line),
                chevron = true,
            ) {
                pendingSaveZip = exp.zip
                saveZip.launch(exp.fileName)
            }
            PrebootCards.row(
                card,
                getString(R.string.oneios_logs_copy_issue),
                getString(R.string.oneios_logs_copy_issue_line),
                chevron = true,
            ) {
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("OneiOS bug report", exp.issueMarkdown))
                Toast.makeText(this, R.string.oneios_logs_issue_copied, Toast.LENGTH_LONG).show()
            }
            PrebootCards.row(
                card,
                getString(R.string.oneios_bug_open_github),
                getString(R.string.oneios_bug_open_github_line, exp.issueRepo),
                chevron = true,
            ) {
                openGitHubIssues(exp.issueRepo, exp.issueTitle, exp.issueMarkdown)
            }
        }

        // What to include
        val includeCard = PrebootCards.section(column, getString(R.string.oneios_bug_include), gap = column.childCount > 0)
        val listedFiles = logs.list?.files.orEmpty()
        val latestSession = listedFiles.firstOrNull { it.id == OneiosLogs.SESSION }
        val earlierSessions = listedFiles.filter { it.id.startsWith("xnuhost-") }

        val latestSummary = if (latestSession != null) {
            getString(
                R.string.oneios_bug_inc_latest_line,
                "${Units.bytes(latestSession.bytes)} · ${OneiosLogsActivity.time(latestSession.modified)}",
            )
        } else {
            getString(R.string.oneios_bug_inc_latest_none)
        }
        toggleRow(
            includeCard,
            getString(R.string.oneios_bug_inc_latest),
            latestSummary,
            includeLatestSession,
            !working,
        ) { includeLatestSession = it }

        toggleRow(
            includeCard,
            getString(R.string.oneios_bug_inc_helpers),
            getString(R.string.oneios_bug_inc_helpers_line),
            includeHelperLogs,
            !working,
        ) { includeHelperLogs = it }

        val earlierSummary = if (earlierSessions.isNotEmpty()) {
            getString(
                R.string.oneios_bug_inc_earlier_line,
                earlierSessions.size,
                Units.bytes(earlierSessions.sumOf { it.bytes }),
            )
        } else {
            getString(R.string.oneios_bug_inc_earlier_none)
        }
        toggleRow(
            includeCard,
            getString(R.string.oneios_bug_inc_earlier),
            earlierSummary,
            includeEarlierSessions,
            !working,
        ) { includeEarlierSessions = it }

        toggleRow(
            includeCard,
            getString(R.string.oneios_bug_inc_conf),
            getString(R.string.oneios_bug_inc_conf_line),
            includeConfig,
            !working,
        ) { includeConfig = it }

        toggleRow(
            includeCard,
            getString(R.string.oneios_bug_inc_ioslog),
            getString(R.string.oneios_bug_inc_ioslog_line),
            includeIosLog,
            !working,
        ) { includeIosLog = it }

        toggleRow(
            includeCard,
            getString(R.string.oneios_bug_inc_tool),
            getString(R.string.oneios_bug_inc_tool_line),
            includeToolAnalysis,
            !working,
        ) { includeToolAnalysis = it }

        val checkCount = OneiosChecksJob.state.rows.size
        if (checkCount > 0) {
            toggleRow(
                includeCard,
                getString(R.string.oneios_bug_inc_checks),
                getString(R.string.oneios_bug_inc_checks_line, checkCount),
                includeChecks,
                !working,
            ) { includeChecks = it }
        }

        toggleRow(
            includeCard,
            getString(R.string.oneios_bug_inc_redact),
            getString(R.string.oneios_bug_inc_redact_line),
            redactPersonalData,
            !working,
        ) { redactPersonalData = it }

        // Extra user-selected attachments
        val extraCard = PrebootCards.section(column, getString(R.string.oneios_bug_extra))
        PrebootCards.row(
            extraCard,
            getString(R.string.oneios_bug_add_file),
            getString(
                R.string.oneios_bug_add_file_line,
                OneiosBugReport.MAX_USER_ATTACHMENTS,
                Units.bytes(OneiosBugReport.MAX_USER_ATTACHMENT_BYTES),
            ),
            chevron = true,
            enabled = !working,
        ) {
            pickAttachments.launch(arrayOf("*/*"))
        }
        for (att in attachments) {
            PrebootCards.row(
                extraCard,
                att.name,
                getString(R.string.oneios_bug_att_remove, Units.bytes(att.sizeBytes)),
                enabled = !working,
            ) {
                attachments.remove(att)
                render()
            }
        }

        // Device & build info preview
        val infoCard = PrebootCards.section(column, getString(R.string.oneios_bug_device_info))
        val versions = OneiosLogsActivity.versions(this)
        PrebootCards.row(
            infoCard,
            getString(R.string.oneios_bug_device_info),
            OneiosBugReport.versionLines(versions).joinToString("\n"),
        )

        scroll.post { scroll.scrollTo(0, at) }
    }

    private fun toggleRow(
        card: LinearLayout,
        title: CharSequence,
        summary: CharSequence,
        checked: Boolean,
        enabled: Boolean,
        onChanged: (Boolean) -> Unit,
    ) {
        val v = SwitchItemView(this)
        val previous = card.getChildAt(card.childCount - 1)
        v.showTopDivider = previous is SwitchItemView || previous is CardItemView
        v.title = title
        v.summaryOn = summary
        v.summaryOff = summary
        v.isChecked = checked
        v.isEnabled = enabled
        v.onCheckedChangedListener = { _: Int, isChecked: Boolean -> onChanged(isChecked) }
        v.contentDescription = "$title, $summary"
        card.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun addAttachments(uris: List<Uri>) {
        var totalBytes = attachments.sumOf { it.sizeBytes }
        for (uri in uris) {
            if (attachments.size >= OneiosBugReport.MAX_USER_ATTACHMENTS) {
                Toast.makeText(
                    this,
                    getString(R.string.oneios_bug_att_max, OneiosBugReport.MAX_USER_ATTACHMENTS),
                    Toast.LENGTH_LONG,
                ).show()
                break
            }
            if (attachments.any { it.uri == uri }) continue
            val (name, size) = queryDisplayNameAndSize(uri)
            if (OneiosBugReport.isForbiddenAttachmentName(name)) {
                Toast.makeText(this, R.string.oneios_bug_att_forbidden, Toast.LENGTH_LONG).show()
                continue
            }
            if (size > OneiosBugReport.MAX_USER_ATTACHMENT_BYTES) {
                Toast.makeText(
                    this,
                    getString(R.string.oneios_bug_att_too_big, name, Units.bytes(OneiosBugReport.MAX_USER_ATTACHMENT_BYTES)),
                    Toast.LENGTH_LONG,
                ).show()
                continue
            }
            if (totalBytes + size > OneiosBugReport.MAX_USER_ATTACHMENTS_TOTAL_BYTES) {
                Toast.makeText(
                    this,
                    getString(R.string.oneios_bug_att_total_big, Units.bytes(OneiosBugReport.MAX_USER_ATTACHMENTS_TOTAL_BYTES)),
                    Toast.LENGTH_LONG,
                ).show()
                break
            }
            attachments += OneiosBugReportJob.Attachment(uri, name, size)
            totalBytes += size
        }
        render()
    }

    private fun queryDisplayNameAndSize(uri: Uri): Pair<String, Long> {
        var name: String? = null
        var size = 0L
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si).coerceAtLeast(0L)
                }
            }
        }
        val cleanName = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "attachment"
        return cleanName to size
    }

    private fun copyZipToDocument(src: File, dst: Uri) {
        val app = applicationContext
        saveExecutor.execute {
            val ok = runCatching {
                check(src.isFile) { "zip file is gone" }
                app.contentResolver.openOutputStream(dst, "w")!!.use { out ->
                    src.inputStream().use { it.copyTo(out) }
                }
            }.isSuccess
            mainHandler.post {
                Toast.makeText(app, if (ok) R.string.oneios_bug_saved else R.string.oneios_bug_save_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openGitHubIssues(repo: String, title: String, body: String) {
        val url = OneiosBugReport.newIssueUrl(repo, title, body)
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.fix_no_app, Toast.LENGTH_LONG).show()
        }
    }

    private class CreateZipDocument : ActivityResultContract<String, Uri?>() {
        override fun createIntent(context: Context, input: String): Intent =
            Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_TITLE, input)

        override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
            if (resultCode == Activity.RESULT_OK) intent?.data else null
    }

    companion object {
        private const val K_LATEST = "bug_latest"
        private const val K_HELPERS = "bug_helpers"
        private const val K_EARLIER = "bug_earlier"
        private const val K_CONF = "bug_conf"
        private const val K_IOSLOG = "bug_ioslog"
        private const val K_TOOL = "bug_tool"
        private const val K_CHECKS = "bug_checks"
        private const val K_REDACT = "bug_redact"
        private const val K_ATT_URIS = "bug_att_uris"
        private const val K_ATT_NAMES = "bug_att_names"
        private const val K_ATT_SIZES = "bug_att_sizes"

        fun intent(ctx: Context): Intent = Intent(ctx, OneiosBugReportActivity::class.java)
    }
}
