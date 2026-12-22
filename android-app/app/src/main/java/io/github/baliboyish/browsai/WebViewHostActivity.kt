package io.github.baliboyish.browsai

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.widget.FrameLayout

/**
 * Invisible host activity (own task, parked behind MainActivity) that keeps
 * the active tab's WebView attached to a real window while MainActivity is
 * gone (e.g. swiped from recents, which destroys MainActivity but not this
 * task). A detached WebView never produces a compositor frame, so plain-page
 * background screenshots came back blank; an attached-but-stopped WebView
 * renders via the forced software path in [WebViewEngine].
 *
 * The host sends its own task to the back as soon as it resumes, so it never
 * steals the foreground from MainActivity or the user's app. Started
 * opportunistically while Aibrows itself is in the foreground (app start /
 * UI attach); if a start is ever blocked, [BrowserSessionManager] simply
 * falls back to the previous parentless behaviour.
 */
class WebViewHostActivity : Activity() {

    private lateinit var container: FrameLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        container = FrameLayout(this)
        setContentView(container)
        // Opaque white window background, and deliberately a FULLSCREEN
        // window: with a 1x1 host window Chromium's surface is 1x1 and
        // screenshots lose the page background (light text on black).
        // The host task sits behind MainActivity, so the fullscreen window
        // is never actually seen; it only sizes the WebView surface.
        window.setBackgroundDrawable(ColorDrawable(Color.WHITE))
        BrowserSessionManager.registerWebHost(this, container)
        // Do NOT moveTaskToBack here: if this activity has not resumed yet,
        // the system treats the task as vanishing and removes it entirely.
    }

    override fun onResume() {
        super.onResume()
        // Only now that the host has genuinely resumed (task is established)
        // send it to the back so MainActivity/the user's app stays in front.
        moveTaskToBack(true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A re-start brings this task to the front; onResume moves it back.
    }

    override fun onDestroy() {
        BrowserSessionManager.unregisterWebHost(this)
        super.onDestroy()
    }
}
