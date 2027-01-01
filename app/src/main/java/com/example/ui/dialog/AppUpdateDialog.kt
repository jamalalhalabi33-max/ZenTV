package com.example.ui.dialog

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.example.BuildConfig
import com.example.R
import com.example.data.update.AppUpdateInfo
import com.example.data.update.AppUpdateStorage
import com.example.data.update.ChunkedApkDownloader
import com.example.data.update.GitHubReleaseUpdater
import com.example.ui.util.FocusUtils
import com.example.ui.util.MobileScreenHelper
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Minimal bottom-sheet popup for downloading and installing GitHub Releases in-app
 * (no WebView or external browser) using [ChunkedApkDownloader] and [AppUpdateStorage].
 *
 * Uses exact [StarterTabPickerDialog] positioning, sizing, and GPU-composited slide animations
 * (`Theme_ZenTV_SheetDialog`) across TV, mobile portrait, and mobile landscape.
 */
class AppUpdateDialog(
    private val context: Context,
    private val updateInfo: AppUpdateInfo,
    private val currentVersionName: String = BuildConfig.VERSION_NAME,
    private val downloaderFactory: (Context) -> ChunkedApkDownloader = { ChunkedApkDownloader(it) },
    private val installerLauncher: (Context, File) -> ChunkedApkDownloader.InstallLaunchResult =
        { ctx, file -> ChunkedApkDownloader.launchApkInstaller(ctx, file) },
    private val onDownloadLaunched: (AppUpdateInfo) -> Unit = {},
    private val onDismissed: () -> Unit = {}
) {
    private val dialog: Dialog = Dialog(context, R.style.Theme_ZenTV_SheetDialog)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val downloader: ChunkedApkDownloader = downloaderFactory(context)

    private val rootView: View
    private val tvTitle: TextView
    private val summaryCard: View
    private val iconBox: View
    private val tvVersions: TextView
    private val tvSize: TextView
    private val progressBar: ProgressBar
    private val footerRow: View
    private val btnCancel: Button
    private val btnPrimary: Button

    @Volatile
    private var targetApkFile: File = File(
        runCatching { File(context.filesDir, AppUpdateStorage.FOLDER_NAME) }
            .getOrElse { File(context.cacheDir, AppUpdateStorage.FOLDER_NAME) },
        AppUpdateStorage.buildApkFileName(updateInfo.versionName, updateInfo.isLogEdition)
    )
    @Volatile
    private var readyApkFile: File? = null
    @Volatile
    private var storageResolved: Boolean = false
    private val initialProbeLatch = CountDownLatch(1)
    private var currentState: ChunkedApkDownloader.ProgressState = ChunkedApkDownloader.ProgressState(
        status = ChunkedApkDownloader.Status.IDLE,
        downloadedBytes = 0L,
        totalBytes = updateInfo.assetSizeBytes,
        targetFile = targetApkFile
    )
    @Volatile
    private var isDismissed = false
    private var unregisterOrientation: (() -> Unit)? = null

    private val primaryColor = ContextCompat.getColor(context, R.color.zen_text_primary)
    private val secondaryColor = ContextCompat.getColor(context, R.color.zen_text_secondary)
    private val dangerColor = ContextCompat.getColor(context, R.color.zen_danger)

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_app_update, null)
        rootView = view
        dialog.setContentView(view)

        tvTitle = view.findViewById(R.id.tv_update_dialog_title)
        summaryCard = view.findViewById(R.id.ll_update_summary_card)
        iconBox = view.findViewById(R.id.fl_update_icon_box)
        tvVersions = view.findViewById(R.id.tv_update_versions)
        tvSize = view.findViewById(R.id.tv_update_size)
        progressBar = view.findViewById(R.id.pb_update_progress)
        footerRow = view.findViewById(R.id.ll_update_footer)
        btnCancel = view.findViewById(R.id.btn_update_cancel)
        btnPrimary = view.findViewById(R.id.btn_update_download)

        val localLabel = "v${GitHubReleaseUpdater.normalizeVersionString(currentVersionName)}"
        val remoteLabel = "v${updateInfo.versionName}"
        tvVersions.text = "$localLabel  \u2192  $remoteLabel"

        FocusUtils.applyFocusHighlight(btnCancel, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnCancel, pressScale = 0.96f)
        FocusUtils.applyDpadPressFeedback(btnCancel, pressFactor = 0.96f)

        FocusUtils.applyFocusHighlight(btnPrimary, scale = 1.0f, elevationDp = 0f)
        FocusUtils.applyPressFeedback(btnPrimary, pressScale = 0.96f)
        FocusUtils.applyDpadPressFeedback(btnPrimary, pressFactor = 0.96f)

        btnCancel.setOnClickListener {
            if (currentState.status == ChunkedApkDownloader.Status.DOWNLOADING ||
                currentState.status == ChunkedApkDownloader.Status.PREPARING
            ) {
                downloader.pauseOrCancel()
            }
            dialog.dismiss()
        }

        btnPrimary.setOnClickListener {
            when (currentState.status) {
                ChunkedApkDownloader.Status.IDLE,
                ChunkedApkDownloader.Status.PAUSED,
                ChunkedApkDownloader.Status.FAILED -> startOrResumeDownload()
                ChunkedApkDownloader.Status.PREPARING,
                ChunkedApkDownloader.Status.DOWNLOADING -> pauseDownload()
                ChunkedApkDownloader.Status.COMPLETED -> installDownloadedApk()
            }
        }

        applySpec()
        wireButtonFocus()
        renderState(currentState)
        startAsyncStorageProbe()

        dialog.setOnDismissListener {
            unregisterOrientation?.invoke()
            unregisterOrientation = null
            isDismissed = true
            initialProbeLatch.countDown()
            if (currentState.status == ChunkedApkDownloader.Status.DOWNLOADING ||
                currentState.status == ChunkedApkDownloader.Status.PREPARING
            ) {
                runCatching { downloader.pauseOrCancel() }
            }
            runCatching { ioExecutor.shutdownNow() }
            mainHandler.removeCallbacksAndMessages(null)
            onDismissed()
        }
    }

    private fun executeOnIo(task: () -> Unit): Boolean {
        if (isDismissed || ioExecutor.isShutdown) return false
        return runCatching {
            ioExecutor.execute {
                if (!isDismissed) {
                    runCatching(task).onFailure { err ->
                        Log.w("ZenTV", "AppUpdateDialog background task failed: ${err.message}")
                    }
                }
            }
            true
        }.getOrDefault(false)
    }

    private fun resolveStorageIfNeeded(): File {
        if (!storageResolved) {
            val resolvedTarget = runCatching { AppUpdateStorage.resolveTargetApkFile(context, updateInfo) }
                .getOrDefault(targetApkFile)
            val resolvedReady = runCatching { AppUpdateStorage.findVerifiedReadyApk(context, updateInfo) }
                .getOrNull()
            targetApkFile = resolvedTarget
            readyApkFile = resolvedReady
            storageResolved = true
        }
        return targetApkFile
    }

    private fun startAsyncStorageProbe() {
        val scheduled = executeOnIo {
            try {
                val target = resolveStorageIfNeeded()
                val probeState = computeInitialState(target, readyApkFile)
                if (!isDismissed) {
                    mainHandler.post {
                        if (!isDismissed && currentState.status == ChunkedApkDownloader.Status.IDLE) {
                            renderState(probeState)
                        }
                    }
                }
            } finally {
                initialProbeLatch.countDown()
            }
        }
        if (!scheduled) {
            initialProbeLatch.countDown()
        }
    }

    private fun computeInitialState(target: File, ready: File?): ChunkedApkDownloader.ProgressState {
        if (ready != null) {
            val size = ready.length()
            return ChunkedApkDownloader.ProgressState(
                status = ChunkedApkDownloader.Status.COMPLETED,
                downloadedBytes = size,
                totalBytes = size,
                targetFile = ready
            )
        }
        val resumable = runCatching { downloader.readResumableProgress(target) }.getOrNull()
        if (resumable != null) {
            return resumable
        }
        return ChunkedApkDownloader.ProgressState(
            status = ChunkedApkDownloader.Status.IDLE,
            downloadedBytes = 0L,
            totalBytes = updateInfo.assetSizeBytes,
            targetFile = target
        )
    }

    private fun startOrResumeDownload() {
        val url = updateInfo.assetDownloadUrl.trim()
        if (url.isEmpty() || isDismissed) return
        renderState(
            currentState.copy(
                status = ChunkedApkDownloader.Status.PREPARING,
                errorMessage = null
            )
        )
        val started = executeOnIo {
            val target = resolveStorageIfNeeded()
            val finalState = downloader.download(
                downloadUrl = url,
                targetApkFile = target,
                expectedSizeBytes = updateInfo.assetSizeBytes
            ) { progress ->
                if (!isDismissed) {
                    mainHandler.post {
                        if (!isDismissed) renderState(progress)
                    }
                }
            }
            if (!isDismissed) {
                mainHandler.post {
                    if (!isDismissed) {
                        if (finalState.status == ChunkedApkDownloader.Status.COMPLETED) {
                            readyApkFile = finalState.targetFile ?: target
                        }
                        renderState(finalState)
                    }
                }
            }
        }
        if (!started && !isDismissed) {
            renderState(
                currentState.copy(
                    status = ChunkedApkDownloader.Status.FAILED,
                    errorMessage = context.getString(R.string.update_dialog_failed)
                )
            )
        }
    }

    private fun pauseDownload() {
        runCatching { downloader.pauseOrCancel() }
    }

    private fun installDownloadedApk() {
        if (isDismissed) return
        val file = readyApkFile ?: currentState.targetFile ?: targetApkFile
        val res = runCatching { installerLauncher(context, file) }
            .onFailure { err ->
                Log.w("ZenTV", "AppUpdateDialog installer launch failed: ${err.message}")
            }
            .getOrDefault(ChunkedApkDownloader.InstallLaunchResult.FAILED)
        if (res == ChunkedApkDownloader.InstallLaunchResult.LAUNCHED && !isDismissed) {
            runCatching { dialog.dismiss() }
            onDownloadLaunched(updateInfo)
        }
    }

    private fun renderState(state: ChunkedApkDownloader.ProgressState) {
        if (isDismissed) return
        currentState = state
        when (state.status) {
            ChunkedApkDownloader.Status.IDLE -> {
                tvTitle.text = context.getString(R.string.update_dialog_title)
                progressBar.visibility = View.GONE
                val formattedSize = GitHubReleaseUpdater.formatByteSize(updateInfo.assetSizeBytes)
                if (formattedSize.isNotEmpty()) {
                    tvSize.text = formattedSize
                    tvSize.setTextColor(secondaryColor)
                    tvSize.visibility = View.VISIBLE
                } else {
                    tvSize.visibility = View.GONE
                }
                btnPrimary.text = context.getString(R.string.update_dialog_action_download)
            }
            ChunkedApkDownloader.Status.PREPARING -> {
                tvTitle.text = context.getString(R.string.update_dialog_title)
                progressBar.visibility = View.VISIBLE
                if (state.totalBytes > 0L && state.downloadedBytes > 0L) {
                    progressBar.isIndeterminate = false
                    progressBar.progress = state.percent
                    tvSize.text = "${state.percent}%"
                    tvSize.visibility = View.VISIBLE
                } else {
                    progressBar.isIndeterminate = true
                    tvSize.visibility = View.GONE
                }
                tvSize.setTextColor(secondaryColor)
                btnPrimary.text = context.getString(R.string.update_dialog_action_pause)
            }
            ChunkedApkDownloader.Status.DOWNLOADING -> {
                tvTitle.text = context.getString(R.string.update_dialog_title)
                progressBar.visibility = View.VISIBLE
                if (state.totalBytes > 0L) {
                    progressBar.isIndeterminate = false
                    progressBar.progress = state.percent
                    tvSize.text = "${state.percent}%"
                } else {
                    progressBar.isIndeterminate = true
                    tvSize.text = GitHubReleaseUpdater.formatByteSize(state.downloadedBytes)
                }
                tvSize.setTextColor(primaryColor)
                tvSize.visibility = if (tvSize.text.isNotEmpty()) View.VISIBLE else View.GONE
                btnPrimary.text = context.getString(R.string.update_dialog_action_pause)
            }
            ChunkedApkDownloader.Status.PAUSED -> {
                tvTitle.text = context.getString(R.string.update_dialog_title)
                progressBar.visibility = View.VISIBLE
                progressBar.isIndeterminate = false
                progressBar.progress = state.percent
                if (state.totalBytes > 0L && state.downloadedBytes > 0L) {
                    tvSize.text = "${state.percent}%"
                    tvSize.setTextColor(secondaryColor)
                    tvSize.visibility = View.VISIBLE
                } else {
                    tvSize.visibility = View.GONE
                }
                btnPrimary.text = context.getString(R.string.update_dialog_action_resume)
            }
            ChunkedApkDownloader.Status.COMPLETED -> {
                tvTitle.text = context.getString(R.string.update_dialog_title_ready)
                progressBar.visibility = View.VISIBLE
                progressBar.isIndeterminate = false
                progressBar.progress = 100
                val sizeStr = GitHubReleaseUpdater.formatByteSize(
                    state.totalBytes.takeIf { it > 0L } ?: updateInfo.assetSizeBytes
                )
                if (sizeStr.isNotEmpty()) {
                    tvSize.text = sizeStr
                    tvSize.setTextColor(secondaryColor)
                    tvSize.visibility = View.VISIBLE
                } else {
                    tvSize.visibility = View.GONE
                }
                btnPrimary.text = context.getString(R.string.update_dialog_action_install)
            }
            ChunkedApkDownloader.Status.FAILED -> {
                tvTitle.text = context.getString(R.string.update_dialog_title)
                progressBar.visibility = if (state.downloadedBytes > 0L) View.VISIBLE else View.GONE
                progressBar.isIndeterminate = false
                progressBar.progress = state.percent
                tvSize.text = context.getString(R.string.update_dialog_failed)
                tvSize.setTextColor(dangerColor)
                tvSize.visibility = View.VISIBLE
                btnPrimary.text = context.getString(R.string.update_dialog_action_resume)
            }
        }
    }

    internal fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        if (!dialog.isShowing || isDismissed) return
        applySpec(newConfig)
        prepareWindowBeforeShow(newConfig)
        dialog.window?.let { MobileScreenHelper.applyImmersiveFullscreen(it, context) }
    }

    private fun applySpec(config: android.content.res.Configuration? = null) {
        val spec = ZenDialogSpec.of(context, config)
        val px: (Float) -> Int = { ZenDialogSpec.dp(context, it) }
        val pad = px(spec.paddingDp)
        val ctrlH = px(maxOf(spec.controlHeightDp, 48f))
        val btnMinW = px(spec.footerBtnMinWidthDp)
        val btnGap = px(spec.footerBtnGapDp)
        val iconSize = px(spec.sourceCardIconSizeDp)
        val iconPad = px(spec.sourceCardIconPadDp)

        rootView.setPadding(pad, pad, pad, pad)
        tvTitle.textSize = spec.formTitleSizeSp

        (summaryCard.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin =
            px(spec.headerToContentDp)
        iconBox.layoutParams?.let { lp ->
            lp.width = iconSize
            lp.height = iconSize
            iconBox.layoutParams = lp
        }
        iconBox.setPadding(iconPad, iconPad, iconPad, iconPad)

        tvVersions.textSize = if (spec.isMobileLandscape) 13.5f else 14.5f
        tvSize.textSize = if (spec.isMobileLandscape) 11.5f else 12.5f

        (footerRow.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = px(spec.footerTopGapDp)

        btnCancel.apply {
            minWidth = btnMinW
            minimumWidth = btnMinW
            textSize = spec.buttonTextSizeSp
            (layoutParams as? ViewGroup.MarginLayoutParams)?.height = ctrlH
        }
        btnPrimary.apply {
            minWidth = btnMinW
            minimumWidth = btnMinW
            textSize = spec.buttonTextSizeSp
            (layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                height = ctrlH
                marginStart = btnGap
            }
        }
    }

    private fun wireButtonFocus() {
        val isRtl = rootView.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val leftBtn = if (isRtl) btnPrimary else btnCancel
        val rightBtn = if (isRtl) btnCancel else btnPrimary

        leftBtn.nextFocusLeftId = leftBtn.id
        leftBtn.nextFocusRightId = rightBtn.id
        leftBtn.nextFocusUpId = leftBtn.id
        leftBtn.nextFocusDownId = leftBtn.id

        rightBtn.nextFocusLeftId = leftBtn.id
        rightBtn.nextFocusRightId = rightBtn.id
        rightBtn.nextFocusUpId = rightBtn.id
        rightBtn.nextFocusDownId = rightBtn.id

        val keyGuard = View.OnKeyListener { v, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@OnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> true
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (v === rightBtn) leftBtn.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (v === leftBtn) rightBtn.requestFocus()
                    true
                }
                else -> false
            }
        }
        btnCancel.setOnKeyListener(keyGuard)
        btnPrimary.setOnKeyListener(keyGuard)
    }

    private fun prepareWindowBeforeShow(config: android.content.res.Configuration? = null) {
        val spec = ZenDialogSpec.of(context, config)
        val (_, screenH) = ZenDialogSpec.effectiveDisplaySizePx(context, config)
        val bottomMarginPx = ZenDialogSpec.dp(context, 16f)
        val targetWidth = ZenDialogSpec.computeDialogWidthPx(context, spec.maxWidthDp, config)
        val maxHeight = ((screenH * 0.88f).toInt() - bottomMarginPx).coerceAtLeast(1)
        val cfgDir = (config ?: context.resources.configuration).layoutDirection

        dialog.window?.let { window ->
            window.decorView.layoutDirection = cfgDir
            rootView.layoutDirection = cfgDir
            rootView.measure(
                View.MeasureSpec.makeMeasureSpec(targetWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val targetHeight = if (rootView.measuredHeight > maxHeight) {
                maxHeight
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
            val attrs = window.attributes
            val targetGravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            if (attrs.gravity != targetGravity || attrs.y != bottomMarginPx) {
                window.setGravity(targetGravity)
                window.attributes = attrs.apply {
                    y = bottomMarginPx
                }
            }
            window.setLayout(targetWidth, targetHeight)
        }
    }

    fun isShowing(): Boolean = dialog.isShowing

    fun getDialogForTest(): Dialog = dialog

    fun getCurrentStatusForTest(): ChunkedApkDownloader.Status = currentState.status

    internal fun awaitStorageProbeForTest(timeoutMs: Long = 2_000L): Boolean =
        runCatching { initialProbeLatch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)

    fun show() {
        if (isDismissed) return
        val hostActivity = context as? Activity
        if (hostActivity != null && (hostActivity.isFinishing || hostActivity.isDestroyed)) return
        runCatching {
            dialog.create()
            prepareWindowBeforeShow(null)
            dialog.show()
            dialog.window?.let { MobileScreenHelper.applyImmersiveFullscreen(it, context) }
            unregisterOrientation?.invoke()
            unregisterOrientation = ZenDialogSpec.registerActiveDialog(dialog, ownerKey = this) { newConfig ->
                onConfigurationChanged(newConfig)
            }
            btnPrimary.post {
                if (!isDismissed && dialog.isShowing) {
                    btnPrimary.requestFocus()
                }
            }
        }.onFailure { err ->
            Log.w("ZenTV", "AppUpdateDialog show failed safely: ${err.message}")
            isDismissed = true
            initialProbeLatch.countDown()
            runCatching { ioExecutor.shutdownNow() }
            mainHandler.removeCallbacksAndMessages(null)
            onDismissed()
        }
    }
}
