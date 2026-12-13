package com.exyvolt.app.ui

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.exyvolt.app.core.ShareFileNames
import java.io.File

/** One-shot request emitted by [KernelViewModel] to open Android's Sharesheet for a staged file. */
internal data class SharePayload(
    val file: File,
    val mimeType: String,
    val chooserTitle: String,
    val subject: String
)

/**
 * Stages `.txt` logs and `.png` cards under `cacheDir/share/` and opens Android's native Sharesheet
 * via [FileProvider] with `EXTRA_STREAM` + `ClipData` previews and read-URI permissions.
 */
internal object ShareFiles {
    const val MIME_TEXT = "text/plain"
    const val MIME_CSV = "text/csv"
    const val MIME_PNG = "image/png"
    private const val SHARE_SUBDIR = "share"
    private const val MAX_AGE_MS = 24L * 3600_000L
    private const val KEEP_NEWEST = 16

    fun shareDir(context: Context): File =
        File(context.cacheDir, SHARE_SUBDIR).apply { mkdirs() }

    /**
     * Removes stale files older than 24 h (while always preserving the [KEEP_NEWEST] most recent
     * files and [keep]) so receiving apps never lose read access while still uploading or saving.
     */
    fun pruneStale(dir: File, keep: File? = null, nowMs: Long = System.currentTimeMillis()) {
        val files = dir.listFiles()?.filter { it.isFile && it != keep } ?: return
        val byNewest = files.sortedByDescending { it.lastModified() }
        byNewest.drop(KEEP_NEWEST).forEach { runCatching { it.delete() } }
        byNewest.take(KEEP_NEWEST).forEach { f ->
            if (nowMs - f.lastModified() > MAX_AGE_MS) runCatching { f.delete() }
        }
    }

    /** Writes [content] (UTF-8) to a sanitized `.txt` file under `cacheDir/share/`. */
    fun stageTextFile(context: Context, fileName: String, content: String): File {
        val dir = shareDir(context)
        val target = File(dir, ShareFileNames.sanitize(fileName, "txt", fallbackBase = "exyvolt-log"))
        target.writeText(content, Charsets.UTF_8)
        pruneStale(dir, keep = target)
        return target
    }

    /** Writes [content] (UTF-8) to a sanitized `.csv` file under `cacheDir/share/`. */
    fun stageCsvFile(context: Context, fileName: String, content: String): File {
        val dir = shareDir(context)
        val target = File(dir, ShareFileNames.sanitize(fileName, "csv", fallbackBase = "exyvolt-session"))
        target.writeText(content, Charsets.UTF_8)
        pruneStale(dir, keep = target)
        return target
    }

    /** Allocates a sanitized `.png` output file path under `cacheDir/share/`. */
    fun allocatePngFile(context: Context, fileName: String): File {
        val dir = shareDir(context)
        val target = File(dir, ShareFileNames.sanitize(fileName, "png", fallbackBase = "ExyVolt_Card"))
        pruneStale(dir, keep = target)
        return target
    }

    /**
     * Opens the Android Sharesheet (`Intent.createChooser`) for [payload]. Attaches both
     * `EXTRA_STREAM` and `ClipData.newRawUri` so Android 14+ shows the `.txt` filename or `.png`
     * thumbnail preview and grants `FLAG_GRANT_READ_URI_PERMISSION` to every target app.
     */
    fun launchShareSheet(context: Context, payload: SharePayload): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", payload.file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = payload.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, payload.subject)
            putExtra(Intent.EXTRA_TITLE, payload.file.name)
            clipData = ClipData.newRawUri(payload.file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, payload.chooserTitle).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        true
    }.getOrDefault(false)
}
