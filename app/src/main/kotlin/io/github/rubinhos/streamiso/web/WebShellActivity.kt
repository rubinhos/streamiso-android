package io.github.rubinhos.streamiso.web

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Insets
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.window.OnBackInvokedDispatcher
import android.widget.TextView
import io.github.rubinhos.streamiso.R
import io.github.rubinhos.streamiso.server.DiscKind
import io.github.rubinhos.streamiso.server.Health
import io.github.rubinhos.streamiso.server.Route
import io.github.rubinhos.streamiso.server.ServerAddress
import io.github.rubinhos.streamiso.server.ServerList
import io.github.rubinhos.streamiso.server.ServerStore
import io.github.rubinhos.streamiso.server.StreamIsoClient
import io.github.rubinhos.streamiso.setup.ServerSetupActivity
import java.io.ByteArrayInputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The native shell: a full-screen WebView showing the StreamISO web interface, plus what only the
 * app can do (screen orientation, immersive mode, the Back button and connection errors).
 */
class WebShellActivity : Activity() {

    private val background: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var servers: ServerList

    // The saved address that answered last: pages come only from it.
    private lateinit var address: ServerAddress
    private lateinit var client: StreamIsoClient
    private lateinit var root: ViewGroup
    private lateinit var webView: WebView
    private lateinit var loadingPanel: View
    private lateinit var loadingText: TextView
    private lateinit var errorPanel: View
    private lateinit var errorText: TextView

    private var route = Route.OTHER

    // What the player page shows: known a moment after it opens, null elsewhere.
    private var discKind: DiscKind? = null

    // For the play/pause button of the picture-in-picture window.
    private var pipPlaying = true
    private var pipReceiverRegistered = false
    private var immersive = false
    private var stopping = false
    private var failedUrl: String? = null

    // Bumped on every route change, so that a late answer about an old player page is ignored.
    private var playerGeneration = 0

    // Bumped on every page the app opens itself, so that a late health check for an older one is ignored.
    private var loadGeneration = 0
    private var loadingUrl: String? = null
    private val loadTimeout = Runnable { onLoadTimedOut() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val saved = ServerStore(this).load()
        if (saved == null) {
            startActivity(Intent(this, ServerSetupActivity::class.java))
            finish()
            return
        }
        servers = saved
        address = saved.candidates.first()
        client = StreamIsoClient(address)

        setContentView(R.layout.activity_web_shell)
        root = findViewById(R.id.root)
        webView = findViewById(R.id.web_view)
        loadingPanel = findViewById(R.id.loading_panel)
        loadingText = findViewById(R.id.loading_text)
        errorPanel = findViewById(R.id.error_panel)
        errorText = findViewById(R.id.error_text)

        setUpWindow()
        setUpWebView()
        setUpErrorPanel()
        setUpBackButton()
        setUpPictureInPicture()

        openPage(address.url("/"))
    }

    // onStart and onStop rather than onResume and onPause: in picture-in-picture the activity is paused but still
    // shown, and the video must keep playing there.
    override fun onStart() {
        super.onStart()
        if (::webView.isInitialized) webView.onResume()
    }

    override fun onStop() {
        super.onStop()
        if (::webView.isInitialized) webView.onPause()
    }

