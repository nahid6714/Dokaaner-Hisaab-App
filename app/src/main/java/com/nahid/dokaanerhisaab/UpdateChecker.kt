package com.nahid.dokaanerhisaab

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.URL
import kotlin.concurrent.thread

/**
 * In-app auto-update: checks version.json in the public repo on launch,
 * offers the new APK, downloads it and opens the installer.
 * Every release bumps versionCode in the app AND in version.json.
 */
object UpdateChecker {
    private const val VERSION_URL =
        "https://raw.githubusercontent.com/nahid6714/Dokaaner-Hisaab-App/main/version.json"

    fun check(activity: Activity) {
        thread(isDaemon = true) {
            try {
                val text = URL(VERSION_URL).openStream().bufferedReader().use { it.readText() }
                val json = JSONObject(text)
                val remoteCode = json.optInt("versionCode", 0)
                if (remoteCode > BuildConfig.VERSION_CODE) {
                    val name = json.optString("versionName", "")
                    val apkUrl = json.optString("apkUrl", "")
                    val notes = json.optString("notes", "")
                    if (apkUrl.isNotEmpty()) {
                        activity.runOnUiThread {
                            if (!activity.isFinishing && !activity.isDestroyed) {
                                showDialog(activity, name, notes, apkUrl)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // No network / no update: stay silent.
            }
        }
    }

    private fun showDialog(activity: Activity, name: String, notes: String, apkUrl: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        try {
        AlertDialog.Builder(activity)
            .setTitle("নতুন আপডেট এসেছে ($name)")
            .setMessage(notes.ifEmpty { "নতুন সংস্করণ ডাউনলোড করে ইনস্টল করবে?" })
            .setPositiveButton("আপডেট করো") { _, _ -> download(activity, apkUrl) }
            .setNegativeButton("পরে", null)
            .show()
        } catch (_: Exception) { }
    }

    private fun download(activity: Activity, apkUrl: String) {
        val dir = File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "updates")
        dir.mkdirs()
        val target = File(dir, "dokaaner-hisaab-update.apk")
        if (target.exists()) target.delete()

        val request = DownloadManager.Request(Uri.parse(apkUrl))
            .setTitle("দোকানের হিসাব আপডেট")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationUri(Uri.fromFile(target))
        val dm = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val downloadId = try { dm.enqueue(request) } catch (_: Exception) { return }
        showProgress(activity, dm, downloadId)

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
                if (id == downloadId) {
                    try {
                        activity.unregisterReceiver(this)
                    } catch (_: Exception) {
                    }
                    install(activity, target)
                }
            }
        }
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            activity.registerReceiver(receiver, filter)
        }
    }

    private fun showProgress(activity: Activity, dm: DownloadManager, downloadId: Long) {
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
        }
        val label = TextView(activity).apply { text = "আপডেট ডাউনলোড হচ্ছে… ০%" }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 32, 64, 16)
            addView(label)
            addView(bar)
        }
        val dialog = try {
            if (activity.isFinishing || activity.isDestroyed) return
            AlertDialog.Builder(activity)
                .setTitle("আপডেট ডাউনলোড")
                .setView(box)
                .setCancelable(false)
                .show()
        } catch (_: Exception) { return }
        thread(isDaemon = true) {
            var done = false
            while (!done) {
                try {
                    val cursor = dm.query(DownloadManager.Query().setFilterById(downloadId))
                    if (cursor != null && cursor.moveToFirst()) {
                        val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                        val got = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                        val pct = if (total > 0) (got * 100 / total).toInt() else -1
                        activity.runOnUiThread {
                            if (pct >= 0 && !activity.isDestroyed) {
                                bar.isIndeterminate = false
                                bar.progress = pct
                                label.text = "আপডেট ডাউনলোড হচ্ছে… $pct%"
                            }
                        }
                        if (status == DownloadManager.STATUS_SUCCESSFUL || status == DownloadManager.STATUS_FAILED) done = true
                    } else done = true
                    cursor?.close()
                } catch (_: Exception) { done = true }
                if (!done) Thread.sleep(300)
            }
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    try { dialog.dismiss() } catch (_: Exception) { }
                }
            }
        }
    }

    private fun install(activity: Activity, apk: File) {
        if (!apk.exists() || activity.isFinishing || activity.isDestroyed) return
        try {
        val uri = FileProvider.getUriForFile(
            activity, "${activity.packageName}.fileprovider", apk
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activity.startActivity(intent)
        } catch (_: Exception) { }
    }
}
