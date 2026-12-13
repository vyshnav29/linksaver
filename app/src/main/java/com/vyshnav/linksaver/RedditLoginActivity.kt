package com.vyshnav.linksaver

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast

/**
 * Opens Reddit's own login page. Your password goes only to reddit.com;
 * the app just keeps Reddit's login cookie so it can read posts as you.
 */
class RedditLoginActivity : Activity() {

    companion object {
        private const val PREFS = "reddit"

        fun cookie(ctx: Context): String? =
            ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getString("cookie", null)

        fun userAgent(ctx: Context): String =
            ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getString("ua", null)
                ?: WebSettings.getDefaultUserAgent(ctx).replace("; wv", "")

        fun isLoggedIn(ctx: Context) = cookie(ctx)?.contains("reddit_session=") == true

        fun logout(ctx: Context) {
            ctx.getSharedPreferences(PREFS, MODE_PRIVATE).edit().clear().apply()
            CookieManager.getInstance().removeAllCookies(null)
        }
    }

    private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Log in to Reddit"
        val web = WebView(this)
        setContentView(web)
        val ua = WebSettings.getDefaultUserAgent(this).replace("; wv", "")
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.userAgentString = ua
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                checkLogin(ua)
            }
        }
        web.loadUrl("https://www.reddit.com/login/")
    }

    private fun checkLogin(ua: String) {
        if (done) return
        val c = CookieManager.getInstance().getCookie("https://www.reddit.com") ?: return
        if (c.contains("reddit_session=")) {
            done = true
            CookieManager.getInstance().flush()
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("cookie", c).putString("ua", ua).apply()
            Toast.makeText(this, "Logged in to Reddit", Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
