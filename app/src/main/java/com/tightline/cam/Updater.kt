package com.tightline.cam

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Checks the GitHub repo this APK was built from for a newer release. */
object Updater {
    fun check(act: Activity, manual: Boolean) {
        val repo = BuildConfig.GITHUB_REPO
        if (repo.isBlank()) {
            if (manual) Toast.makeText(act, "Updates work once the app is built on GitHub", Toast.LENGTH_LONG).show()
            return
        }
        Thread {
            try {
                val c = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 8000
                c.setRequestProperty("Accept", "application/vnd.github+json")
                val body = c.inputStream.bufferedReader().use { it.readText() }
                val j = JSONObject(body)
                val tag = j.optString("tag_name")
                val latest = tag.substringAfterLast('.').toIntOrNull() ?: 0
                var found: String? = null
                val assets = j.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.optString("name").endsWith(".apk")) { found = a.optString("browser_download_url"); break }
                    }
                }
                val apkUrl = found
                act.runOnUiThread {
                    if (act.isFinishing) return@runOnUiThread
                    if (latest > BuildConfig.VERSION_CODE && apkUrl != null) {
                        AlertDialog.Builder(act)
                            .setTitle("Update available")
                            .setMessage("$tag is ready (you have ${BuildConfig.VERSION_NAME}).\n\nIt downloads in your browser. Open it and tap Install. Your videos are in the gallery and are not affected.")
                            .setPositiveButton("Update") { _, _ -> act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl))) }
                            .setNegativeButton("Later", null)
                            .show()
                    } else if (manual) {
                        Toast.makeText(act, "You're up to date (${BuildConfig.VERSION_NAME}) ✓", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                if (manual) act.runOnUiThread {
                    Toast.makeText(act, "Couldn't check for updates (no internet?)", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }
}
