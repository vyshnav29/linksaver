package com.vyshnav.linksaver

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import java.io.File

/**
 * Opens Instagram's own login page. Your password goes only to instagram.com;
 * the app just keeps Instagram's login cookie on this phone so it can read posts as you.
 */
class InstagramLoginActivity : Activity() {

    companion object {
        private const val PREFS = "instagram"

        fun cookie(ctx: Context): String? =
            ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getString("cookie", null)

        fun userAgent(ctx: Context): String =
            ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getString("ua", null)
                ?: WebSettings.getDefaultUserAgent(ctx).replace("; wv", "")

        fun isLoggedIn(ctx: Context) = cookie(ctx)?.contains("sessionid=") == true

        fun csrf(ctx: Context): String? =
            cookie(ctx)?.split(";")?.map { it.trim() }?.firstOrNull { it.startsWith("csrftoken=") }?.substringAfter("=")

        /** Netscape cookie file so yt-dlp can use the same login. */
        fun cookieFile(ctx: Context): File? {
            val c = cookie(ctx) ?: return null
            val f = File(ctx.cacheDir, "ig_cookies.txt")
            val expiry = System.currentTimeMillis() / 1000 + 365L * 24 * 3600
            val lines = c.split(";").map { it.trim() }.filter { it.contains("=") }.map {
                ".instagram.com\tTRUE\t/\tTRUE\t$expiry\t${it.substringBefore("=")}\t${it.substringAfter("=")}"
            }
            f.writeText("# Netscape HTTP Cookie File\n" + lines.joinToString("\n") + "\n")
            return f
        }

        fun logout(ctx: Context) {
            ctx.getSharedPreferences(PREFS, MODE_PRIVATE).edit().clear().apply()
            File(ctx.cacheDir, "ig_cookies.txt").delete()
            val cm = CookieManager.getInstance()
            cm.getCookie("https://www.instagram.com")?.split(";")?.forEach {
                cm.setCookie("https://www.instagram.com", it.trim().substringBefore("=") + "=; Max-Age=0")
            }
            cm.flush()
        }
    }

    private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Log in to Instagram"
        val web = WebView(this)
        setContentView(web)
        val ua = WebSettings.getDefaultUserAgent(this).replace("; wv", "")
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.userAgentString = ua
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) = checkLogin(ua)
        }
        web.loadUrl("https://www.instagram.com/accounts/login/")
    }

    private fun checkLogin(ua: String) {
        if (done) return
        val c = CookieManager.getInstance().getCookie("https://www.instagram.com") ?: return
        if (c.contains("sessionid=")) {
            done = true
            CookieManager.getInstance().flush()
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("cookie", c).putString("ua", ua).apply()
            Toast.makeText(this, "Logged in to Instagram", Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
