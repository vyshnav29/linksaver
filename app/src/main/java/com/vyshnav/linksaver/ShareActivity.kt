package com.vyshnav.linksaver

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/** Invisible screen that receives links from the Share menu and hands them to the downloader. */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = listOfNotNull(
            intent?.getStringExtra(Intent.EXTRA_TEXT),
            intent?.getStringExtra(Intent.EXTRA_SUBJECT)
        ).joinToString(" ")
        val url = Links.extract(text)
        if (url == null) {
            Toast.makeText(this, "No link found in what you shared", Toast.LENGTH_LONG).show()
        } else {
            DownloadService.start(this, url)
            Toast.makeText(this, "Downloading… check the notification", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