    override fun onDestroy() {
        background.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
        if (pipReceiverRegistered) unregisterReceiver(pipReceiver)
        if (::webView.isInitialized) {
            root.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ window

    private fun setUpWindow() {
        // The app draws behind the system bars on every Android version and keeps its content
        // clear of them here. In immersive mode the bars are hidden, so there is nothing to avoid.
        window.setDecorFitsSystemWindows(false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        root.setOnApplyWindowInsetsListener { view, insets ->
            val margins = if (immersive) {
                Insets.NONE
            } else {
                insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
                )
            }
            view.setPadding(margins.left, margins.top, margins.right, margins.bottom)
            WindowInsets.CONSUMED
        }
    }

    private fun setImmersiveMode(on: Boolean) {
        if (immersive == on) return
        immersive = on
        window.insetsController?.let { controller ->
            if (on) {
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsets.Type.systemBars())
            } else {
                controller.show(WindowInsets.Type.systemBars())
            }
        }
        root.requestApplyInsets()
    }

    // ------------------------------------------------------------------ player mode

    private fun onUrlChanged(url: String) {
        val newRoute = address.routeOf(url)
        if (newRoute == route) return
        route = newRoute
        playerGeneration++
        stopping = false
        if (newRoute == Route.PLAYER) enterPlayer() else leavePlayer()
    }

    private fun enterPlayer() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val generation = playerGeneration
        background.execute {
            val kind = client.currentDiscKind()
            runOnUiThread {
                if (!isDestroyed && generation == playerGeneration) applyDiscKind(kind)
            }
        }
    }

    private fun applyDiscKind(kind: DiscKind?) {
        discKind = kind
        updatePictureInPicture()
        when (kind) {
            DiscKind.DVD -> {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                setImmersiveMode(true)
            }
            DiscKind.CD -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            null -> Unit // nothing open: the player page goes back to the catalog by itself
        }
    }

    private fun leavePlayer() {
        discKind = null
        updatePictureInPicture()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        setImmersiveMode(false)
    }

    // ------------------------------------------------------------------ Back button

