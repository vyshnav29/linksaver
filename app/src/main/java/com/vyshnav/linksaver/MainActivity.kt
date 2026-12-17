package com.vyshnav.linksaver

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var urlBox: EditText
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        urlBox = findViewById(R.id.url)
        logView = findViewById(R.id.log)

        findViewById<Button>(R.id.paste).setOnClickListener { pasteFromClipboard(force = true) }
        findViewById<Button>(R.id.download).setOnClickListener {
            val url = Links.extract(urlBox.text.toString())
            if (url == null) {
                Toast.makeText(this, "Paste an Instagram, X or Reddit link first", Toast.LENGTH_SHORT).show()
            } else {
                DownloadService.start(this, url)
                urlBox.setText("")
                Toast.makeText(this, "Downloading…", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<Button>(R.id.instagram).setOnClickListener {
            if (InstagramLoginActivity.isLoggedIn(this)) {
                InstagramLoginActivity.logout(this)
                Toast.makeText(this, "Logged out of Instagram", Toast.LENGTH_SHORT).show()
                updateRedditButton()
            } else {
                startActivity(android.content.Intent(this, InstagramLoginActivity::class.java))
            }
        }
        findViewById<Button>(R.id.reddit).setOnClickListener {
            if (RedditLoginActivity.isLoggedIn(this)) {
                RedditLoginActivity.logout(this)
                Toast.makeText(this, "Logged out of Reddit", Toast.LENGTH_SHORT).show()
                updateRedditButton()
            } else {
                startActivity(android.content.Intent(this, RedditLoginActivity::class.java))
            }
        }
        findViewById<Button>(R.id.update).setOnClickListener {
            DownloadService.updateEngine(this)
            Toast.makeText(this, "Updating…", Toast.LENGTH_SHORT).show()
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onResume() {
        super.onResume()
        renderLog()
        updateRedditButton()
        DownloadService.onLog = { renderLog() }
    }

    override fun onPause() {
        super.onPause()
        DownloadService.onLog = null
    }

    // Android only lets apps read the clipboard once the window has focus.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) pasteFromClipboard(force = false)
    }

    private fun pasteFromClipboard(force: Boolean) {
        if (!force && urlBox.text.isNotBlank()) return
        val cm = getSystemService(ClipboardManager::class.java)
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        val url = Links.extract(text)
        if (url != null && (force || Links.isSupported(url))) urlBox.setText(url)
        else if (force) Toast.makeText(this, "No link on the clipboard", Toast.LENGTH_SHORT).show()
    }

    private fun updateRedditButton() {
        findViewById<Button>(R.id.reddit).text =
            if (RedditLoginActivity.isLoggedIn(this)) "Reddit: logged in ✓ (tap to log out)" else "Log in to Reddit"
        findViewById<Button>(R.id.instagram).text =
            if (InstagramLoginActivity.isLoggedIn(this)) "Instagram: logged in ✓ (tap to log out)" else "Log in to Instagram"
    }

    private fun renderLog() {
        logView.text = if (DownloadService.log.isEmpty()) "Nothing yet." else DownloadService.log.joinToString("\n")
    }
}
