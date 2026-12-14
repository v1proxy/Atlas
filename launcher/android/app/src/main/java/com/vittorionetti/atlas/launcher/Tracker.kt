package com.vittorionetti.atlas.launcher

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.max

/**
 * The Claude tracker behind the swipe up on Home (1.8.0, in place of the panel that showed the PC alone): the live app at
 * https://coompany.net/rig/, with the Laptop and redrig, in a view of its own over Home.
 *  - Home's page drives the swipe up, because it knows when Home is free for it (no search, dial or sheet open): through
 *    the "LauncherRig" bridge the view comes up with the finger and, let go past about a fifth of the screen or with a
 *    flick, goes the rest of the way; otherwise it drops back.
 *  - On the tracker, a pull down while its page is at the top takes it away the same way; so do Back and the Home button.
 *  - The tracker's sign-in happens once, in this view, and its cookie is kept like any other. Links to other sites open in
 *    their own app. Put away for 10 minutes, the page is let go, and the next swipe up loads it fresh.
 */
@SuppressLint("ViewConstructor")
class Tracker(private val act: Activity, val web: WebView) : FrameLayout(act) {
    companion object {
        const val URL = "https://coompany.net/rig/"
        private const val HOST = "coompany.net"
        private const val LET_GO_MS = 10 * 60_000L
    }

    /** Up and staying up (not on its way down). */
    var open = false
        private set
    /** On the screen at all: up, on its way, or under the finger. */
    val shown get() = visibility == View.VISIBLE
    private var loaded = false                       // the tracker, or the note that it couldn't be reached, is in the view
    private var failed = false
    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(act).scaledTouchSlop
    private val letGo = Runnable { if (!shown) { web.loadUrl("about:blank"); loaded = false } }

    init {
        addView(web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        visibility = View.INVISIBLE                  // laid out, so it knows its height, but neither drawn nor touched
        web.webViewClient = Client()
    }

    /** Black or ivory behind the page while it loads, as the launcher's window. */
    fun tint(color: Int) { setBackgroundColor(color); web.setBackgroundColor(color) }

    private fun span(): Float = (if (height > 0) height else act.window.decorView.height).toFloat()

    private fun load() { failed = false; loaded = true; web.loadUrl(URL) }

    /** At the bottom edge, just below the screen, with the tracker loading if it isn't there yet. */
    private fun ready() {
        removeCallbacks(letGo); animate().cancel()
        if (!loaded || failed) load()
        if (!shown) { translationY = span(); visibility = View.VISIBLE; web.onResume() }
    }

    fun show() {
        ready(); open = true
        animate().translationY(0f).setDuration(260).setInterpolator(DecelerateInterpolator(1.5f)).start()
        web.requestFocus()
    }

    fun hide(now: Boolean = false) {
        animate().cancel(); open = false; pulling = false; watching = false
        if (!shown) return
        act.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
        web.clearFocus()
        val done = Runnable {
            visibility = View.INVISIBLE; translationY = span()
            web.onPause(); CookieManager.getInstance().flush()
            removeCallbacks(letGo); postDelayed(letGo, LET_GO_MS)
        }
        if (now) done.run()
        else animate().translationY(span()).setDuration(220).setInterpolator(DecelerateInterpolator()).withEndAction(done).start()
    }

    /** For Home's page: the swipe up. It calls on the bridge's own thread, so everything goes on to the screen's thread. */
    inner class Bridge {
        @JavascriptInterface fun begin() { post { ready() } }
        /** Where the tracker's top is, as a share of the screen: 1 below it, 0 all the way up. */
        @JavascriptInterface fun drag(frac: Double) { post { if (shown && !open) translationY = frac.toFloat().coerceIn(0f, 1f) * span() } }
        /** Let go: up the rest of the way, or back down. */
        @JavascriptInterface fun end(go: Boolean) { post { if (go) show() else hide() } }
    }

    // ---- the pull down on the tracker: with its page at the top, a pull down moves the whole view -------------------
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var fromY = 0f
    private var watching = false
    private var pulling = false

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (!open) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX; downY = e.rawY; downAt = e.eventTime; pulling = false
                watching = !web.canScrollVertically(-1)
            }
            MotionEvent.ACTION_POINTER_DOWN -> watching = false                                  // two fingers: the page's own
            MotionEvent.ACTION_MOVE -> if (watching && !pulling) {
                val dx = e.rawX - downX; val dy = e.rawY - downY
                if ((abs(dx) > slop && abs(dx) > abs(dy)) || dy < -slop) watching = false        // sideways or up: the page's own
                else if (dy > slop && !web.canScrollVertically(-1)) { pulling = true; fromY = e.rawY; animate().cancel() }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> watching = false
        }
        return pulling
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!pulling) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> translationY = max(0f, e.rawY - fromY)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pulling = false; watching = false
                val dy = e.rawY - downY; val v = dy / density / max(1L, e.eventTime - downAt)        // as on Home: dp per ms
                if (e.actionMasked == MotionEvent.ACTION_UP && (dy > span() * .2f || v > .45f)) hide()
                else animate().translationY(0f).setDuration(200).setInterpolator(DecelerateInterpolator()).start()
            }
        }
        return true
    }

    // The page may ask for all of a touch while it handles it; at its top, a pull down stays the tracker's own.
    override fun requestDisallowInterceptTouchEvent(disallow: Boolean) {
        if (!watching) super.requestDisallowInterceptTouchEvent(disallow)
    }

    /** The tracker's own pages stay here; any other link opens in its own app. A tracker that can't be reached says so. */
    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val u = request.url
            if (u.scheme == "https" && (u.host == HOST || u.host == "www.$HOST")) return false
            try { act.startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (e: Exception) { }
            return true
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            failed = true
            view.loadDataWithBaseURL(null, NOTE, "text/html", "utf-8", null)
        }

        override fun onPageFinished(view: WebView, url: String) { CookieManager.getInstance().flush() }
    }
}

private const val NOTE = """<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<body style="background:#000;color:#F3F1EC;font:16px/1.5 sans-serif;display:grid;place-items:center;min-height:90vh;margin:0">
<p style="max-width:28rem;padding:24px;color:#8E9096">Can't reach the Claude tracker right now. Pull down to put it away: the next swipe up tries again.</p>"""