    private fun setUpBackButton() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
                handleBack()
            }
        }
    }

    // Only reached on Android 11 and 12. Newer versions use the callback registered above.
    @Deprecated("Replaced by OnBackInvokedDispatcher on Android 13 and newer")
    override fun onBackPressed() {
        handleBack()
    }

    private fun handleBack() {
        when {
            errorPanel.visibility == View.VISIBLE || loadingPanel.visibility == View.VISIBLE -> finish()
            route == Route.PLAYER -> stopAndReturnToCatalog()
            route == Route.CATALOG -> finish()
            webView.canGoBack() -> webView.goBack()
            else -> finish()
        }
    }

    private fun stopAndReturnToCatalog() {
        if (stopping) return
        stopping = true
        background.execute {
            client.stop()
            runOnUiThread {
                // Goes back even if the stop failed: the error screen then shows what is wrong with the server.
                if (!isDestroyed) openPage(address.url("/"))
            }
        }
    }

    // ------------------------------------------------------------------ tap to show the controls

    /**
     * While a DVD plays, the web player keeps its control bar collapsed (only its handle opens it), and a tap on
     * the video goes to VLC, for the disc's menus. In the app, a tap on the video also opens the bar, or closes an
     * open one, except in a disc menu (the server reports title 0 there), where the tap is for the menu's buttons.
     * The touches still reach the page as before: this only watches them.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setUpTapForControls() {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (route == Route.PLAYER && discKind == DiscKind.DVD && !isInPictureInPictureMode) {
                    val density = resources.displayMetrics.density
                    webView.evaluateJavascript(tapScript(e.x / density, e.y / density), null)
                }
                return false
            }
        })
        webView.setOnTouchListener { _, event ->
            detector.onTouchEvent(event)
            false
        }
    }

    // Uses the player page's element ids (#player is the video's iframe, #handle the button that opens and closes
    // the bar) and the body classes it sets. On a server whose page differs, it does nothing.
    private fun tapScript(x: Float, y: Float): String = """
        (function (x, y) {
          var hit = document.elementFromPoint(x, y);
          var handle = document.getElementById("handle");
          var body = document.body;
          if (!hit || hit.id !== "player" || !handle || !body.classList.contains("started")) return;
          var open = body.classList.contains("ui-open");
          fetch("/api/player/status").then(function (r) { return r.json(); }).then(function (st) {
            if (!st || st.title === 0) return;
            if (body.classList.contains("ui-open") === open) handle.click();
          }).catch(function () {});
        })($x, $y);
    """.trimIndent()

    // ------------------------------------------------------------------ picture-in-picture

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (route != Route.PLAYER) return
            val player = client
            when (intent.action) {
                ACTION_PIP_TOGGLE -> {
                    pipPlaying = !pipPlaying // at once, so the button answers the tap
                    updatePictureInPicture()
                    background.execute {
                        player.command("toggle")
                        refreshPipState(player)
                    }
                }
                ACTION_PIP_REWIND -> background.execute { player.skip(-SKIP_SECONDS) }
                ACTION_PIP_FORWARD -> background.execute { player.skip(SKIP_SECONDS) }
            }
        }
    }

    private fun pipSupported() = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun setUpPictureInPicture() {
        if (!pipSupported()) return
        // The window's size in picture-in-picture is only final after the mode change, and changes when the viewer
        // resizes the small window. Posted: a layout must not be requested from inside a layout pass.
        root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                root.post { if (!isDestroyed) fitWebViewToWindow() }
            }
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_PIP_TOGGLE)
            addAction(ACTION_PIP_REWIND)
            addAction(ACTION_PIP_FORWARD)
        }
        // The buttons' intents name this package, and the receiver takes nothing from other apps.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(pipReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(pipReceiver, filter)
        }
        pipReceiverRegistered = true
    }

    // Only for a DVD that plays: a CD has nothing to look at, and the catalog is not worth a small window.
    private fun pipAllowed() =
        pipSupported() && route == Route.PLAYER && discKind == DiscKind.DVD && errorPanel.visibility != View.VISIBLE

    private fun pipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setActions(
                listOf(
                    pipAction(ACTION_PIP_REWIND, R.drawable.ic_pip_rewind, R.string.pip_rewind),
                    if (pipPlaying) {
                        pipAction(ACTION_PIP_TOGGLE, R.drawable.ic_pip_pause, R.string.pip_pause)
                    } else {
                        pipAction(ACTION_PIP_TOGGLE, R.drawable.ic_pip_play, R.string.pip_play)
                    },
                    pipAction(ACTION_PIP_FORWARD, R.drawable.ic_pip_forward, R.string.pip_forward),
                ),
            )
        // Android 12 and newer enter it by themselves when the viewer goes home, with a smooth animation.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setAutoEnterEnabled(pipAllowed())
        return builder.build()
    }

    private fun pipAction(action: String, icon: Int, title: Int): RemoteAction {
        val intent = Intent(action).setPackage(packageName)
        val pending = PendingIntent.getBroadcast(this, action.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE)
        val label = getString(title)
        return RemoteAction(Icon.createWithResource(this, icon), label, label, pending)
    }

    private fun updatePictureInPicture() {
        if (pipSupported()) setPictureInPictureParams(pipParams())
    }

    // Android 11 has no automatic entry: the Home button or gesture lands here.
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && pipAllowed()) enterPictureInPictureMode(pipParams())
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        // The small window shows the video alone: the window's own buttons replace the page's bar.
        webView.evaluateJavascript(pipStyleScript(isInPictureInPictureMode), null)
        fitWebViewToWindow()
        if (isInPictureInPictureMode) {
            val player = client
            background.execute { refreshPipState(player) }
        }
    }

    /**
     * In picture-in-picture the window is only about 250 dp wide, and at that width the video page (Neko) switches to
     * its layout for narrow phones, which leaves part of the window black. So there the WebView keeps a desktop
     * width, at the window's proportions, and is drawn scaled down to fit. The page never sees the small size.
     */
    private fun fitWebViewToWindow() {
        val width = root.width - root.paddingLeft - root.paddingRight
        val height = root.height - root.paddingTop - root.paddingBottom
        val params = webView.layoutParams
        val factor = if (isInPictureInPictureMode && width > 0 && height > 0) {
            max(1f, PIP_LAYOUT_WIDTH_DP * resources.displayMetrics.density / width)
        } else {
            1f
        }
        val newWidth = if (factor > 1f) (width * factor).roundToInt() else ViewGroup.LayoutParams.MATCH_PARENT
        val newHeight = if (factor > 1f) (height * factor).roundToInt() else ViewGroup.LayoutParams.MATCH_PARENT
        if (params.width != newWidth || params.height != newHeight) {
            params.width = newWidth
            params.height = newHeight
            webView.layoutParams = params
        }
        webView.pivotX = 0f
        webView.pivotY = 0f
        webView.scaleX = 1f / factor
        webView.scaleY = 1f / factor
    }

    // Reads whether the disc plays, for the play/pause button. Runs on the background thread.
    private fun refreshPipState(player: StreamIsoClient) {
        val state = player.playbackState() ?: return
        runOnUiThread {
            if (!isDestroyed && state.playing != pipPlaying) {
                pipPlaying = state.playing
                updatePictureInPicture()
            }
        }
    }

    private fun pipStyleScript(on: Boolean): String = """
        (function (on) {
          var d = document, style = d.getElementById("streamiso-android-pip");
          if (!style) {
            style = d.createElement("style");
            style.id = "streamiso-android-pip";
            style.textContent = "html.streamiso-pip #ui, html.streamiso-pip #handle, html.streamiso-pip #navpad," +
              " html.streamiso-pip #toast { display: none !important; }";
            d.head.appendChild(style);
          }
          d.documentElement.classList.toggle("streamiso-pip", on);
        })($on);
    """.trimIndent()

    // ------------------------------------------------------------------ errors and server address

    private fun setUpErrorPanel() {
        findViewById<View>(R.id.retry_button).setOnClickListener {
            openPage(failedUrl ?: address.url("/"))
        }
        findViewById<View>(R.id.change_address_button).setOnClickListener { openServerSetup() }
    }

    /**
     * Opens a page of the server (the path of [url]), first asking GET /healthz with a short timeout. Without
     * that, a server that is off (rather than refusing the connection) leaves the WebView waiting on a black
     * screen for a minute or more before it reports anything. With two saved addresses, the page comes from
     * the first one that answers (see [ServerList.candidates]).
     */
    private fun openPage(url: String) {
        val generation = ++loadGeneration
        val path = pathOf(url)
        mainHandler.removeCallbacks(loadTimeout)
        errorPanel.visibility = View.GONE
        loadingText.text = getString(R.string.shell_loading, servers.candidates.joinToString(" / ") { it.display })
        loadingPanel.visibility = View.VISIBLE
        val list = servers
        background.execute {
            val (reached, health) = StreamIsoClient.reach(list)
            runOnUiThread {
                if (isDestroyed || generation != loadGeneration) return@runOnUiThread
                useAddress(reached)
                val target = reached.url(path)
                when (health) {
                    Health.OK -> {
                        loadingUrl = target
                        mainHandler.postDelayed(loadTimeout, PAGE_TIMEOUT_SECONDS * 1000L)
                        webView.loadUrl(target)
                    }
                    Health.UNREACHABLE -> showError(target, getString(R.string.shell_error_no_answer))
                    Health.NOT_STREAMISO -> showError(target, getString(R.string.shell_error_not_streamiso))
                }
            }
        }
    }

    private fun useAddress(reached: ServerAddress) {
        if (reached == address) return
        address = reached
        client = StreamIsoClient(reached)
    }

    // "/player?x=1" from a URL of the server; the catalog for anything else.
    private fun pathOf(url: String): String {
        if (!address.allowsNavigation(url)) return "/"
        val uri = Uri.parse(url)
        val path = uri.encodedPath?.takeIf { it.isNotEmpty() } ?: "/"
        return uri.encodedQuery?.let { "$path?$it" } ?: path
    }

    // The server answered the health check, but the page itself never finished.
    private fun onLoadTimedOut() {
        val url = loadingUrl ?: return
        webView.stopLoading()
        showError(url, getString(R.string.shell_error_timeout, PAGE_TIMEOUT_SECONDS))
    }

    private fun onPageLoaded() {
        mainHandler.removeCallbacks(loadTimeout)
        loadingUrl = null
        loadingPanel.visibility = View.GONE
    }

    private fun showError(url: String, detail: String) {
        // Only the first error of a load counts: stopping a load can report a second, meaningless one.
        if (errorPanel.visibility == View.VISIBLE) return
        mainHandler.removeCallbacks(loadTimeout)
        loadingUrl = null
        loadingPanel.visibility = View.GONE
        failedUrl = url.takeIf(address::allowsNavigation)
        errorText.text = getString(R.string.shell_error_message, address.display, detail)
        errorPanel.visibility = View.VISIBLE
        updatePictureInPicture()
    }

    private fun openServerSetup() {
        startActivity(Intent(this, ServerSetupActivity::class.java))
    }

    // With a second address, the dialog also switches to the other one, and keeps using it until the address
    // screen sets Automatic again.
    private fun showServerDialog() {
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.app_name)
            .setMessage(getString(R.string.server_dialog_message, address.display))
            .setPositiveButton(R.string.change_address) { _, _ -> openServerSetup() }
            .setNegativeButton(android.R.string.cancel, null)
        servers.other(address)?.let { other ->
            dialog.setNeutralButton(getString(R.string.use_address, other.display)) { _, _ ->
                servers = servers.choosing(other)
                ServerStore(this).save(servers)
                openPage(other.url("/"))
            }
        }
        dialog.show()
    }

    // ------------------------------------------------------------------ WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun setUpWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
        }
        // The video stream is a page on another port, and it must be able to keep its session cookie.
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        WebView.setWebContentsDebuggingEnabled(applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)

        webView.webViewClient = ShellWebViewClient()
        // Lets the catalog show its Server button. Pages only ever come from the configured server.
        webView.addJavascriptInterface(AppBridge(), "StreamIsoAndroid")
        webView.webChromeClient = object : WebChromeClient() {
            // The app only receives video: never grant the camera or the microphone.
            override fun onPermissionRequest(request: PermissionRequest) {
                request.deny()
            }
        }

        setUpTapForControls()

        // Long press on the catalog changes the server. The player needs its touches for the video,
        // and text fields need their long press for pasting.
        webView.setOnLongClickListener {
            if (route != Route.CATALOG || webView.hitTestResult.type == WebView.HitTestResult.EDIT_TEXT_TYPE) {
                false
            } else {
                webView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                showServerDialog()
                true
            }
        }
    }

    /** What the web pages may ask of the app, as `window.StreamIsoAndroid`. Called on a WebView thread. */
    private inner class AppBridge {
        // The only thing it does is open the address screen, where the user decides.
        @JavascriptInterface
        fun changeServer() {
            runOnUiThread { if (!isDestroyed) openServerSetup() }
        }
    }

    private inner class ShellWebViewClient : WebViewClient() {

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            val allowed = if (request.isForMainFrame) address.allowsNavigation(url) else address.allowsResource(url)
            return !allowed
        }

        // Runs on a background thread. Answers anything from another host with an empty response.
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (address.allowsResource(request.url.toString())) return null
            return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            errorPanel.visibility = View.GONE
            onUrlChanged(url)
        }

        override fun onPageFinished(view: WebView, url: String) {
            onPageLoaded()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            onUrlChanged(url)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) showError(request.url.toString(), error.description.toString())
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame) showError(request.url.toString(), "HTTP ${response.statusCode}")
        }

        // A crashed or killed page would otherwise take the whole app down with it.
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            recreate()
            return true
        }
    }

    private companion object {
        // Generous: the server already answered the health check, so this only catches a load that hangs.
        const val PAGE_TIMEOUT_SECONDS = 20

        const val SKIP_SECONDS = 10

        // The width the page is laid out at in picture-in-picture: wider than the usual phone layouts' limits.
        const val PIP_LAYOUT_WIDTH_DP = 1024
        const val ACTION_PIP_TOGGLE = "io.github.rubinhos.streamiso.PIP_TOGGLE"
        const val ACTION_PIP_REWIND = "io.github.rubinhos.streamiso.PIP_REWIND"
        const val ACTION_PIP_FORWARD = "io.github.rubinhos.streamiso.PIP_FORWARD"
    }
}
