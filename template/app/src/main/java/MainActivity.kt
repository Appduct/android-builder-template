package %%PACKAGE_NAME%%

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.view.animation.AlphaAnimation
import android.webkit.*
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response as OkHttpResponse
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.net.URL
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var errorView: View
    private lateinit var errorText: TextView
    private lateinit var splashView: View
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var bottomNav: LinearLayout
    private var landingView: androidx.recyclerview.widget.RecyclerView? = null
    private var landingContainer: View? = null
    private var landingIntroView: TextView? = null

    // Multi-link landing page + custom bottom-nav tabs (templated at build time)
    private val landingEnabled: Boolean = %%LANDING_ENABLED%%
    private val landingLayoutPref: String = "%%LANDING_LAYOUT%%"
    private val navTabsEnabled: Boolean = %%NAV_TABS_ENABLED%%
    // When false, any external-domain http(s) link is opened in the system browser
    // instead of inside this WebView.
    private val externalLinksInApp: Boolean = %%EXTERNAL_LINKS_IN_APP%%
    // Enables the AndroidBiometric JS bridge so the wrapped web login page can trigger
    // an OS fingerprint / face prompt. Never gates app startup.
    private val biometricEnabled: Boolean = %%BIOMETRIC_ENABLED%%
    private val keepAliveEnabled: Boolean = %%KEEP_ALIVE_ENABLED%%
    private val batteryOptimizationEnabled: Boolean = %%BATTERY_OPTIMIZATION%%
    @Volatile private var activityInForeground = false
    @Volatile private var activityDestroyed = false
    @Volatile private var backgroundServiceActive = false
    private fun shouldRunLiveSync(): Boolean =
        !activityDestroyed && (activityInForeground || (keepAliveEnabled && backgroundServiceActive))

    // AdMob — values templated at build time.
    private val admobEnabled: Boolean = %%ADMOB_ENABLED%%
    private val admobAppId: String = "%%ADMOB_APP_ID%%"
    private val admobBannerId: String = "%%ADMOB_BANNER_ID%%"
    private val admobInterstitialId: String = "%%ADMOB_INTERSTITIAL_ID%%"
    private val admobAppOpenEnabled: Boolean = %%ADMOB_APP_OPEN_ENABLED%%
    private val admobAppOpenId: String = "%%ADMOB_APP_OPEN_ID%%"
    private val admobInterstitialInterval: Int = %%ADMOB_INTERSTITIAL_INTERVAL%%
    private var bannerAdView: com.google.android.gms.ads.AdView? = null
    private var interstitialAd: com.google.android.gms.ads.interstitial.InterstitialAd? = null
    private var appOpenAd: com.google.android.gms.ads.appopen.AppOpenAd? = null
    private var pageLoadCounter: Int = 0
    private var isShowingAppOpenAd: Boolean = false
    private var appOpenAdShownThisSession: Boolean = false
    private var mobileAdsInitialized: Boolean = false
    // Interstitial throttling: dedupe by normalized page URL so redirects / SPA
    // route churn / iframe main frame reloads don't each count as a page. The
    // configured `admobInterstitialInterval` is enforced strictly (counter resets
    // to zero after each successful show).
    private var lastCountedAdUrl: String = ""

    // Google Play in-app updates — surface a "new version available" prompt when the
    // Play Store has published a newer versionCode than the one currently installed.
    // Uses the FLEXIBLE flow so the user can continue using the app while the update
    // downloads in the background, then a dialog asks them to restart to apply it.
    private var appUpdateManager: com.google.android.play.core.appupdate.AppUpdateManager? = null
    private val appUpdateRequestCode = 1729
    private val appUpdateListener = com.google.android.play.core.install.InstallStateUpdatedListener { state ->
        try {
            if (state.installStatus() == com.google.android.play.core.install.model.InstallStatus.DOWNLOADED) {
                showAppUpdateReadyPrompt()
            }
        } catch (_: Throwable) {}
    }






    // The wrapped site URL. Baked at build time, but overridable at runtime: when the
    // project owner changes the app URL on the dashboard, already-installed apps pick up
    // the new URL from the backend (and cache it) without needing a rebuild.
    private val bakedWebsiteUrl = "%%WEBSITE_URL%%"
    private var websiteUrl = "%%WEBSITE_URL%%"
    private var lastUrlCheckAt: Long = 0L
    private val urlCheckIntervalMs: Long = 5 * 60 * 1000L
    private val expiryTimestamp: Long = %%EXPIRY_TIMESTAMP%%L
    private var splashDismissed = false
    // Splash must remain visible for at least 2 seconds on every launch for consistent
    // branding, then dismiss as soon as the page paints (or up to 10s maximum cap).
    private val minSplashDurationMs: Long = 2000L
    private val maxSplashDurationMs: Long = 10000L
    private var splashShownAt: Long = 0L
    private var splashCapScheduled = false
    private var prewarmedConnection = false

    private var fullscreenView: View? = null
    private var fullscreenRoot: FrameLayout? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var preFullscreenOrientation: Int = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var preFullscreenStatusBarColor: Int = Color.TRANSPARENT
    private var preFullscreenNavigationBarColor: Int = Color.TRANSPARENT
    private var preFullscreenWindowBackground: android.graphics.drawable.Drawable? = null
    private var landingBaselineIndex = -1

    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private lateinit var fileChooserLauncher: ActivityResultLauncher<Intent>
    // Set true while the system file/camera picker is in the foreground so onResume()
    // does NOT reload the page (which would discard the in-progress form/upload state
    // and bounce the user back to the dashboard).
    private var isPickingFile: Boolean = false
    private var pickerLaunchedAt: Long = 0L

    // Pending geolocation prompt state — held while we ask the OS for location permission
    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null

    // Pending WebView camera/mic permission request (held while we ask the OS for runtime perms).
    // Needed so in-page QR scanners / video chat / getUserMedia work — WebView's PermissionRequest
    // only grants the per-origin webview-level permission; the underlying capture still requires
    // Manifest.permission.CAMERA / RECORD_AUDIO at runtime on Android 6+.
    private var pendingMediaRequest: PermissionRequest? = null

    // True while the page holds a live microphone/camera capture (WebRTC audio/video call,
    // recorder, screen share). Every automatic reload / pre-warm path must stand down while
    // this is true: reloading mid-call leaves the old page's tracks holding the mic, which
    // makes the next getUserMedia() fail with "microphone is being used by another app or
    // browser tab" (NotReadableError) and drops the call.
    @Volatile private var mediaCaptureActive = false
    private var audioFocusRequested = false
    private var previousAudioMode: Int? = null



    // Offline pre-warm cache state
    private var prewarmDone = false
    private var prewarmWebView: WebView? = null
    private var triedCacheFallback = false
    private var loadRetryCount = 0
    private val maxLoadRetries = 2
    private var initialNetworkCallbackIgnored = false
    private var mainFrameErrorOccurred = false
    private var navigationSequence = 0L
    private var failedPageUrl: String? = null
    private var recoveringFailedPage = false
    // True once the WebView has painted real site content at least once (live or cached).
    // When true, a later network failure must NOT replace the visible page with an error
    // screen — we keep the cached content and only surface a toast.
    private var hasRenderedContent = false
    private var lastOfflineToastAt = 0L
    // Offline Mode feature flag, kept as a field so every load path (initial load,
    // refresh, sync reload, error fallback, connectivity changes) can honour it.
    private var offlineModeEnabled = false


    // Track when the app was last paused. We refresh on resume after even a short absence
    // so users always see the latest content when returning to the app — without waiting
    // for a logout/login. The native `beforeunload` dialog is suppressed in WebChromeClient
    // so this never produces a "Confirm Navigation" prompt.
    private var lastPauseTime: Long = 0L
    // Only refresh on resume after long absences. Short screen-off / app-switch cycles
    // must NOT reload (would disrupt videos, forms, uploads, ongoing reads).
    private val resumeReloadThresholdMs: Long = 5 * 60 * 1000L // 5 minutes

    // Push-style sync: poll backend for a "reload" signal so content updates immediately
    // when the website publishes new data — no need to wait for the user to background/resume.
    private val syncProjectId = "%%PROJECT_ID%%"
    private val syncSupabaseUrl = "%%SUPABASE_URL%%"
    private val syncAnonKey = "%%SUPABASE_ANON_KEY%%"
    private val syncPollIntervalMs: Long = 5000L
    // ---- Release update notifier -------------------------------------------------
    // Installed apps learn about a newly published store release through the backend
    // `app_releases` table and raise a local "Update available" notification.
    private var lastReleaseCheckAt: Long = 0L
    private val releaseCheckIntervalMs: Long = 3 * 60 * 60 * 1000L
    private var lastSignalAt: String = ""
    private var syncSignalInitialized: Boolean = false
    private var lastSyncReloadAt: Long = 0L
    private var completionReloadQueued: Boolean = false
    private var lastCompletionReloadRequestAt: Long = 0L
    private var syncSocket: WebSocket? = null
    private var syncRefCounter: Int = 1
    private val syncHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    }
    private val syncHeartbeatRunnable = object : Runnable {
        override fun run() {
            if (!shouldRunLiveSync()) return
            syncSocket?.send("""{"topic":"phoenix","event":"heartbeat","payload":{},"ref":"${nextSyncRef()}"}""")
            syncHandler.postDelayed(this, 25000L)
        }
    }
    private val syncHandler = Handler(Looper.getMainLooper())
    private val syncRunnable = object : Runnable {
        override fun run() {
            if (!shouldRunLiveSync()) return
            checkSyncSignal()
            checkForBackendRelease()
            refreshRemoteWebsiteUrl()
            syncHandler.postDelayed(this, syncPollIntervalMs)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activityInForeground = true

        // Tablet fix: on devices with smallestScreenWidthDp >= 600 (7"+ tablets, Chromebooks,
        // foldables in outer state, Android TV), never enforce the manifest's portrait lock.
        // On Android 14/15/16, targetSdk 36 + a hard portrait lock on a landscape-primary tablet
        // causes the activity to be letterboxed and the WebView to be laid out at 0 height
        // before the first paint, which looks like a "blank page". Releasing the lock lets
        // the tablet render the WebView at its natural size.
        try {
            if (resources.configuration.smallestScreenWidthDp >= 600) {
                requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        } catch (_: Throwable) {}


        // Register file chooser result handler
        fileChooserLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            try {
                if (result.resultCode == Activity.RESULT_OK) {
                    val data = result.data
                    val resultUris: Array<Uri>? = if (data?.clipData != null) {
                        Array(data.clipData!!.itemCount) { i -> data.clipData!!.getItemAt(i).uri }
                    } else {
                        data?.data?.let { arrayOf(it) }
                    }
                    fileUploadCallback?.onReceiveValue(resultUris ?: arrayOf())
                } else {
                    // User cancelled — must signal cancellation to the WebView so the
                    // <input type="file"> control resets cleanly. Never throw.
                    fileUploadCallback?.onReceiveValue(null)
                }
            } catch (e: Exception) {
                // Surface the real error to the page instead of silently dropping it,
                // and keep the WebView responsive.
                try { fileUploadCallback?.onReceiveValue(null) } catch (_: Exception) {}
                try {
                    android.widget.Toast.makeText(
                        this,
                        "Upload error: ${e.message ?: e.javaClass.simpleName}",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                } catch (_: Exception) {}
            } finally {
                fileUploadCallback = null
                // Clear the picker flag on the next tick so onResume (which fires
                // immediately after the picker closes) skips the resume-reload.
                isPickingFile = false
                pickerLaunchedAt = 0L
            }
        }

        // Dark mode
        val darkMode = %%DARK_MODE%%
        if (darkMode) {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        } else {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        }

        // Screenshot control
        val allowScreenshot = %%ALLOW_SCREENSHOT%%
        if (!allowScreenshot) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }

        // Status bar / header color
        val headerColor = "%%HEADER_COLOR%%"
        if (headerColor.isNotEmpty() && headerColor != "default") {
            try {
                window.statusBarColor = Color.parseColor(headerColor)
            } catch (_: Exception) {}
        }

        // Keep the screen on while the app is in the foreground — videos, long reads, and
        // forms should never put the device to sleep mid-activity.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContentView(R.layout.activity_main)

        // Trial expiry check (0 = no expiry)
        if (expiryTimestamp > 0L && System.currentTimeMillis() > expiryTimestamp) {
            showExpiredScreen()
            return
        }

        webView = findViewById(R.id.webView)
        // Keep-Alive apps keep the website awake while minimized (see KeepAwakeWebView).
        if (keepAliveEnabled) {
            // Keep the layout's own WebView (swapping it at runtime left the app blank and
            // pushed the site to the browser). The layout inflates KeepAwakeWebView, so the
            // page stays "visible" to Chromium while minimized; timers stay resumed too.
            (webView as? KeepAwakeWebView)?.keepAwakeWhileHidden = true
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
                    webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            } catch (_: Throwable) {}
            // Many phones (Tecno, Infinix, Xiaomi, Samsung...) freeze or kill minimized apps
            // under battery optimization even with a foreground service; ask once to lift it.
            // Battery exemption is requested once, after the splash, by triggerStartupPermissionsSequence().
        }
        swipeRefresh = findViewById(R.id.swipeRefresh)
        progressBar = findViewById(R.id.progressBar)
        errorView = findViewById(R.id.errorView)
        try {
            val typedValue = android.util.TypedValue()
            if (theme.resolveAttribute(android.R.attr.colorBackground, typedValue, true)) {
                errorView.setBackgroundColor(typedValue.data)
            } else {
                errorView.setBackgroundColor(Color.WHITE)
            }
        } catch (_: Throwable) {
            errorView.setBackgroundColor(Color.WHITE)
        }
        errorText = findViewById(R.id.errorText)
        splashView = findViewById(R.id.splashView)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)
        bottomNav = findViewById(R.id.bottomNav)
        landingView = findViewById(R.id.landingView)
        landingContainer = findViewById(R.id.landingContainer)
        landingIntroView = findViewById(R.id.landingIntro)

        // Initialize AdMob once the activity has its content view.
        initAdMobIfEnabled()


        val retryButton = findViewById<View>(R.id.retryButton)
        retryButton.setOnClickListener {
            errorView.visibility = View.GONE
            webView.visibility = View.VISIBLE
            splashView.visibility = View.VISIBLE
            splashDismissed = false
            splashShownAt = android.os.SystemClock.elapsedRealtime()
            splashCapScheduled = false
            scheduleSplashCap()
            triedCacheFallback = false
            loadRetryCount = 0
            mainFrameErrorOccurred = false
            try { webView.settings.cacheMode = WebSettings.LOAD_DEFAULT } catch (_: Exception) {}
            loadUrl()
        }

        // Runtime app URL: prefer the URL the dashboard last published for this project.
        websiteUrl = resolveStartupWebsiteUrl()

        // Pre-warm the network path to the site (DNS + TCP + TLS + server warm-up) while
        // the splash is still on screen, so the real page load starts from a hot connection.
        prewarmWebsiteConnection()


        // Feature flags
        val pullToRefreshEnabled = %%PULL_TO_REFRESH%%
        val bottomNavEnabled = %%BOTTOM_NAV%%
        offlineModeEnabled = %%OFFLINE_MODE%%

        setupWebView(offlineModeEnabled)

        setupSwipeRefresh(pullToRefreshEnabled)
        setupBottomNav(bottomNavEnabled)
        configureForTelevisionIfNeeded()
        // NOTE: We intentionally do NOT pre-request READ_MEDIA_IMAGES/VIDEO here.
        // The WebView file chooser uses Storage Access Framework (ACTION_GET_CONTENT),
        // which does not require those runtime permissions. Pre-requesting them on
        // Android 14+ causes the "Allow access to more photos and videos" partial-access
        // dialog to re-appear on every launch and screen flicker.

        // Biometric is NOT a startup gate — it is exposed to the wrapped web app so the
        // login page can call window.AndroidBiometric.authenticate(...) when the user taps
        // "Sign in with biometrics". App content loads immediately as usual.
        splashView.visibility = View.VISIBLE
        splashShownAt = android.os.SystemClock.elapsedRealtime()
        scheduleSplashCap()
        // Do NOT set webView to INVISIBLE — Android WebView suppresses frame rendering
        // and delays onPageCommitVisible when INVISIBLE. The elevated splashView covers it.
        webView.visibility = View.VISIBLE
        swipeRefresh.visibility = View.VISIBLE

        if (landingEnabled && setupLanding()) {
            // Landing shown — skip auto-loading the website URL. Tile clicks load it.
        } else {
            splashView.visibility = View.VISIBLE
            webView.visibility = View.VISIBLE
            swipeRefresh.visibility = View.VISIBLE

            if (offlineModeEnabled && !isNetworkAvailable()) {
                // Offline mode enabled and device looks offline: prefer cache, but still allow
                // network so a false-offline reading at cold launch never blocks media/streams.
                webView.settings.cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK
                triedCacheFallback = true
            } else {
                webView.settings.cacheMode = WebSettings.LOAD_DEFAULT
            }
            loadUrl()
        }

        // Always watch connectivity so the app recovers automatically (and retries the
        // live load) once the network returns, whether or not Offline Mode is enabled.
        registerOfflineConnectivityWatcher()


        syncHandler.removeCallbacks(syncRunnable)
        syncHandler.post(syncRunnable)
        startSyncRealtime()

        // Prompt the user when a newer version of this app is live on Google Play.
        try { checkForPlayStoreUpdate() } catch (_: Throwable) {}

        %%KEEP_ALIVE_START%%

        // Native push alerts (only compiled in when the app has a Firebase config).
        if (pushEnabled) {
            %%PUSH_INIT%%
            try { getSharedPreferences("appduct_push", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(pushTokenListener) } catch (_: Throwable) {}
        }
        handlePushIntent(intent)
        handleShareIntent(intent)
    }

    // ---- Native push alerts -----------------------------------------------------
    private val pushEnabled = "%%PUSH_ENABLED%%" == "true"

    private val pushTokenListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "token") runOnUiThread { dispatchPushTokenToPage() }
    }

    private fun currentPushToken(): String =
        if (!pushEnabled) "" else (getSharedPreferences("appduct_push", MODE_PRIVATE).getString("token", "") ?: "")

    /** Tell the website about this phone's push token so it can store it for the signed-in user. */
    private fun dispatchPushTokenToPage() {
        val token = currentPushToken()
        if (token.isBlank() || !::webView.isInitialized) return
        val safe = org.json.JSONObject.quote(token)
        val js = "(function(){try{window.__appductPushToken=$safe;window.dispatchEvent(new CustomEvent('appduct:push-token',{detail:{token:$safe,platform:'android'}}));}catch(e){}})();"
        try { webView.evaluateJavascript(js, null) } catch (_: Throwable) {}
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePushIntent(intent)
        handleShareIntent(intent)
    }

    /** Open the page a tapped push alert points to, but only if it belongs to this app's site. */
    private fun handlePushIntent(intent: Intent?) {
        val url = intent?.getStringExtra("appduct_push_url") ?: intent?.getStringExtra("url") ?: return
        if (!url.startsWith("http") || isExternalHost(url) || !::webView.isInitialized) return
        intent?.removeExtra("appduct_push_url"); intent?.removeExtra("url")
        try { webView.loadUrl(url) } catch (_: Throwable) {}
    }

    // ---- Incoming Share Target --------------------------------------------------
    private val shareTargetEnabled: Boolean = %%SHARE_TARGET_ENABLED%%
    private val shareTargetPath: String = "%%SHARE_TARGET_PATH%%"
    private val maxSharedImages = 10
    private val maxSharedImageBytes = 8 * 1024 * 1024
    private val maxSharedTotalBytes = 20 * 1024 * 1024
    private val maxSharedTextChars = 32 * 1024
    @Volatile private var pendingSharePayloadJson: String? = null
    @Volatile private var pendingShareTargetUrl: String? = null
    @Volatile private var pendingSharePreparing: Boolean = false
    @Volatile private var pendingShareAwaitingNavigation: Boolean = false

    private fun sanitizeShareTargetPath(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 200) return "/"
        if (!trimmed.startsWith("/") || trimmed.startsWith("//")) return "/"
        if (trimmed.contains('\\')) return "/"
        if (trimmed.any { it.code < 32 || it.code == 127 || it.isWhitespace() || it in "\"'`<>" }) return "/"
        val basePath = trimmed.substringBefore('?').substringBefore('#')
        val decodedBase = try { java.net.URLDecoder.decode(basePath, "UTF-8") } catch (_: Throwable) { return "/" }
        if (basePath.contains(':') || decodedBase.contains(':')) return "/"
        if (basePath.split('/').any { it == ".." } || decodedBase.split('/').any { it == ".." }) return "/"
        return trimmed
    }

    private fun buildShareTargetUrl(): String? {
        return try {
            val base = Uri.parse(websiteUrl)
            val scheme = (base.scheme ?: "").lowercase()
            val authority = base.encodedAuthority ?: ""
            if ((scheme != "http" && scheme != "https") || authority.isBlank()) return null
            val path = sanitizeShareTargetPath(shareTargetPath)
            val candidate = "$scheme://$authority$path"
            val resolved = Uri.parse(candidate)
            val resolvedScheme = (resolved.scheme ?: "").lowercase()
            val resolvedHost = (resolved.host ?: "").lowercase().removePrefix("www.")
            val baseHost = (base.host ?: "").lowercase().removePrefix("www.")
            if (resolvedScheme != scheme || resolvedHost.isEmpty() || resolvedHost != baseHost || isExternalHost(candidate)) {
                null
            } else {
                candidate
            }
        } catch (_: Throwable) { null }
    }

    private fun extractFirstHttpUrl(text: String): String {
        return try {
            val matcher = Regex("https?://[^\\s<>\"'\\)]+", RegexOption.IGNORE_CASE).find(text)
            val candidate = matcher?.value ?: ""
            if (candidate.startsWith("http://", ignoreCase = true) || candidate.startsWith("https://", ignoreCase = true)) {
                candidate
            } else ""
        } catch (_: Throwable) { "" }
    }

    private fun clearShareIntent(target: Intent) {
        try {
            target.action = Intent.ACTION_MAIN
            target.removeExtra(Intent.EXTRA_TEXT)
            target.removeExtra(Intent.EXTRA_SUBJECT)
            target.removeExtra(Intent.EXTRA_STREAM)
            target.clipData = null
            setIntent(Intent(target))
        } catch (_: Throwable) {}
    }

    private fun clearIncomingShareCache() {
        try {
            val dir = java.io.File(cacheDir, "incoming_share")
            if (dir.exists()) {
                dir.listFiles()?.forEach { runCatching { it.delete() } }
            }
        } catch (_: Throwable) {}
    }

    private fun readSharedImageUris(incoming: Intent): List<Uri> {
        val result = ArrayList<Uri>()
        fun addSafe(uri: Uri?) {
            if (uri == null || result.size >= maxSharedImages) return
            if ((uri.scheme ?: "").lowercase() != "content") return
            if (result.none { it == uri }) result.add(uri)
        }
        try {
            when (incoming.action) {
                Intent.ACTION_SEND -> {
                    val stream = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                        incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        incoming.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                    }
                    addSafe(stream)
                }
                Intent.ACTION_SEND_MULTIPLE -> {
                    val streams = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                        incoming.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        incoming.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                    }
                    streams?.forEach { addSafe(it) }
                }
            }
        } catch (_: Throwable) {}
        try {
            val clip = incoming.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    if (result.size >= maxSharedImages) break
                    addSafe(clip.getItemAt(i)?.uri)
                }
            }
        } catch (_: Throwable) {}
        return result
    }

    private fun safeSharedDisplayName(uri: Uri, mimeType: String, index: Int): String {
        val fallbackExt = when (mimeType.lowercase()) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/heic" -> "heic"
            "image/heif" -> "heif"
            else -> "jpg"
        }
        val fallback = "shared_image_${index + 1}.$fallbackExt"
        return try {
            var raw: String? = null
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val col = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (col >= 0) raw = cursor.getString(col)
                }
            }
            val cleaned = (raw ?: "")
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace("..", "")
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .trim('_', '.')
                .take(100)
            if (cleaned.isNotEmpty()) cleaned else fallback
        } catch (_: Throwable) { fallback }
    }

    private fun copySharedImageToPayload(uri: Uri, index: Int, remainingBytes: Int): org.json.JSONObject? {
        if ((uri.scheme ?: "").lowercase() != "content" || remainingBytes <= 0) return null
        val mimeType = try { contentResolver.getType(uri) ?: "" } catch (_: Throwable) { "" }
        if (!mimeType.lowercase().startsWith("image/")) return null

        val shareDir = java.io.File(cacheDir, "incoming_share")
        if (!shareDir.exists()) shareDir.mkdirs()
        val canonicalBase = shareDir.canonicalPath + java.io.File.separator
        val tempFile = java.io.File(shareDir, "${java.util.UUID.randomUUID()}.tmp")
        if (!tempFile.canonicalPath.startsWith(canonicalBase)) return null

        return try {
            var totalRead = 0
            val buffer = ByteArray(16 * 1024)
            val input = contentResolver.openInputStream(uri) ?: return null
            input.use { stream ->
                java.io.FileOutputStream(tempFile).use { out ->
                    while (true) {
                        val read = stream.read(buffer)
                        if (read == -1) break
                        totalRead += read
                        if (totalRead > maxSharedImageBytes || totalRead > remainingBytes) {
                            return null
                        }
                        out.write(buffer, 0, read)
                    }
                }
            }
            if (totalRead <= 0) return null
            val bytes = tempFile.readBytes()
            val dataUrl = "data:$mimeType;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            org.json.JSONObject().apply {
                put("name", safeSharedDisplayName(uri, mimeType, index))
                put("type", mimeType)
                put("size", bytes.size)
                put("dataUrl", dataUrl)
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { if (tempFile.exists()) tempFile.delete() }
        }
    }

    private fun handleShareIntent(incoming: Intent?) {
        if (!shareTargetEnabled || incoming == null) return
        val action = incoming.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

        val title = (incoming.getStringExtra(Intent.EXTRA_SUBJECT) ?: "").take(maxSharedTextChars)
        val text = (incoming.getStringExtra(Intent.EXTRA_TEXT) ?: "").take(maxSharedTextChars)
        val url = extractFirstHttpUrl(text)
        val imageUris = readSharedImageUris(incoming)
        clearShareIntent(incoming)

        if (title.isBlank() && text.isBlank() && imageUris.isEmpty()) return

        pendingSharePreparing = true
        pendingSharePayloadJson = null
        pendingShareTargetUrl = null
        pendingShareAwaitingNavigation = false

        Thread {
            clearIncomingShareCache()
            val filesArray = org.json.JSONArray()
            var remaining = maxSharedTotalBytes
            for ((idx, uri) in imageUris.withIndex()) {
                if (activityDestroyed || remaining <= 0) break
                val item = copySharedImageToPayload(uri, idx, remaining)
                if (item != null) {
                    remaining -= item.optInt("size", 0)
                    filesArray.put(item)
                }
            }
            val payload = org.json.JSONObject().apply {
                put("title", title)
                put("text", text)
                put("url", url)
                put("files", filesArray)
            }
            val hasPayload = title.isNotBlank() || text.isNotBlank() || filesArray.length() > 0
            runOnUiThread {
                pendingSharePreparing = false
                if (activityDestroyed || !hasPayload || !::webView.isInitialized) return@runOnUiThread
                val targetUrl = buildShareTargetUrl() ?: return@runOnUiThread
                pendingSharePayloadJson = payload.toString()
                pendingShareTargetUrl = targetUrl

                val currentUrl = try { webView.url ?: "" } catch (_: Throwable) { "" }
                val currentMatchesTarget = try {
                    if (!hasRenderedContent || currentUrl.isBlank() || currentUrl == "about:blank" || isExternalHost(currentUrl)) {
                        false
                    } else {
                        val cur = Uri.parse(currentUrl)
                        val tgt = Uri.parse(targetUrl)
                        val curPath = (cur.encodedPath ?: "/").trimEnd('/').ifEmpty { "/" }
                        val tgtPath = (tgt.encodedPath ?: "/").trimEnd('/').ifEmpty { "/" }
                        cur.host.equals(tgt.host, ignoreCase = true) && curPath == tgtPath
                    }
                } catch (_: Throwable) { false }

                if (currentMatchesTarget) {
                    pendingShareAwaitingNavigation = false
                    dispatchPendingShareIfReady(currentUrl)
                } else {
                    pendingShareAwaitingNavigation = true
                    try { webView.loadUrl(targetUrl) } catch (_: Throwable) {}
                }
            }
        }.start()
    }

    private fun dispatchPendingShareIfReady(loadedUrl: String?) {
        if (!shareTargetEnabled || pendingSharePreparing || !::webView.isInitialized) return
        val payload = pendingSharePayloadJson ?: return
        if (loadedUrl.isNullOrBlank() || loadedUrl == "about:blank") return
        if (!loadedUrl.startsWith("http://", ignoreCase = true) && !loadedUrl.startsWith("https://", ignoreCase = true)) return
        if (isExternalHost(loadedUrl)) return

        val targetUrl = pendingShareTargetUrl
        if (pendingShareAwaitingNavigation && targetUrl != null) {
            val matchesTarget = try {
                val cur = Uri.parse(loadedUrl)
                val tgt = Uri.parse(targetUrl)
                val curPath = (cur.encodedPath ?: "/").trimEnd('/').ifEmpty { "/" }
                val tgtPath = (tgt.encodedPath ?: "/").trimEnd('/').ifEmpty { "/" }
                cur.host.equals(tgt.host, ignoreCase = true) && curPath == tgtPath
            } catch (_: Throwable) { false }
            if (!matchesTarget) return
        }

        pendingSharePayloadJson = null
        pendingShareTargetUrl = null
        pendingShareAwaitingNavigation = false

        val safeJson = payload
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        val js = "(function(){try{var d=$safeJson;window.__appductPendingShare=d;window.dispatchEvent(new CustomEvent('appduct:share-target',{detail:d}));}catch(e){}})();"
        try { webView.evaluateJavascript(js, null) } catch (_: Throwable) {}
    }

    /**
     * Ask Google Play whether a newer versionCode is available for this app and, if so,
     * start the FLEXIBLE in-app update flow. Safe no-op on non-Play installs (sideload,
     * F-Droid) or when Play Services is missing — those cases just throw and get swallowed.
     */
    private fun checkForPlayStoreUpdate() {
        try {
            val mgr = com.google.android.play.core.appupdate.AppUpdateManagerFactory.create(this)
            appUpdateManager = mgr
            mgr.registerListener(appUpdateListener)
            mgr.appUpdateInfo.addOnSuccessListener { info ->
                try {
                    val available = info.updateAvailability() ==
                        com.google.android.play.core.install.model.UpdateAvailability.UPDATE_AVAILABLE
                    val allowsFlexible = info.isUpdateTypeAllowed(
                        com.google.android.play.core.install.model.AppUpdateType.FLEXIBLE
                    )
                    if (available && allowsFlexible) {
                        mgr.startUpdateFlowForResult(
                            info,
                            com.google.android.play.core.install.model.AppUpdateType.FLEXIBLE,
                            this,
                            appUpdateRequestCode
                        )
                    } else if (info.installStatus() ==
                        com.google.android.play.core.install.model.InstallStatus.DOWNLOADED) {
                        // Update was already downloaded in a previous session — prompt to install.
                        showAppUpdateReadyPrompt()
                    }
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    // ---- Styled prompts ---------------------------------------------------------
    // Branded bottom card used for every in-app permission / update prompt: app icon
    // in a soft accent halo, clear headline, readable body, pill primary action.
    private fun promptAccentColor(): Int {
        val hc = "%%HEADER_COLOR%%"
        return try {
            if (hc.startsWith("#")) Color.parseColor(hc) else Color.parseColor("#2563EB")
        } catch (_: Throwable) { Color.parseColor("#2563EB") }
    }

    private fun showStyledPrompt(
        title: String,
        message: String,
        primary: String,
        secondary: String?,
        tip: String? = null,
        onPrimary: () -> Unit,
        onSecondary: () -> Unit = {},
        onDismiss: () -> Unit = {}
    ) {
        if (isFinishing || activityDestroyed) { onDismiss(); return }
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val night = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val accent = promptAccentColor()
        val surface = if (night) Color.parseColor("#1C1F26") else Color.WHITE
        val textMain = if (night) Color.parseColor("#F3F4F6") else Color.parseColor("#111827")
        val textSub = if (night) Color.parseColor("#A1A7B3") else Color.parseColor("#5B6170")
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        var acted = false

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(14), dp(24), dp(20))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(surface)
                cornerRadii = floatArrayOf(dp(28).toFloat(), dp(28).toFloat(), dp(28).toFloat(), dp(28).toFloat(), 0f, 0f, 0f, 0f)
            }
        }
        card.addView(View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(textSub and 0x55FFFFFF); cornerRadius = dp(3).toFloat()
            }
        }, LinearLayout.LayoutParams(dp(40), dp(4)).apply { bottomMargin = dp(20) })

        val halo = FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor((accent and 0x00FFFFFF) or 0x22000000)
            }
        }
        val icon = android.widget.ImageView(this).apply {
            try { setImageDrawable(packageManager.getApplicationIcon(packageName)) } catch (_: Throwable) {}
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }
        halo.addView(icon, FrameLayout.LayoutParams(dp(52), dp(52), android.view.Gravity.CENTER))
        card.addView(halo, LinearLayout.LayoutParams(dp(84), dp(84)).apply { bottomMargin = dp(18) })

        card.addView(TextView(this).apply {
            text = title; setTextColor(textMain); textSize = 21f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        card.addView(TextView(this).apply {
            text = message; setTextColor(textSub); textSize = 15f
            setLineSpacing(dp(3).toFloat(), 1f); gravity = android.view.Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(if (tip.isNullOrBlank()) 24 else 14) })

        if (!tip.isNullOrBlank()) {
            card.addView(TextView(this).apply {
                text = "💡  " + tip.trim(); setTextColor(textMain); textSize = 13.5f
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor((accent and 0x00FFFFFF) or 0x1A000000); cornerRadius = dp(14).toFloat()
                }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(22) })
        }

        card.addView(TextView(this).apply {
            text = primary; setTextColor(Color.WHITE); textSize = 16f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            isClickable = true; isFocusable = true
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x33FFFFFF),
                android.graphics.drawable.GradientDrawable().apply { setColor(accent); cornerRadius = dp(28).toFloat() },
                null)
            elevation = dp(2).toFloat()
            setOnClickListener { acted = true; dialog.dismiss(); onPrimary() }
        }, LinearLayout.LayoutParams(-1, dp(54)))

        if (secondary != null) {
            card.addView(TextView(this).apply {
                text = secondary; setTextColor(textSub); textSize = 15f
                gravity = android.view.Gravity.CENTER
                isClickable = true; isFocusable = true
                setOnClickListener { acted = true; dialog.dismiss(); onSecondary() }
            }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(6) })
        }

        dialog.setContentView(card)
        dialog.setCancelable(true)
        dialog.setOnDismissListener { if (!acted) onSecondary(); onDismiss() }
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(android.view.Gravity.BOTTOM)
            setDimAmount(0.55f)
            attributes = attributes.apply { windowAnimations = android.R.style.Animation_InputMethod }
        }
        try { dialog.show() } catch (_: Throwable) { onDismiss() }
    }

    private fun showAppUpdateReadyPrompt() {
        try {
            val appName = try { applicationInfo.loadLabel(packageManager).toString() } catch (_: Throwable) { "App" }
            showStyledPrompt(
                title = "Update ready",
                message = "A fresh version of $appName is ready. Restart to enjoy the latest improvements.",
                primary = "Restart now", secondary = "Later",
                onPrimary = { try { appUpdateManager?.completeUpdate() } catch (_: Throwable) {} })
        } catch (_: Throwable) {}
    }


    /**
     * On-demand biometric prompt for the wrapped web login page. Triggered from JS via
     *     window.AndroidBiometric.authenticate(callbackName)
     * where `callbackName` is a global function on the page that will receive
     * "success" / "failed" / "unavailable" / "cancelled" / "error:<msg>".
     */
    private fun promptBiometric(onResult: (String) -> Unit) {
        if (!biometricEnabled) { onResult("unavailable"); return }
        try {
            val authenticators = androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
            val bm = androidx.biometric.BiometricManager.from(this)
            if (bm.canAuthenticate(authenticators) != androidx.biometric.BiometricManager.BIOMETRIC_SUCCESS) {
                onResult("unavailable"); return
            }
            val executor = androidx.core.content.ContextCompat.getMainExecutor(this)
            val appLabel = try { applicationInfo.loadLabel(packageManager).toString() } catch (_: Throwable) { "App" }
            val prompt = androidx.biometric.BiometricPrompt(this, executor,
                object : androidx.biometric.BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: androidx.biometric.BiometricPrompt.AuthenticationResult) {
                        onResult("success")
                    }
                    override fun onAuthenticationFailed() { /* keep prompt open — user can retry */ }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        when (errorCode) {
                            androidx.biometric.BiometricPrompt.ERROR_USER_CANCELED,
                            androidx.biometric.BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                            androidx.biometric.BiometricPrompt.ERROR_CANCELED -> onResult("cancelled")
                            androidx.biometric.BiometricPrompt.ERROR_LOCKOUT,
                            androidx.biometric.BiometricPrompt.ERROR_LOCKOUT_PERMANENT -> onResult("failed")
                            else -> onResult("error:" + errString.toString())
                        }
                    }
                })
            val info = androidx.biometric.BiometricPrompt.PromptInfo.Builder()
                .setTitle("Sign in to $appLabel")
                .setSubtitle("Use your fingerprint or face to continue")
                .setAllowedAuthenticators(authenticators)
                .setNegativeButtonText("Cancel")
                .build()
            prompt.authenticate(info)
        } catch (t: Throwable) {
            onResult("error:" + (t.message ?: t.javaClass.simpleName))
        }
    }



    /**
     * Detects whether the user has something in flight that a reload would disrupt:
     * playing video/audio, fullscreen media, dirty form input, focused contentEditable,
     * or an in-progress file picker. The result is delivered async on the UI thread.
     */
    private fun isUserBusy(callback: (Boolean) -> Unit) {
        if (isPickingFile || fullscreenView != null || mediaCaptureActive) { callback(true); return }
        if (!::webView.isInitialized) { callback(false); return }
        val js = """(function(){try{
            var m=document.querySelectorAll('video,audio');
            for(var i=0;i<m.length;i++){if(!m[i].paused && !m[i].ended && m[i].currentTime>0)return 'busy';}
            if(document.fullscreenElement)return 'busy';
            var ae=document.activeElement;
            if(ae){
              var t=(ae.tagName||'').toLowerCase();
              if(t==='input'||t==='textarea'||t==='select')return 'busy';
              if(ae.isContentEditable)return 'busy';
            }
            var forms=document.querySelectorAll('form');
            for(var j=0;j<forms.length;j++){
              var els=forms[j].elements||[];
              for(var k=0;k<els.length;k++){
                var e=els[k];var ty=(e.type||'').toLowerCase();
                if(ty==='hidden'||ty==='submit'||ty==='button')continue;
                if(ty==='checkbox'||ty==='radio'){if(e.checked!==e.defaultChecked)return 'busy';}
                else if(e.value!=null && e.defaultValue!=null && e.value!==e.defaultValue && String(e.value).length>0)return 'busy';
              }
            }
            return 'idle';
        }catch(e){return 'idle';}})();""".trimIndent()
        try {
            webView.evaluateJavascript(js) { value ->
                val v = (value ?: "").replace("\"", "")
                callback(v == "busy")
            }
        } catch (_: Exception) { callback(false) }
    }

    /**
     * Warms DNS, TCP and TLS to the wrapped site on a background thread while the splash is
     * up. The WebView reuses the OS DNS cache and the server-side connection warm-up, so the
     * first real navigation skips most of the handshake cost. Best-effort: never throws.
     */
    private fun prewarmWebsiteConnection() {
        if (prewarmedConnection) return
        prewarmedConnection = true
        val target = websiteUrl
        if (target.isBlank() || !target.startsWith("http")) return
        Thread {
            try {
                val url = java.net.URL(target)
                try { java.net.InetAddress.getAllByName(url.host) } catch (_: Exception) {}
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "HEAD"
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "AppductPrewarm/1.0")
                conn.setRequestProperty("X-Appduct-Prewarm", "1")
                try {
                    conn.responseCode
                } finally {
                    try { conn.disconnect() } catch (_: Exception) {}
                }
            } catch (_: Throwable) {}
        }.apply { isDaemon = true; priority = Thread.NORM_PRIORITY }.start()
    }



    /**
     * Hard cap for the splash: whatever happens with the page load, the splash goes away
     * after maxSplashDurationMs so the user is never stuck staring at branding.
     */
    private fun scheduleSplashCap() {
        if (splashCapScheduled) return
        splashCapScheduled = true
        Handler(Looper.getMainLooper()).postDelayed({
            splashCapScheduled = false
            if (!splashDismissed) {
                splashShownAt = 0L
                if (!hasRenderedContent && !landingEnabled) {
                    if (!isNetworkAvailable()) {
                        showError("Please check your internet connection and try again.")
                    } else {
                        // Network is active; page load is simply taking longer or user was
                        // interacting with a permission prompt. Dismiss splash and ensure webView is visible.
                        if (errorView.visibility != View.VISIBLE) {
                            webView.visibility = View.VISIBLE
                            swipeRefresh.visibility = View.VISIBLE
                        }
                        dismissSplash()
                    }
                } else {
                    dismissSplash()
                }
            }
        }, maxSplashDurationMs)
    }

    private fun dismissSplash() {
        if (splashDismissed) return
        // Load-aware: dismiss as soon as the page paints, but keep a short minimum so the
        // splash never flashes. The hard cap in scheduleSplashCap() bounds the wait at 10s.
        val shownFor = android.os.SystemClock.elapsedRealtime() - splashShownAt
        if (splashShownAt > 0L && shownFor < minSplashDurationMs) {
            Handler(Looper.getMainLooper()).postDelayed(
                { dismissSplash() }, minSplashDurationMs - shownFor
            )
            return
        }

        splashDismissed = true
        if (!landingEnabled && errorView.visibility != View.VISIBLE) {
            webView.visibility = View.VISIBLE
            swipeRefresh.visibility = View.VISIBLE
        }
        val fadeOut = AlphaAnimation(1f, 0f)
        fadeOut.duration = 400
        fadeOut.fillAfter = true
        splashView.startAnimation(fadeOut)
        Handler(Looper.getMainLooper()).postDelayed({
            splashView.visibility = View.GONE
            if (!landingEnabled && errorView.visibility != View.VISIBLE) {
                webView.visibility = View.VISIBLE
                swipeRefresh.visibility = View.VISIBLE
            }
            if (batteryOptimizationEnabled || keepAliveEnabled || pushEnabled) {
                triggerStartupPermissionsSequence()
            }
        }, 420)
    }

    /**
     * Single source of truth for leaving fullscreen video. Detaches the fullscreen holder,
     * makes the page content visible again, restores orientation and the normal (inset-aware)
     * window layout. Safe to call multiple times and safe to call when we were never in
     * fullscreen — this is what prevents the app from getting stuck on a blank/hidden page
     * when a player exits fullscreen without a matching onHideCustomView.
     */
    private fun exitFullscreenAndRestoreContent() {
        try {
            fullscreenContainer.removeAllViews()
            fullscreenContainer.visibility = View.GONE
        } catch (_: Exception) {}
        fullscreenRoot?.let { fr ->
            try {
                fr.removeAllViews()
                fr.visibility = View.GONE
                (fr.parent as? android.view.ViewGroup)?.removeView(fr)
            } catch (_: Exception) {}
        }
        val cb = fullscreenCallback
        fullscreenView = null
        fullscreenCallback = null
        try { cb?.onCustomViewHidden() } catch (_: Exception) {}

        restoreContentVisibility()

        // Restore the pre-fullscreen orientation lock (e.g. portrait).
        try { requestedOrientation = preFullscreenOrientation } catch (_: Exception) {}

        // Restore normal (non edge-to-edge) window layout so app chrome sits below the
        // status bar again after leaving fullscreen.
        try {
            window.clearFlags(
                android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN or
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            )
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, true)
            (fullscreenContainer.parent as? View)?.fitsSystemWindows = true
            window.statusBarColor = preFullscreenStatusBarColor
            window.navigationBarColor = preFullscreenNavigationBarColor
            window.setBackgroundDrawable(
                preFullscreenWindowBackground
                    ?: android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            )
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                }
            }
            androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
                .show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            androidx.core.view.ViewCompat.requestApplyInsets(window.decorView)
        } catch (_: Throwable) {}

        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
    }

    /**
     * Re-applies immersive mode after rotation, focus changes, or a transient system-bar
     * reveal. The custom video is attached to DecorView itself so no AppCompat/content-root
     * background or inset frame can be drawn above or around it.
     */
    private fun applyFullscreenWindowMode() {
        val holder = fullscreenRoot ?: return
        try {
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
            window.addFlags(
                android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN or
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            )
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                window.isStatusBarContrastEnforced = false
                window.isNavigationBarContrastEnforced = false
            }
            androidx.core.view.WindowInsetsControllerCompat(window, holder).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
                systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat
                    .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            }
            androidx.core.view.ViewCompat.requestApplyInsets(holder)
        } catch (_: Throwable) {}

        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )
    }

    /** Re-show the page (or native landing) after fullscreen, without fighting landing mode. */
    private fun restoreContentVisibility() {
        try {
            if (landingEnabled && landingContainer?.visibility == View.VISIBLE) {
                // Native landing page is the current screen — leave it on top.
                swipeRefresh.visibility = View.GONE
            } else if (errorView.visibility == View.VISIBLE) {
                swipeRefresh.visibility = View.GONE
            } else {
                swipeRefresh.visibility = View.VISIBLE
                if (splashDismissed) webView.visibility = View.VISIBLE
            }
            if (%%BOTTOM_NAV%%) bottomNav.visibility = View.VISIBLE
        } catch (_: Exception) {}
    }

    /**
     * Defensive guard: if we are not in fullscreen but the page container was left hidden
     * (orphaned fullscreen state, activity recreated mid-playback, player crash), bring the
     * content back. Called from lifecycle/page callbacks so the app can never stay blank.
     */
    private fun ensureContentVisible() {
        if (fullscreenView != null) return
        if (errorView.visibility == View.VISIBLE) return
        try {
            val stuckHolderAttached = fullscreenRoot?.parent != null
            val contentHidden = (swipeRefresh.visibility != View.VISIBLE || (splashDismissed && webView.visibility != View.VISIBLE)) &&
                !(landingEnabled && landingContainer?.visibility == View.VISIBLE)
            if (stuckHolderAttached || contentHidden || fullscreenContainer.visibility == View.VISIBLE) {
                exitFullscreenAndRestoreContent()
            }
        } catch (_: Exception) {}
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && fullscreenView != null) {
            // Rotation and transient system UI can reset immersive flags after the video
            // view was attached. Re-hide bars only while a custom video view is active.
            applyFullscreenWindowMode()
        }
    }


    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(offlineMode: Boolean) {
        // Enable cookies (1st-party + 3rd-party) and persist them across sessions
        try {
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(webView, true)
            // Trust standard HTTP cache headers and ETags across launches for fast startup.

            // Let the service worker function normally — many real-time SPAs route background
            // status polls, push handlers, and offline queues through their SW. Overriding the
            // ServiceWorkerClient here (even with a null-returning shouldInterceptRequest) was
            // blocking those fetches and killing the "documents uploaded → tick → submit → success"
            // flow. We keep SW cache at LOAD_DEFAULT so the SW's own Cache API works as designed.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                try {
                    ServiceWorkerController.getInstance().serviceWorkerWebSettings.apply {
                        cacheMode = WebSettings.LOAD_DEFAULT
                        blockNetworkLoads = false
                        allowContentAccess = true
                    }
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            blockNetworkLoads = false
            // Never relax file-origin security to enable HTTPS embeds. DOM storage and
            // third-party cookies above apply to frames too; CORS, SameSite and iframe
            // Permissions-Policy must still be configured by the embedding website.
            @Suppress("DEPRECATION")
            setAllowFileAccessFromFileURLs(false)
            @Suppress("DEPRECATION")
            setAllowUniversalAccessFromFileURLs(false)
            // Offline Mode: stay browser-equivalent while online (so the HTTP cache fills with
            // fresh, revalidated content) and fall back to cache-only when the network is gone.
            // Always start network-first: cold-launch connectivity checks can falsely report offline,
            // and cache-only mode starves live streams/APIs (ERR_CACHE_MISS -> "stream offline").
            cacheMode = WebSettings.LOAD_DEFAULT

            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            // Support target=_blank / window.open so we can route share-link popups to the OS
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            // Compatibility fix — many sites (payment flows, upload/status pollers, SPA
            // routers that redirect after POST) detect Android WebView by the "; wv)"
            // marker in the default UA and disable background fetch / XHR / redirect
            // handling. Strip the "wv" flag so the site treats the app like Chrome and
            // real-time background flows (polling for uploaded documents, ticking
            // checkboxes, redirecting to a success page after final submit) behave
            // exactly as they do in the browser.
            try {
                val original = userAgentString ?: ""
                val cleaned = original
                    .replace(Regex("\\s*;\\s*wv"), "")
                    .replace(Regex("Version/[0-9.]+\\s*"), "")
                if (cleaned.isNotBlank() && cleaned != original) {
                    userAgentString = cleaned
                }
            } catch (_: Exception) {}
        }
        // Suppress the system autofill / password-manager sheet ("Sign in to <App>" with the
        // fingerprint prompt) that Android pops up whenever ANY input inside the WebView gains
        // focus. In a browser this sheet is gated behind the user tapping the key icon, but a
        // wrapped WebView is treated as a native form, so the biometric prompt appeared on every
        // field tap. Biometric login stays available through the site's own
        // "Sign in with biometrics" button, which calls the AndroidBiometric bridge explicitly.
        try {
            @Suppress("DEPRECATION")
            webView.settings.saveFormData = false
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                webView.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                try {
                    getSystemService(android.view.autofill.AutofillManager::class.java)?.disableAutofillServices()
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
        // Enable WebView remote debugging on debug builds so background XHR / fetch
        // failures can be inspected with chrome://inspect. Safe no-op in release.
        try {
            if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                WebView.setWebContentsDebuggingEnabled(true)
            }
        } catch (_: Exception) {}
        // Expose a native share bridge so navigator.share() opens the OS share sheet
        try { webView.addJavascriptInterface(NativeShareBridge(), "AndroidShareBridge") } catch (_: Exception) {}
        // Expose biometric auth bridge so the wrapped login page can trigger the OS
        // fingerprint / face prompt from a "Sign in with biometrics" button.
        try { webView.addJavascriptInterface(NativeBiometricBridge(), "AndroidBiometric") } catch (_: Exception) {}

        // Enable file downloads triggered from the wrapped site (links with download attr,
        // Content-Disposition: attachment, generated PDFs, images, etc). For http(s) URLs we
        // hand off to Android's DownloadManager which shows a notification and saves to the
        // public Downloads folder; for data: URIs we decode and write the bytes directly so
        // sites that build files in JS still work. After completion we offer to open the file.
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            try {
                val resolvedName = try {
                    URLUtil.guessFileName(url, contentDisposition, mimeType)
                } catch (_: Exception) { "download" }
                if (url.startsWith("data:", ignoreCase = true)) {
                    saveDataUriToDownloads(url, resolvedName, mimeType)
                    return@setDownloadListener
                }
                if (url.startsWith("blob:", ignoreCase = true)) {
                    // WebView cannot download blob: URLs directly — they only exist inside the
                    // page's JS context. Inject a fetcher that reads the blob with FileReader
                    // and hands the bytes back to Kotlin via AndroidShareBridge.saveBase64.
                    val safeName = org.json.JSONObject.quote(resolvedName)
                    val safeMime = org.json.JSONObject.quote(mimeType ?: "application/octet-stream")
                    val safeUrl = org.json.JSONObject.quote(url)
                    val js = "(function(){try{var x=new XMLHttpRequest();x.open('GET',$safeUrl,true);x.responseType='blob';" +
                        "x.onload=function(){try{var b=x.response;var r=new FileReader();" +
                        "r.onloadend=function(){try{var s=String(r.result||'');var i=s.indexOf(',');var d=i>=0?s.substring(i+1):'';" +
                        "AndroidShareBridge.saveBase64(d,$safeName,$safeMime);}catch(e){AndroidShareBridge.toast('Save failed: '+e);}};" +
                        "r.onerror=function(){AndroidShareBridge.toast('Read failed');};r.readAsDataURL(b);" +
                        "}catch(e){AndroidShareBridge.toast('Blob error: '+e);}};" +
                        "x.onerror=function(){AndroidShareBridge.toast('Download failed');};x.send();" +
                        "}catch(e){AndroidShareBridge.toast('Blob fetch error: '+e);}})();"
                    webView.evaluateJavascript(js, null)
                    return@setDownloadListener
                }
                val request = android.app.DownloadManager.Request(Uri.parse(url)).apply {
                    setMimeType(mimeType)
                    addRequestHeader("User-Agent", userAgent ?: webView.settings.userAgentString)
                    addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url) ?: "")
                    setTitle(resolvedName)
                    setDescription("Downloading $resolvedName")
                    setNotificationVisibility(
                        android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                    )
                    setDestinationInExternalPublicDir(
                        android.os.Environment.DIRECTORY_DOWNLOADS, resolvedName
                    )
                    allowScanningByMediaScanner()
                }
                val dm = getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager
                dm.enqueue(request)
                android.widget.Toast.makeText(
                    this, "Downloading $resolvedName", android.widget.Toast.LENGTH_SHORT
                ).show()
            } catch (e: Exception) {
                try {
                    android.widget.Toast.makeText(
                        this, "Download could not be completed. Please try again.",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                } catch (_: Exception) {}
            }
        }


        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                navigationSequence++
                // Only non-web schemes are re-routed here; http(s) routing happens in
                // shouldOverrideUrlLoading. Never blank the app's own website.
                if (!url.isNullOrBlank() && !url.startsWith("http", ignoreCase = true) &&
                    !url.startsWith("about:", ignoreCase = true) && handleExternalUrl(url)) {
                    try { view?.stopLoading() } catch (_: Exception) {}
                    if (view?.canGoBack() == true) try { view.goBack() } catch (_: Exception) {}
                    return
                }
                progressBar.visibility = View.GONE
                // A brand-new document holds no capture yet; clear the flag so a stale value
                // from the previous page can never block reloads (or keep the call audio mode).
                setMediaCaptureActiveInternal(false)
                injectNativeShareShim(view)
                injectBiometricLoginShim(view)
                injectRealtimeCompletionShim(view)
                injectMediaCaptureShim(view)
                injectBackgroundAlertShim(view)
            }
            // First actual paint of the page — dismiss the splash here (load-aware) rather
            // than waiting for every sub-resource to finish downloading.
            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                if (!url.isNullOrBlank() && url != "about:blank") {
                    if (mainFrameErrorOccurred) return
                    recoveringFailedPage = false
                    failedPageUrl = null
                    mainFrameErrorOccurred = false
                    loadRetryCount = 0
                    triedCacheFallback = false
                    hasRenderedContent = true
                    // A successful cached fallback must not pin later requests to cache-only.
                    applyOfflineCacheMode()
                    errorView.visibility = View.GONE
                    swipeRefresh.visibility = View.VISIBLE
                    webView.visibility = View.VISIBLE
                    progressBar.visibility = View.GONE
                    dismissSplash()
                    ensureContentVisible()
                }
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                if (mainFrameErrorOccurred || errorView.visibility == View.VISIBLE) {
                    progressBar.visibility = View.GONE
                    swipeRefresh.isRefreshing = false
                    return
                }
                if (!url.isNullOrBlank() && url != "about:blank") {
                    recoveringFailedPage = false
                    failedPageUrl = null
                    loadRetryCount = 0
                    triedCacheFallback = false
                    hasRenderedContent = true
                    applyOfflineCacheMode()
                    if (!landingEnabled) {
                        webView.visibility = View.VISIBLE
                        swipeRefresh.visibility = View.VISIBLE
                    }
                    errorView.visibility = View.GONE
                }
                progressBar.visibility = View.GONE
                swipeRefresh.isRefreshing = false
                injectNativeShareShim(view)
                injectBiometricLoginShim(view)
                injectRealtimeCompletionShim(view)
                injectMediaCaptureShim(view)
                injectBackgroundAlertShim(view)
                dispatchPushTokenToPage()
                dispatchPendingShareIfReady(url)
                try { CookieManager.getInstance().flush() } catch (_: Exception) {}
                resetLandingRootHistoryIfNeeded(url)
                dismissSplash()
                // Never leave the page container hidden by an orphaned fullscreen session.
                ensureContentVisible()

                // Pre-warm offline cache once per launch when Offline Mode is on and we're online
                if (offlineMode && !prewarmDone && isNetworkAvailable() && !mediaCaptureActive) {
                    prewarmDone = true
                    Handler(Looper.getMainLooper()).postDelayed({ prewarmOfflineCache() }, 1500)
                }
                // AdMob: count this page load and possibly show an interstitial.
                if (!url.isNullOrBlank() && url != "about:blank") {
                    maybeShowInterstitial(url)
                }
            }


            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) {
                    val reqUrl = request.url?.toString() ?: ""
                    if (reqUrl.startsWith("about:") || reqUrl.startsWith("data:") || reqUrl.startsWith("blob:")) return
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                        val code = error?.errorCode ?: 0
                        val desc = error?.description?.toString() ?: ""
                        if (code == WebViewClient.ERROR_UNKNOWN && (desc.contains("net::ERR_ABORTED") || desc.contains("cancelled"))) {
                            return
                        }
                    }
                    try { view?.stopLoading() } catch (_: Exception) {}
                    mainFrameErrorOccurred = true
                    failedPageUrl = reqUrl
                    handleMainFrameLoadError(view)
                }
            }

            @Suppress("DEPRECATION")
            override fun onReceivedError(
                view: WebView?, errorCode: Int, description: String?, failingUrl: String?
            ) {
                // API 23+ already delivers the main-frame callback above. Processing both
                // consumes retries twice and can turn one DNS hiccup into an offline loop.
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) return
                // This deprecated callback also fires for failed images and scripts. Only
                // handle it when it identifies the active top-level page; the modern callback
                // above handles main-frame errors on supported Android versions.
                val activeUrl = view?.url
                if (failingUrl.isNullOrBlank() ||
                    failingUrl.startsWith("about:") || failingUrl.startsWith("data:") || failingUrl.startsWith("blob:") ||
                    (failingUrl != activeUrl && failingUrl != websiteUrl)) return
                if (description?.contains("net::ERR_ABORTED") == true || description?.contains("cancelled") == true) return
                try { view?.stopLoading() } catch (_: Exception) {}
                mainFrameErrorOccurred = true
                failedPageUrl = failingUrl
                handleMainFrameLoadError(view)
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                try { handler?.cancel() } catch (_: Exception) {}
                try { view?.stopLoading() } catch (_: Exception) {}
                mainFrameErrorOccurred = true
                failedPageUrl = error?.url ?: view?.url ?: websiteUrl
                handleMainFrameLoadError(view)
            }

            override fun onReceivedHttpError(
                view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?
            ) {
                if (request?.isForMainFrame == true) {
                    val code = errorResponse?.statusCode ?: 0
                    if (code >= 500) {
                        try { view?.stopLoading() } catch (_: Exception) {}
                        mainFrameErrorOccurred = true
                        failedPageUrl = request.url?.toString() ?: websiteUrl
                        handleMainFrameLoadError(view)
                    }
                }
            }
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (handleExternalUrl(url)) {
                    try { view?.stopLoading() } catch (_: Exception) {}
                    return true
                }
                return false
            }

            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url.isNullOrBlank()) return false
                if (handleExternalUrl(url)) {
                    try { view?.stopLoading() } catch (_: Exception) {}
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                if (request.isForMainFrame && isBlockedExternalPage(url)) {
                    runOnUiThread {
                        try { view?.stopLoading() } catch (_: Exception) {}
                        try { handleExternalUrl(url) } catch (_: Exception) {}
                    }
                    return emptyWebResponse()
                }
                return null
            }

            @Suppress("DEPRECATION")
            override fun shouldInterceptRequest(view: WebView?, url: String?): WebResourceResponse? {
                if (!url.isNullOrBlank() && isBlockedExternalPage(url)) {
                    runOnUiThread {
                        try { view?.stopLoading() } catch (_: Exception) {}
                        try { handleExternalUrl(url) } catch (_: Exception) {}
                    }
                    return emptyWebResponse()
                }
                return null
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback

                // Build base content intent honoring the website's accept attribute
                val acceptTypes = fileChooserParams?.acceptTypes?.filter { it.isNotBlank() } ?: emptyList()
                val mimeType = when {
                    acceptTypes.isEmpty() -> "*/*"
                    acceptTypes.size == 1 && acceptTypes[0].startsWith(".") -> "*/*"
                    acceptTypes.size == 1 -> acceptTypes[0]
                    else -> "*/*"
                }
                val allowMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE

                val contentIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = mimeType
                    if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    if (acceptTypes.size > 1) {
                        putExtra(Intent.EXTRA_MIME_TYPES, acceptTypes.toTypedArray())
                    }
                }

                // Wrap in a chooser so the user always gets a clean picker
                val chooser = Intent.createChooser(contentIntent, "Select file")

                // Optionally offer camera capture when site asks for image/video
                val extras = mutableListOf<Intent>()
                if (acceptTypes.any { it.startsWith("image/") } || mimeType == "*/*") {
                    Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).also {
                        if (it.resolveActivity(packageManager) != null) extras.add(it)
                    }
                }
                if (acceptTypes.any { it.startsWith("video/") }) {
                    Intent(android.provider.MediaStore.ACTION_VIDEO_CAPTURE).also {
                        if (it.resolveActivity(packageManager) != null) extras.add(it)
                    }
                }
                if (extras.isNotEmpty()) {
                    chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, extras.toTypedArray())
                }

                try {
                    isPickingFile = true
                    pickerLaunchedAt = System.currentTimeMillis()
                    fileChooserLauncher.launch(chooser)
                } catch (e: Exception) {
                    isPickingFile = false
                    pickerLaunchedAt = 0L
                    fileUploadCallback?.onReceiveValue(null)
                    fileUploadCallback = null
                    try {
                        android.widget.Toast.makeText(
                            this@MainActivity,
                            "Could not open file picker: ${e.message ?: e.javaClass.simpleName}",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    } catch (_: Exception) {}
                    return false
                }
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                // Grant camera/microphone access when the wrapped website requests it (getUserMedia,
                // QR scanners, video chat). We first ensure the underlying OS-level CAMERA /
                // RECORD_AUDIO permissions are granted, otherwise PermissionRequest.grant() succeeds
                // but capture still fails with NotAllowedError.
                if (request == null) return
                runOnUiThread {
                    try {
                        val resources = request.resources
                        val needed = mutableListOf<String>()
                        if (resources.any { it == PermissionRequest.RESOURCE_VIDEO_CAPTURE }) {
                            if (androidx.core.content.ContextCompat.checkSelfPermission(
                                    this@MainActivity, android.Manifest.permission.CAMERA
                                ) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                needed.add(android.Manifest.permission.CAMERA)
                            }
                        }
                        if (resources.any { it == PermissionRequest.RESOURCE_AUDIO_CAPTURE }) {
                            if (androidx.core.content.ContextCompat.checkSelfPermission(
                                    this@MainActivity, android.Manifest.permission.RECORD_AUDIO
                                ) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                needed.add(android.Manifest.permission.RECORD_AUDIO)
                            }
                        }
                        if (needed.isEmpty()) {
                            request.grant(resources)
                        } else {
                            pendingMediaRequest = request
                            androidx.core.app.ActivityCompat.requestPermissions(
                                this@MainActivity, needed.toTypedArray(), 2003
                            )
                        }
                    } catch (_: Exception) { try { request.deny() } catch (_: Exception) {} }
                }
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                // Grant the WebView's per-origin permission, then make sure the
                // OS-level location permission is granted too — otherwise the
                // wrapped site reports "Location Unavailable".
                pendingGeoOrigin = origin
                pendingGeoCallback = callback
                val fine = androidx.core.content.ContextCompat.checkSelfPermission(
                    this@MainActivity, android.Manifest.permission.ACCESS_FINE_LOCATION
                )
                val coarse = androidx.core.content.ContextCompat.checkSelfPermission(
                    this@MainActivity, android.Manifest.permission.ACCESS_COARSE_LOCATION
                )
                if (fine == android.content.pm.PackageManager.PERMISSION_GRANTED ||
                    coarse == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    callback?.invoke(origin, true, false)
                    pendingGeoOrigin = null
                    pendingGeoCallback = null
                } else {
                    androidx.core.app.ActivityCompat.requestPermissions(
                        this@MainActivity,
                        arrayOf(
                            android.Manifest.permission.ACCESS_FINE_LOCATION,
                            android.Manifest.permission.ACCESS_COARSE_LOCATION
                        ),
                        2002
                    )
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                // Idempotency guard: some players call onShowCustomView twice. Per the
                // WebChromeClient contract we must reject the second request, otherwise the
                // first callback is orphaned and onHideCustomView never restores the page,
                // leaving the app showing a blank/hidden screen.
                if (fullscreenView != null) {
                    try { callback?.onCustomViewHidden() } catch (_: Exception) {}
                    return
                }
                if (view == null) {
                    try { callback?.onCustomViewHidden() } catch (_: Exception) {}
                    return
                }
                fullscreenView = view
                fullscreenCallback = callback
                webView.visibility = View.GONE

                swipeRefresh.visibility = View.GONE
                bottomNav.visibility = View.GONE
                // Save the current orientation lock so we can restore it when the user exits
                // fullscreen. During fullscreen video/media playback we force landscape via
                // SCREEN_ORIENTATION_SENSOR_LANDSCAPE — this rotates to landscape regardless of
                // the user's system-level auto-rotate setting (which SENSOR would otherwise
                // respect), and still allows flipping between the two landscape orientations
                // based on how the device is held. Matches YouTube / native player UX.
                preFullscreenOrientation = requestedOrientation
                preFullscreenStatusBarColor = window.statusBarColor
                preFullscreenNavigationBarColor = window.navigationBarColor
                preFullscreenWindowBackground = window.decorView.background

                // TRUE edge-to-edge: attach the video view directly to the window's content
                // root (NOT the ConstraintLayout, whose fitsSystemWindows padding/constraints
                // would leave black borders around the video). Insets are consumed so the
                // system never pads this container.
                try {
                    window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK))

                    // Strip any inset padding the app root may already carry.
                    (fullscreenContainer.parent as? View)?.apply {
                        fitsSystemWindows = false
                        setPadding(0, 0, 0, 0)
                    }

                    // android.R.id.content is still an inset-aware AppCompat surface and can
                    // expose its light window background as a white frame on Android 15/16.
                    // DecorView is the only host that spans the complete physical window.
                    val decorRoot = window.decorView as android.view.ViewGroup
                    val holder = fullscreenRoot ?: FrameLayout(this@MainActivity).also { fr ->
                        fr.setBackgroundColor(android.graphics.Color.BLACK)
                        fr.fitsSystemWindows = false
                        fr.elevation = Float.MAX_VALUE
                        fr.isClickable = true
                        fr.isFocusable = true
                        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(fr) { v, _ ->
                            v.setPadding(0, 0, 0, 0)
                            androidx.core.view.WindowInsetsCompat.CONSUMED
                        }
                        fullscreenRoot = fr
                    }
                    if (holder.parent == null) {
                        decorRoot.addView(
                            holder,
                            FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.MATCH_PARENT
                            )
                        )
                    }
                    holder.removeAllViews()
                    (view.parent as? android.view.ViewGroup)?.removeView(view)
                    view.setBackgroundColor(android.graphics.Color.BLACK)
                    view.setPadding(0, 0, 0, 0)
                    holder.addView(
                        view,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        ).also { it.gravity = android.view.Gravity.FILL }
                    )
                    holder.visibility = View.VISIBLE
                    holder.bringToFront()
                    holder.requestFocus()

                    // Hide bars after the holder is attached, then repeat on the next frame;
                    // orientation changes can otherwise restore a white navigation-bar scrim.
                    applyFullscreenWindowMode()
                    holder.post { if (fullscreenView != null) applyFullscreenWindowMode() }
                } catch (_: Throwable) {
                    // Fallback to the in-layout container if decor attachment fails.
                    fullscreenContainer.addView(view)
                    fullscreenContainer.visibility = View.VISIBLE
                }

                applyFullscreenWindowMode()
                // Rotate only after the black edge-to-edge surface is attached. Rotating
                // earlier exposes the theme window for a frame on slower devices/OEM skins.
                requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            override fun onHideCustomView() {
                exitFullscreenAndRestoreContent()
            }




            // Return a 1x1 transparent bitmap so WebView does NOT overlay its default gray
            // "play triangle on gray gradient" placeholder on top of <video> elements. This
            // lets the site's own poster="" image (or CSS background-color like black) show
            // through — otherwise the built app appears to "refuse" the poster the site set.
            override fun getDefaultVideoPoster(): Bitmap? {
                return try {
                    Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                } catch (_: Exception) { super.getDefaultVideoPoster() }
            }

            // Suppress the native "Confirm Navigation" dialog that the WebView would otherwise
            // show whenever the wrapped page (or our own reload) triggers a JS `beforeunload`
            // handler. Many sites attach beforeunload for analytics/forms, and combined with our
            // resume-reload it caused a popup on every screen-off/on cycle. Silently allow the
            // navigation so the user is never prompted inside the app shell.
            override fun onJsBeforeUnload(
                view: WebView?, url: String?, message: String?, result: JsResult?
            ): Boolean {
                result?.confirm()
                return true
            }

            override fun onJsAlert(
                view: WebView?, url: String?, message: String?, result: JsResult?
            ): Boolean {
                if (isFinishing || isDestroyed) {
                    result?.cancel()
                    return true
                }
                try {
                    val appName = try { applicationInfo.loadLabel(packageManager).toString() } catch (_: Throwable) { "Alert" }
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle(appName)
                        .setMessage(message ?: "")
                        .setPositiveButton(android.R.string.ok) { dialog, _ ->
                            dialog.dismiss()
                            result?.confirm()
                        }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                } catch (_: Throwable) {
                    result?.confirm()
                    return true
                }
            }

            override fun onJsConfirm(
                view: WebView?, url: String?, message: String?, result: JsResult?
            ): Boolean {
                if (isFinishing || isDestroyed) {
                    result?.cancel()
                    return true
                }
                try {
                    val appName = try { applicationInfo.loadLabel(packageManager).toString() } catch (_: Throwable) { "Confirm" }
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle(appName)
                        .setMessage(message ?: "")
                        .setPositiveButton(android.R.string.ok) { dialog, _ ->
                            dialog.dismiss()
                            result?.confirm()
                        }
                        .setNegativeButton(android.R.string.cancel) { dialog, _ ->
                            dialog.dismiss()
                            result?.cancel()
                        }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                } catch (_: Throwable) {
                    result?.cancel()
                    return true
                }
            }

            override fun onJsPrompt(
                view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?
            ): Boolean {
                if (isFinishing || isDestroyed) {
                    result?.cancel()
                    return true
                }
                try {
                    val appName = try { applicationInfo.loadLabel(packageManager).toString() } catch (_: Throwable) { "Prompt" }
                    val input = android.widget.EditText(this@MainActivity).apply {
                        setText(defaultValue ?: "")
                        setSingleLine()
                    }
                    val container = FrameLayout(this@MainActivity).apply {
                        setPadding(48, 16, 48, 0)
                        addView(input)
                    }
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle(appName)
                        .setMessage(message ?: "")
                        .setView(container)
                        .setPositiveButton(android.R.string.ok) { dialog, _ ->
                            dialog.dismiss()
                            result?.confirm(input.text.toString())
                        }
                        .setNegativeButton(android.R.string.cancel) { dialog, _ ->
                            dialog.dismiss()
                            result?.cancel()
                        }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                } catch (_: Throwable) {
                    result?.cancel()
                    return true
                }
            }

            // Handle window.open / target=_blank — most sites use these for share popups
            // (WhatsApp/Twitter/Facebook intent links). Route them to the OS instead of
            // opening an inner WebView.
            override fun onCreateWindow(
                view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?
            ): Boolean {
                try {
                    val hitUrl = view?.hitTestResult?.extra
                    if (!hitUrl.isNullOrBlank()) {
                        // If toggle is OFF, always push to the system browser/native app.
                        // If toggle is ON, only leave the app for share/non-http URLs;
                        // plain http(s) links load in the main WebView.
                        if (!externalLinksInApp) {
                            handleExternalUrl(hitUrl, forceExternal = true)
                            return false
                        }
                        if (handleExternalUrl(hitUrl, forceExternal = false)) return false
                        try { webView.loadUrl(hitUrl) } catch (_: Exception) {}
                        return false
                    }
                } catch (_: Exception) {}
                // Fallback for window.open() with no hitTestResult — wait for first
                // navigation in a throwaway WebView, then route per toggle.
                val tempWebView = WebView(this@MainActivity)
                tempWebView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?): Boolean {
                        val url = request?.url?.toString() ?: return true
                        if (!externalLinksInApp) {
                            handleExternalUrl(url, forceExternal = true)
                        } else if (!handleExternalUrl(url, forceExternal = false)) {
                            try { webView.loadUrl(url) } catch (_: Exception) {}
                        }
                        return true
                    }
                }
                val transport = resultMsg?.obj as? WebView.WebViewTransport
                transport?.webView = tempWebView
                resultMsg?.sendToTarget()
                return true
            }
        }
    }

    /**
     * Decide whether a URL should leave the WebView (open in a native app / browser)
     * or be loaded in-place. Returns true if it was handled externally and the WebView
     * should NOT load it.
     */
    private fun handleExternalUrl(url: String, forceExternal: Boolean = false): Boolean {
        val lower = url.lowercase()
        if (lower.startsWith("intent:")) return openIntentUri(url)
        if (isWhatsAppUrl(url)) return openWhatsAppUrl(url)
        if (isKnownExternalAppUrl(url)) return openExternalAppUrl(url)

        // Always external: non-http schemes (mailto, tel, sms, whatsapp, intent, market, etc.)
        val nonHttp = !lower.startsWith("http://") && !lower.startsWith("https://") && !lower.startsWith("about:") && !lower.startsWith("javascript:")
        // Known share / external-app HTTPS URLs
        val shareHosts = listOf(
            "wa.me", "api.whatsapp.com/send", "web.whatsapp.com/send", "whatsapp.com/send", "chat.whatsapp.com",
            "t.me/", "telegram.me/",
            "twitter.com/intent", "x.com/intent",
            "facebook.com/sharer", "facebook.com/dialog/share", "m.facebook.com/sharer",
            "linkedin.com/sharing", "linkedin.com/shareArticle",
            "pinterest.com/pin/create", "reddit.com/submit",
            "mail.google.com/mail/?view=cm", "messenger.com/share"
        )
        val isShareUrl = shareHosts.any { lower.contains(it) }

        // Per-app preference: when external links should open in the system browser,
        // any http(s) URL whose host differs from the wrapped website's host is sent out.
        if (!forceExternal && (lower.startsWith("http://") || lower.startsWith("https://")) &&
            !isExternalHost(url)) return false
        val isExternalHostHttp = !externalLinksInApp &&
            (lower.startsWith("http://") || lower.startsWith("https://")) &&
            isExternalHost(url)

        if (nonHttp || isShareUrl || forceExternal || isExternalHostHttp) {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
            } catch (_: Exception) {
                // No app can handle it — fall back to loading in WebView for http(s)
                if (!nonHttp) return false
            }
            return true
        }
        return false
    }

    /** Returns true when [url]'s host is different from the wrapped website's host. */
    private fun isExternalHost(url: String): Boolean {
        return try {
            val target = (Uri.parse(url).host ?: "").lowercase().removePrefix("www.")
            val base = (Uri.parse(websiteUrl).host ?: "").lowercase().removePrefix("www.")
            if (target.isEmpty() || base.isEmpty()) false
            else target != base && !target.endsWith(".$base") && !base.endsWith(".$target")
        } catch (_: Exception) { false }
    }

    private fun isBlockedExternalPage(url: String): Boolean {
        return isWhatsAppUrl(url) || isKnownExternalAppUrl(url)
    }

    private fun emptyWebResponse(): WebResourceResponse {
        return WebResourceResponse(
            "text/html",
            "UTF-8",
            ByteArrayInputStream("".toByteArray())
        )
    }

    private fun isWhatsAppUrl(url: String): Boolean {
        return try {
            val uri = Uri.parse(url)
            val scheme = (uri.scheme ?: "").lowercase()
            val host = (uri.host ?: "").lowercase().removePrefix("www.")
            scheme == "whatsapp" || host == "wa.me" || host == "api.whatsapp.com" ||
                host == "web.whatsapp.com" || host == "whatsapp.com" || host == "chat.whatsapp.com"
        } catch (_: Exception) {
            url.lowercase().contains("whatsapp") || url.lowercase().contains("wa.me/")
        }
    }

    private fun isKnownExternalAppUrl(url: String): Boolean {
        return try {
            val uri = Uri.parse(url)
            val scheme = (uri.scheme ?: "").lowercase()
            val host = (uri.host ?: "").lowercase().removePrefix("www.").removePrefix("m.").removePrefix("mobile.")
            if (scheme in setOf("fb", "fb-messenger", "tg", "twitter", "x", "linkedin", "pinterest", "reddit")) return true
            when (host) {
                "t.me", "telegram.me", "telegram.dog", "twitter.com", "x.com",
                "facebook.com", "messenger.com", "m.me", "linkedin.com",
                "pinterest.com", "reddit.com" -> true
                else -> false
            }
        } catch (_: Exception) {
            val lower = url.lowercase()
            listOf("t.me/", "telegram.me/", "twitter.com/intent", "x.com/intent", "facebook.com/sharer", "messenger.com", "linkedin.com/sharing", "pinterest.com/pin/create", "reddit.com/submit").any { lower.contains(it) }
        }
    }

    private fun openExternalAppUrl(originalUrl: String): Boolean {
        val uri = try { Uri.parse(originalUrl) } catch (_: Exception) { null }
        val lower = originalUrl.lowercase()
        val candidates = mutableListOf<Intent>()
        fun addView(url: String, pkg: String? = null) {
            candidates.add(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply { if (!pkg.isNullOrBlank()) setPackage(pkg) })
        }

        when {
            lower.contains("t.me/") || lower.contains("telegram.me/") || lower.startsWith("tg:") -> {
                val text = uri?.getQueryParameter("text") ?: uri?.getQueryParameter("url") ?: originalUrl
                addView(originalUrl, "org.telegram.messenger")
                addView("tg://msg?text=${Uri.encode(text)}", "org.telegram.messenger")
                addView("tg://resolve?domain=${Uri.encode(uri?.lastPathSegment ?: "")}", "org.telegram.messenger")
            }
            lower.contains("twitter.com/intent") || lower.contains("x.com/intent") || lower.startsWith("twitter:") || lower.startsWith("x:") -> {
                val text = listOfNotNull(uri?.getQueryParameter("text"), uri?.getQueryParameter("url")).joinToString(" ").ifBlank { originalUrl }
                addView("twitter://post?message=${Uri.encode(text)}", "com.twitter.android")
                addView(originalUrl, "com.twitter.android")
            }
            lower.contains("facebook.com/sharer") || lower.contains("facebook.com/dialog/share") || lower.startsWith("fb:") -> {
                // Facebook's app no longer accepts fb://facewebmodal or the https sharer URL
                // routed into com.facebook.katana — both open to a blank screen. The reliable
                // path is ACTION_SEND to the FB app (some versions accept it), then fall back
                // to opening sharer.php in an EXTERNAL browser (not the FB app), where
                // Facebook's web share dialog renders correctly.
                val shareUrl = uri?.getQueryParameter("u") ?: uri?.getQueryParameter("href") ?: originalUrl
                val sharerHttps = if (lower.startsWith("http")) originalUrl
                    else "https://www.facebook.com/sharer/sharer.php?u=${Uri.encode(shareUrl)}"
                candidates.add(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, shareUrl)
                    setPackage("com.facebook.katana")
                })
                // Force the sharer URL into a real browser, bypassing this WebView and the FB app.
                val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(sharerHttps)).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    // Exclude the FB app explicitly so it can't grab the intent again.
                }
                candidates.add(browserIntent)
            }
            lower.contains("messenger.com") || lower.contains("m.me/") || lower.startsWith("fb-messenger:") -> {
                addView(originalUrl, "com.facebook.orca")
                addView(originalUrl)
            }
            lower.contains("linkedin.com/sharing") || lower.contains("linkedin.com/sharearticle") || lower.startsWith("linkedin:") -> {
                addView(originalUrl, "com.linkedin.android")
                addView(originalUrl)
            }
            lower.contains("pinterest.com/pin/create") || lower.startsWith("pinterest:") -> {
                addView(originalUrl, "com.pinterest")
                addView(originalUrl)
            }
            lower.contains("reddit.com/submit") || lower.startsWith("reddit:") -> {
                addView(originalUrl, "com.reddit.frontpage")
                addView(originalUrl)
            }
            else -> addView(originalUrl)
        }

        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            } catch (_: Exception) {}
        }
        return true
    }

    private fun openWhatsAppUrl(originalUrl: String): Boolean {
        val packages = listOf("com.whatsapp", "com.whatsapp.w4b")
        val candidates = mutableListOf<Intent>()
        val directUrl = toWhatsAppDeepLink(originalUrl)
        val sendText = extractWhatsAppText(originalUrl)

        for (pkg in packages) {
            candidates.add(Intent(Intent.ACTION_VIEW, Uri.parse(directUrl)).setPackage(pkg))
            candidates.add(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, sendText)
                setPackage(pkg)
            })
        }
        candidates.add(Intent(Intent.ACTION_VIEW, Uri.parse("whatsapp://send?text=${Uri.encode(sendText)}")))
        candidates.add(Intent(Intent.ACTION_VIEW, Uri.parse(directUrl)))

        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            } catch (_: Exception) {}
        }

        // WhatsApp-specific URLs must never fall back into this app's WebView. If the app
        // is unavailable, leave the app via Play Store/browser instead of showing the
        // api.whatsapp.com "download WhatsApp" page inside the wrapper.
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.whatsapp")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=com.whatsapp")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Exception) {}
        }
        return true
    }

    private fun extractWhatsAppText(originalUrl: String): String {
        return try {
            val uri = Uri.parse(originalUrl)
            val text = uri.getQueryParameter("text")
            if (!text.isNullOrBlank()) text else websiteUrl
        } catch (_: Exception) {
            websiteUrl
        }
    }

    private fun toWhatsAppDeepLink(originalUrl: String): String {
        return try {
            val uri = Uri.parse(originalUrl)
            if ((uri.scheme ?: "").lowercase() == "whatsapp") return originalUrl
            val host = (uri.host ?: "").lowercase().removePrefix("www.")
            val builder = Uri.Builder().scheme("whatsapp").authority("send")
            val phone = when {
                !uri.getQueryParameter("phone").isNullOrBlank() -> uri.getQueryParameter("phone")
                host == "wa.me" && uri.pathSegments.isNotEmpty() -> uri.pathSegments.firstOrNull()
                else -> null
            }?.filter { it.isDigit() }
            val text = uri.getQueryParameter("text")
            if (!phone.isNullOrBlank()) builder.appendQueryParameter("phone", phone)
            if (!text.isNullOrBlank()) builder.appendQueryParameter("text", text)
            builder.build().toString()
        } catch (_: Exception) {
            originalUrl
        }
    }

    private fun openIntentUri(url: String): Boolean {
        try {
            val intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                removeCategory(Intent.CATEGORY_BROWSABLE)
                removeExtra("browser_fallback_url")
            }
            startActivity(intent)
        } catch (_: Exception) {}
        return true
    }


    // ---- Android TV / leanback support -------------------------------------------
    /** True on Android TV, Google TV, or any device driven without a touchscreen. */
    private val isTelevision: Boolean by lazy {
        val tvSupportEnabled = %%TV_ENABLED%%
        if (!tvSupportEnabled) return@lazy false
        try {
            val ui = getSystemService(android.content.Context.UI_MODE_SERVICE) as android.app.UiModeManager
            ui.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
                packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK) ||
                !packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)
        } catch (_: Throwable) { false }
    }

    /** Adapt the wrapper for 10-foot / D-pad usage when running on a TV. */
    private fun configureForTelevisionIfNeeded() {
        if (!isTelevision) return
        try {
            // No touchscreen: pull-to-refresh would swallow D-pad scrolling.
            swipeRefresh.isEnabled = false

            webView.isFocusable = true
            webView.isFocusableInTouchMode = true
            webView.requestFocus()
            webView.settings.builtInZoomControls = false
            webView.settings.displayZoomControls = false
            webView.settings.useWideViewPort = true
            webView.settings.loadWithOverviewMode = true

            // Make the bottom nav buttons reachable with the remote.
            for (i in 0 until bottomNav.childCount) {
                bottomNav.getChildAt(i).isFocusable = true
                bottomNav.getChildAt(i).isFocusableInTouchMode = true
            }

            // Focus rings are essential on TV — inject them a few times while the SPA boots.
            var attempts = 0
            val handler = Handler(Looper.getMainLooper())
            val injector = object : Runnable {
                override fun run() {
                    injectTelevisionFocusStyles()
                    attempts++
                    if (attempts < 6) handler.postDelayed(this, 2000)
                }
            }
            handler.postDelayed(injector, 1500)
        } catch (_: Throwable) {}
    }

    private fun injectTelevisionFocusStyles() {
        if (!isTelevision) return
        try {
            webView.evaluateJavascript(
                "(function(){try{document.documentElement.setAttribute('data-appduct-tv','1');" +
                "if(document.getElementById('appduct-tv-focus'))return;" +
                "var s=document.createElement('style');s.id='appduct-tv-focus';" +
                "s.textContent='*:focus{outline:3px solid #22c55e !important;outline-offset:2px !important;}" +
                "a:focus,button:focus,[tabindex]:focus{box-shadow:0 0 0 4px rgba(34,197,94,.35) !important;}';" +
                "(document.head||document.documentElement).appendChild(s);}catch(e){}})();",
                null,
            )
        } catch (_: Throwable) {}
    }

    /** Map remote-control transport keys onto browser navigation. */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (isTelevision) {
            when (keyCode) {
                android.view.KeyEvent.KEYCODE_MEDIA_REWIND ->
                    if (webView.canGoBack()) { webView.goBack(); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ->
                    if (webView.canGoForward()) { webView.goForward(); return true }
                android.view.KeyEvent.KEYCODE_MENU -> { webView.reload(); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun setupSwipeRefresh(enabled: Boolean) {
        swipeRefresh.isEnabled = enabled
        if (!enabled) return
        swipeRefresh.setColorSchemeColors(resources.getColor(R.color.colorPrimary, theme))
        // Keep pull-to-refresh from hijacking upload/form/status-check screens.
        // SwipeRefreshLayout is a native parent of the WebView; when it triggers while a
        // site is polling for document-upload state, the forced page reload can cancel
        // in-flight JS timers/fetches. Only allow the gesture on plain, idle pages at
        // the top of the WebView.
        swipeRefresh.setOnChildScrollUpCallback { _, _ ->
            try { webView.scrollY > 0 || webView.canScrollVertically(-1) } catch (_: Exception) { true }
        }
        swipeRefresh.setOnRefreshListener {
            if (isNetworkAvailable()) {
                refreshFromUserGesture()
            }
            else {
                swipeRefresh.isRefreshing = false
                // Never replace visible (possibly cached) content with an error screen here.
                showOfflineToast()
                if (!hasRenderedContent) handleUnreachable()
            }
        }
    }

    private fun setupBottomNav(enabled: Boolean) {
        // When custom nav tabs are configured, replace the default 4-button nav
        // with user-defined destinations.
        if (navTabsEnabled && setupCustomNavTabs()) return

        bottomNav.visibility = if (enabled) View.VISIBLE else View.GONE
        if (!enabled) return
        findViewById<ImageButton>(R.id.navBack).setOnClickListener {
            if (webView.canGoBack()) webView.goBack()
        }
        findViewById<ImageButton>(R.id.navForward).setOnClickListener {
            if (webView.canGoForward()) webView.goForward()
        }
        findViewById<ImageButton>(R.id.navRefresh).setOnClickListener { loadFreshWebsite() }
        findViewById<ImageButton>(R.id.navHome).setOnClickListener {
            if (landingEnabled && landingView != null) showLanding()
            else loadUrl()
        }
    }

    /** Returns true when custom tabs were rendered (and the default nav should NOT run). */
    private fun setupCustomNavTabs(): Boolean {
        val items = readJsonAssetArray("nav_tabs.json").take(5)
        if (items.isEmpty()) { bottomNav.visibility = View.GONE; return true }
        bottomNav.removeAllViews()
        bottomNav.orientation = LinearLayout.HORIZONTAL
        bottomNav.visibility = View.VISIBLE
        for (item in items) {
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                isClickable = true
                isFocusable = true
            }
            val iconView = android.widget.ImageView(this).apply {
                setImageResource(navIconRes(item["icon"] ?: "home"))
                setColorFilter(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(
                    (24 * resources.displayMetrics.density).toInt(),
                    (24 * resources.displayMetrics.density).toInt()
                )
            }
            val label = TextView(this).apply {
                text = item["label"] ?: ""
                setTextColor(Color.WHITE)
                textSize = 10f
                gravity = android.view.Gravity.CENTER
                setPadding(0, (2 * resources.displayMetrics.density).toInt(), 0, 0)
            }
            container.addView(iconView)
            container.addView(label)
            val url = item["url"] ?: ""
            container.setOnClickListener {
                if (url.isNotEmpty()) {
                    showWebViewFromLanding()
                    webView.loadUrl(url)
                }
            }
            bottomNav.addView(container)
        }
        return true
    }

    private fun navIconRes(name: String): Int = when (name) {
        "search" -> android.R.drawable.ic_menu_search
        "menu" -> android.R.drawable.ic_menu_sort_by_size
        "info" -> android.R.drawable.ic_dialog_info
        "cart" -> android.R.drawable.ic_menu_add
        "user" -> android.R.drawable.ic_menu_myplaces
        else -> android.R.drawable.ic_menu_revert
    }

    /** Initialise the native landing page. Returns true when shown. */
    private fun setupLanding(): Boolean {
        val rv = landingView ?: return false
        val container = landingContainer ?: return false
        val items = readJsonAssetArray("multi_links.json")
        if (items.isEmpty()) return false
        val lm = when (landingLayoutPref) {
            "grid3" -> androidx.recyclerview.widget.GridLayoutManager(this, 3)
            "list" -> androidx.recyclerview.widget.LinearLayoutManager(this)
            else -> androidx.recyclerview.widget.GridLayoutManager(this, 2)
        }
        rv.layoutManager = lm
        rv.adapter = LandingAdapter(this, items) { url ->
            showWebViewFromLanding()
            webView.loadUrl(url)
        }

        // Optional intro/description text loaded from assets so we don't have to
        // escape multi-line / quoted content through sed at build time.
        val intro = readAssetText("landing_intro.txt")
        landingIntroView?.let { tv ->
            if (intro.isNotBlank()) { tv.text = intro; tv.visibility = View.VISIBLE }
            else { tv.visibility = View.GONE }
        }

        // Hide webview but KEEP the splash showing — it should still play the
        // user's uploaded splash image first, then fade into the landing page.
        swipeRefresh.visibility = View.GONE
        webView.visibility = View.GONE
        container.visibility = View.VISIBLE
        splashView.visibility = View.VISIBLE
        splashDismissed = false
        Handler(Looper.getMainLooper()).postDelayed({
            if (!splashDismissed) {
                splashDismissed = true
                val fadeOut = AlphaAnimation(1f, 0f)
                fadeOut.duration = 400
                fadeOut.fillAfter = true
                splashView.startAnimation(fadeOut)
                Handler(Looper.getMainLooper()).postDelayed({ splashView.visibility = View.GONE }, 420)
            }
        }, 3000)
        return true
    }

    private fun showWebViewFromLanding() {
        // Capture the history index BEFORE loading the linked URL so we can later
        // tell whether the user is still on the first linked page (back -> landing)
        // or has navigated deeper inside it (back -> webView.goBack()).
        landingBaselineIndex = try { webView.copyBackForwardList().currentIndex } catch (_: Exception) { -1 }
        landingContainer?.visibility = View.GONE
        swipeRefresh.visibility = View.VISIBLE
        webView.visibility = View.VISIBLE
    }

    private fun showLanding(): Boolean {
        val container = landingContainer ?: return false
        try { webView.stopLoading(); webView.loadUrl("about:blank") } catch (_: Exception) {}
        swipeRefresh.visibility = View.GONE
        webView.visibility = View.GONE
        errorView.visibility = View.GONE
        container.visibility = View.VISIBLE
        return true
    }

    private fun resetLandingRootHistoryIfNeeded(url: String?) {
        // Kept as a no-op to preserve existing call sites. History is now tracked
        // via landingBaselineIndex captured in showWebViewFromLanding().
    }

    private fun handleLandingBack(): Boolean {
        if (!landingEnabled || landingContainer?.visibility == View.VISIBLE) return false
        val index = try { webView.copyBackForwardList().currentIndex } catch (_: Exception) { 0 }
        // The first linked page sits at landingBaselineIndex + 1. Anything beyond
        // that means the user navigated deeper and should use normal back behavior.
        if (index > landingBaselineIndex + 1 && webView.canGoBack()) {
            webView.goBack()
        } else {
            showLanding()
        }
        return true
    }

    private fun readAssetText(name: String): String {
        return try { assets.open(name).bufferedReader().use { it.readText() } } catch (_: Exception) { "" }
    }

    private fun readJsonAssetArray(name: String): List<Map<String, String>> {
        val out = mutableListOf<Map<String, String>>()
        try {
            val text = assets.open(name).bufferedReader().use { it.readText() }
            val arr = org.json.JSONArray(text)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val m = mutableMapOf<String, String>()
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    m[k] = o.optString(k, "")
                }
                out.add(m)
            }
        } catch (_: Exception) {}
        return out
    }


    private fun loadUrl() {
        mainFrameErrorOccurred = false
        webView.loadUrl(websiteUrl)
    }

    /** Keeps the WebView cache mode in sync with connectivity when Offline Mode is on. */
    private fun applyOfflineCacheMode() {
        if (!::webView.isInitialized) return
        try {
            webView.settings.cacheMode = if (offlineModeEnabled && !isNetworkAvailable()) {
                WebSettings.LOAD_CACHE_ELSE_NETWORK
            } else {
                WebSettings.LOAD_DEFAULT
            }
        } catch (_: Exception) {}
    }

    /**
     * Offline Mode: watch connectivity so the app flips to cache-only the moment the
     * network drops, and back to live loading (with a reload of the cached page) when
     * connectivity returns.
     */
    private fun registerOfflineConnectivityWatcher() {
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    Handler(Looper.getMainLooper()).post {
                        if (activityDestroyed) return@post
                        if (!initialNetworkCallbackIgnored) {
                            initialNetworkCallbackIgnored = true
                            applyOfflineCacheMode()
                            recoverFailedPageIfNeeded()
                            return@post
                        }
                        applyOfflineCacheMode()
                        recoverFailedPageIfNeeded()
                        try {
                            if (::webView.isInitialized && errorView.visibility != View.VISIBLE &&
                                !isPickingFile && fullscreenView == null && !mediaCaptureActive) {
                                nudgePageToReconnectAndRefetch()
                            }
                        } catch (_: Exception) {}
                    }
                }

                override fun onCapabilitiesChanged(network: android.net.Network, caps: NetworkCapabilities) {
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        Handler(Looper.getMainLooper()).post {
                            if (!activityDestroyed) {
                                applyOfflineCacheMode()
                                recoverFailedPageIfNeeded()
                            }
                        }
                    }
                }

                override fun onLost(network: android.net.Network) {
                    Handler(Looper.getMainLooper()).post { applyOfflineCacheMode() }
                }
            })
        } catch (_: Exception) {}
    }

    private fun recoverFailedPageIfNeeded() {
        if (activityDestroyed || !::webView.isInitialized || recoveringFailedPage ||
            errorView.visibility != View.VISIBLE || !isNetworkAvailable() ||
            isPickingFile || mediaCaptureActive) return
        loadRetryCount = 0
        triedCacheFallback = false
        recoveringFailedPage = true
        mainFrameErrorOccurred = false
        webView.settings.cacheMode = WebSettings.LOAD_DEFAULT
        // Keep the native overlay in place until the new page actually commits.
        // A GONE WebView cannot paint, which can prevent onPageCommitVisible recovery.
        swipeRefresh.visibility = View.VISIBLE
        webView.visibility = View.VISIBLE
        webView.loadUrl(failedPageUrl ?: websiteUrl)
    }

    private fun loadFreshWebsite() {
        try {
            webView.stopLoading()
            // Do not clear WebView/Service Worker cache or leave LOAD_NO_CACHE enabled here.
            // That broke real-time document checks in apps that rely on browser-equivalent
            // fetch/Service Worker behavior. Trust server Cache-Control headers and only
            // cache-bust the top-level navigation URL.
            applyOfflineCacheMode()
            if (offlineModeEnabled) {
                // Keep URLs stable (no app_sync param) and let ETag/Last-Modified handle
                // freshness, otherwise every reload writes a new, unreachable cache entry.
                webView.reload()
                return
            }


            val currentUrl = webView.url ?: websiteUrl
            val parsed = Uri.parse(currentUrl)
            val builder = parsed.buildUpon().clearQuery()
            for (name in parsed.queryParameterNames) {
                if (name != "app_sync") {
                    parsed.getQueryParameters(name).forEach { value -> builder.appendQueryParameter(name, value) }
                }
            }
            val freshUrl = builder.appendQueryParameter("app_sync", System.currentTimeMillis().toString()).build().toString()
            val headers = hashMapOf(
                "Cache-Control" to "no-cache, no-store, must-revalidate",
                "Pragma" to "no-cache",
                "Expires" to "0"
            )
            webView.loadUrl(freshUrl, headers)
        } catch (_: Exception) {
            try { webView.reload() } catch (_: Exception) {}
        }
    }

    private fun refreshFromUserGesture() {
        isPageSafeForPullRefresh { safe ->
            if (!safe) {
                swipeRefresh.isRefreshing = false
                return@isPageSafeForPullRefresh
            }
            loadFreshWebsite()
        }
    }

    /**
     * Called from the WebView completion watcher when a wrapped site shows a successful
     * save/upload toast. This must NEVER trigger a top-level reload — SPA sites (React
     * Router, Next.js client nav, etc.) often navigate to a success/next-step route
     * right after the toast, and a full reload would either revert to the previous URL
     * (loadFreshWebsite reloads `webView.url`, which lags behind SPA pushState) or
     * force the user back through a completed step. Instead we only nudge browser-style
     * focus/visibility/online listeners so React Query / SWR / realtime clients refetch
     * naturally. Any true "server said the data changed" reload comes through the
     * realtime sync channel (reloadFromSyncSignal), not through completion toasts.
     */
    private fun requestCompletionRevalidation(reason: String? = null) {
        if (!::webView.isInitialized || isPickingFile || !isNetworkAvailable()) return
        // A live audio/video call must never be nudged or reloaded.
        if (mediaCaptureActive) return
        val now = System.currentTimeMillis()
        // Debounce redundant nudges from stacked toasts.
        if (now - lastCompletionReloadRequestAt < 1200L) return
        lastCompletionReloadRequestAt = now
        try { nudgePageToReconnectAndRefetch() } catch (_: Exception) {}
    }


    private fun isPageSafeForCompletionRefresh(callback: (Boolean) -> Unit) {
        if (isPickingFile || fullscreenView != null) { callback(false); return }
        val js = """(function(){try{
            var ae=document.activeElement;
            if(ae){var t=(ae.tagName||'').toLowerCase();var ty=(ae.type||'').toLowerCase();if((t==='input'&&ty!=='file')||t==='textarea'||t==='select'||ae.isContentEditable)return 'busy';}
            var busy=document.querySelector('[aria-busy="true"],[data-loading="true"],[data-saving="true"],[data-submitting="true"],[data-pending="true"],[data-uploading="true"]');
            if(busy)return 'busy';
            var m=document.querySelectorAll('video,audio');
            for(var i=0;i<m.length;i++){if(!m[i].paused&&!m[i].ended&&m[i].currentTime>0)return 'busy';}
            return 'idle';
        }catch(e){return 'busy';}})();""".trimIndent()
        try {
            webView.evaluateJavascript(js) { value ->
                callback((value ?: "").replace("\"", "") == "idle")
            }
        } catch (_: Exception) { callback(false) }
    }

    private fun isPageSafeForPullRefresh(callback: (Boolean) -> Unit) {
        if (isPickingFile || fullscreenView != null) { callback(false); return }
        val js = """(function(){try{
            var ae=document.activeElement;
            if(ae){var t=(ae.tagName||'').toLowerCase();if(t==='input'||t==='textarea'||t==='select'||ae.isContentEditable)return 'busy';}
            if(document.querySelector('input[type="file"]'))return 'busy';
            var forms=document.querySelectorAll('form');
            if(forms.length)return 'busy';
            var busySel='[aria-busy="true"],[data-loading="true"],[data-pending="true"],[data-uploading="true"],.loading,.uploading,.pending,.spinner,.progress';
            if(document.querySelector(busySel))return 'busy';
            var m=document.querySelectorAll('video,audio');
            for(var i=0;i<m.length;i++){if(!m[i].paused&&!m[i].ended&&m[i].currentTime>0)return 'busy';}
            return 'idle';
        }catch(e){return 'busy';}})();""".trimIndent()
        try {
            webView.evaluateJavascript(js) { value ->
                val safe = (value ?: "").replace("\"", "") == "idle"
                callback(safe)
            }
        } catch (_: Exception) {
            callback(false)
        }
    }

    private fun reloadFromSyncSignal() {
        // Never reload while the user is interacting with the system file/camera
        // picker — it would discard the in-progress upload.
        if (isPickingFile || mediaCaptureActive) return
        val now = System.currentTimeMillis()
        if (now - lastSyncReloadAt < 1500L) return
        syncHandler.post {
            isUserBusy { busy ->
                // Skip reload while user is mid-activity (playing media, typing in a form,
                // fullscreen, etc.). The next sync poll will retry.
                if (busy) return@isUserBusy
                lastSyncReloadAt = System.currentTimeMillis()
                try {
                    if (::webView.isInitialized && isNetworkAvailable()) loadFreshWebsite()
                } catch (_: Exception) {}
            }
        }
    }

    /**
     * After the Activity is briefly backgrounded (system file/camera picker, screen off,
     * app switcher, incoming call), the wrapped site's realtime WebSocket / SSE /
     * long-poll may have dropped, and any completion events fired during the reconnect
     * gap are LOST. This shows up as: the first document upload succeeds but the
     * status list only updates on manual pull-to-refresh, while subsequent uploads
     * work fine because the socket is stable by then.
     *
     * Nudge the page in the same way returning to a Chrome tab does: mark it visible,
     * fire visibilitychange + pageshow + focus + online, and dispatch a synthetic
     * "app-resumed" event that sites can hook into. This causes Supabase Realtime,
     * Firebase, Pusher, Socket.IO, SWR, React Query, and every SPA that revalidates
     * on visibility/focus/online to reconnect and refetch immediately.
     */
    private fun nudgePageToReconnectAndRefetch() {
        try {
            webView.evaluateJavascript(
                "(function(){try{" +
                "try{Object.defineProperty(document,'visibilityState',{configurable:true,get:function(){return 'visible'}});}catch(e){}" +
                "try{Object.defineProperty(document,'hidden',{configurable:true,get:function(){return false}});}catch(e){}" +
                "try{document.dispatchEvent(new Event('visibilitychange'));}catch(e){}" +
                "try{window.dispatchEvent(new Event('focus'));}catch(e){}" +
                "try{window.dispatchEvent(new Event('online'));}catch(e){}" +
                "try{window.dispatchEvent(new PageTransitionEvent('pageshow',{persisted:true}));}catch(e){try{window.dispatchEvent(new Event('pageshow'));}catch(_){}}" +
                "try{window.dispatchEvent(new Event('app-resumed'));}catch(e){}" +
                "}catch(e){}})();",
                null
            )
        } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        activityInForeground = true
        if (keepAliveEnabled) {
            KeepAliveService.observeState { active ->
                backgroundServiceActive = active
                if (!shouldRunLiveSync()) {
                    stopSyncRealtime()
                    syncHandler.removeCallbacks(syncRunnable)
                } else {
                    syncHandler.removeCallbacks(syncRunnable)
                    syncHandler.post(syncRunnable)
                    startSyncRealtime()
                }
            }
            KeepAliveService.setAppBackgrounded(false)
            setPageMinimized(false)
            cancelBackgroundAlert()
            // Recover a service stopped by Android only while starting is permitted.
            %%KEEP_ALIVE_START%%
        }
        // Self-heal: ensure WebView is visible and active when returning to the foreground
        // (e.g. after system permission prompts or fullscreen video).
        if (::webView.isInitialized) {
            if (splashDismissed && !landingEnabled && errorView.visibility != View.VISIBLE) {
                webView.visibility = View.VISIBLE
                swipeRefresh.visibility = View.VISIBLE
            }
            ensureContentVisible()
            val currentUrl = webView.url
            if ((currentUrl.isNullOrBlank() || currentUrl == "about:blank") &&
                isNetworkAvailable() &&
                errorView.visibility != View.VISIBLE &&
                !hasRenderedContent
            ) {
                loadUrl()
            }
        }
        if (batteryPromptAwaitingResult) {
            batteryPromptAwaitingResult = false
            if ((batteryOptimizationEnabled || keepAliveEnabled) && !isBatteryUnrestricted()) {
                syncHandler.postDelayed({ if (!activityDestroyed) showBatteryGuidanceDialog() }, 600L)
            }
        }
        // If we're returning from the system file/camera picker, do NOT reload the
        // page — that would discard the in-progress upload, the form state, and
        // bounce the user back to whatever route the SPA defaults to (often the
        // dashboard). The fileChooserLauncher callback fires right after this and
        // delivers the picked URIs to the WebView's <input type="file">.
        if (isPickingFile) {
            // The picker briefly backgrounded the Activity, which can drop the site's
            // realtime WebSocket. Nudge the page to reconnect + refetch so the very
            // first upload's completion event isn't missed while the socket is mid-
            // reconnect (later stages work fine because the socket is stable by then).
            try { if (::webView.isInitialized) nudgePageToReconnectAndRefetch() } catch (_: Exception) {}
            // Restart sync polling but skip the reload-on-resume path.
            syncHandler.removeCallbacks(syncRunnable)
            syncHandler.post(syncRunnable)
            startSyncRealtime()
            return
        }
        if (::webView.isInitialized && splashDismissed && isNetworkAvailable()) {
            val awayMs = if (lastPauseTime == 0L) 0L else System.currentTimeMillis() - lastPauseTime
            try { nudgePageToReconnectAndRefetch() } catch (_: Exception) {}
            // Only reload after a long absence AND when nothing is in progress, so
            // short screen-off / app-switch cycles never disrupt an ongoing process.
            if (awayMs >= resumeReloadThresholdMs) {
                isUserBusy { busy ->
                    if (!busy) {
                        try { loadFreshWebsite() } catch (_: Exception) {}
                    }
                }
            }
        }
        // Restart push-style sync polling
        syncHandler.removeCallbacks(syncRunnable)
        syncHandler.post(syncRunnable)
        startSyncRealtime()

        // AdMob: show App Open ad when returning from background (skip first launch).
        if (lastPauseTime > 0L && !isPickingFile) {
            showAppOpenAdIfAvailable()
        }

        // If a Play Store update finished downloading while the app was backgrounded,
        // surface the "restart to apply" prompt now.
        try {
            appUpdateManager?.appUpdateInfo?.addOnSuccessListener { info ->
                if (info.installStatus() ==
                    com.google.android.play.core.install.model.InstallStatus.DOWNLOADED) {
                    showAppUpdateReadyPrompt()
                }
            }
        } catch (_: Throwable) {}
    }


    override fun onPause() {
        super.onPause()
        activityInForeground = false
        lastPauseTime = System.currentTimeMillis()
        if (keepAliveEnabled) KeepAliveService.setAppBackgrounded(true)
        setPageMinimized(true)
        if (keepAliveEnabled && ::webView.isInitialized) {
            try { webView.resumeTimers() } catch (_: Throwable) {}
        }
        try { CookieManager.getInstance().flush() } catch (_: Exception) {}
        // Opted-in live work must not disconnect just because Home was pressed.
        // This keeps native sync running, but does not turn WebView into a push receiver.
        if (!keepAliveEnabled || !backgroundServiceActive) {
            stopSyncRealtime()
            syncHandler.removeCallbacks(syncRunnable)
        }
    }

    /** Version code of the currently installed build. */
    private fun installedVersionCode(): Long {
        return try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) pi.longVersionCode
            else @Suppress("DEPRECATION") pi.versionCode.toLong()
        } catch (_: Throwable) { 0L }
    }

    private var lastBatteryPromptAt: Long = 0L
    private var startupPermissionsTriggered = false

    private fun isBatteryUnrestricted(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) return true
        val pm = getSystemService(POWER_SERVICE) as? android.os.PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @Volatile private var batteryPromptAwaitingResult = false
    private var batteryGuidanceShowing = false
    private val batteryPrefs by lazy { getSharedPreferences("appduct_battery", MODE_PRIVATE) }

    /**
     * Battery flow (single entry point, after the splash is gone):
     * 1. First run: official OS dialog "Let app always run in the background?".
     * 2. Still restricted afterwards (denied, or OEM layers like Tecno/Infinix/Xiaomi/Samsung that
     *    ignore the standard exemption): an in-app explanation with an "Open Settings" button that
     *    deep-links to the app's battery page, shown at most once every 3 days.
     */
    private fun requestBatteryExemptionDirectly(force: Boolean = false) {
        if (!batteryOptimizationEnabled && !keepAliveEnabled) return
        if (activityDestroyed || isFinishing) return
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) return
        try {
            if (isBatteryUnrestricted()) return
            val now = android.os.SystemClock.elapsedRealtime()
            if (!force && lastBatteryPromptAt > 0L && (now - lastBatteryPromptAt < 120_000L)) return
            lastBatteryPromptAt = now
            if (!batteryPrefs.getBoolean("system_dialog_shown", false)) {
                try {
                    val intent = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        .setData(android.net.Uri.parse("package:$packageName"))
                    if (intent.resolveActivity(packageManager) != null) {
                        batteryPrefs.edit().putBoolean("system_dialog_shown", true).apply()
                        batteryPromptAwaitingResult = true
                        startActivity(intent)
                        return
                    }
                } catch (_: Throwable) { batteryPromptAwaitingResult = false }
            }
            showBatteryGuidanceDialog()
        } catch (_: Throwable) {}
    }

    private fun ensureBatteryExemption(force: Boolean = false) {
        requestBatteryExemptionDirectly(force)
    }

    private fun oemBatteryTip(): String {
        val m = (android.os.Build.MANUFACTURER ?: "").lowercase()
        return when {
            m.contains("tecno") || m.contains("infinix") || m.contains("itel") ->
                "On this phone, also open Phone Master > Auto-start / Power saving and allow this app."
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") ->
                "On this phone, also set Battery saver to \"No restrictions\" and turn on Autostart."
            m.contains("samsung") ->
                "On this phone, also remove the app from \"Sleeping apps\" in Battery settings."
            m.contains("huawei") || m.contains("honor") ->
                "On this phone, also set App launch to \"Manage manually\" and allow running in background."
            m.contains("oppo") || m.contains("realme") || m.contains("oneplus") || m.contains("vivo") ->
                "On this phone, also allow background activity and auto-launch for this app."
            else -> ""
        }
    }

    private fun showBatteryGuidanceDialog() {
        if (activityDestroyed || isFinishing || batteryGuidanceShowing) return
        if (isBatteryUnrestricted()) return
        val last = batteryPrefs.getLong("guidance_shown_at", 0L)
        val nowWall = System.currentTimeMillis()
        if (last > 0L && nowWall - last < 3L * 24 * 60 * 60 * 1000) return
        batteryPrefs.edit().putLong("guidance_shown_at", nowWall).apply()
        batteryGuidanceShowing = true
        try {
            showStyledPrompt(
                title = "Stay connected in the background",
                message = "So you never miss an update while the app is minimized, set Battery to \"Unrestricted\".",
                primary = "Open Settings", secondary = "Not now",
                tip = oemBatteryTip().ifBlank { null },
                onPrimary = { openAppBatterySettings() },
                onDismiss = { batteryGuidanceShowing = false })
        } catch (_: Throwable) { batteryGuidanceShowing = false }
    }

    private fun openAppBatterySettings() {
        val uri = android.net.Uri.parse("package:$packageName")
        val candidates = mutableListOf<Intent>()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S)
            candidates.add(Intent("android.settings.APP_BATTERY_SETTINGS").setData(uri))
        candidates.add(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(uri))
        candidates.add(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        for (i in candidates) {
            try {
                if (i.resolveActivity(packageManager) != null) { startActivity(i); return }
            } catch (_: Throwable) {}
        }
    }

    /**
     * Chained permission flow:
     * Asks for Notification permission first (Android 13+).
     * Once answered, onRequestPermissionsResult immediately triggers the native battery optimization dialog.
     * If notification permission is already granted or not needed, triggers battery optimization immediately.
     */
    private fun triggerStartupPermissionsSequence() {
        if (activityDestroyed || startupPermissionsTriggered) return
        startupPermissionsTriggered = true
        val requestedNotif = if (pushEnabled || keepAliveEnabled) ensureNotificationPermission() else false
        if (!requestedNotif) {
            if ((batteryOptimizationEnabled || keepAliveEnabled) && !isBatteryUnrestricted()) {
                requestBatteryExemptionDirectly(force = true)
            }
        }
    }

    private fun ensureNotificationPermission(): Boolean {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                val asked = getSharedPreferences("appduct_battery", MODE_PRIVATE)
                if (asked.getBoolean("notif_preprompt_shown", false)) {
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 5150)
                    return true
                }
                asked.edit().putBoolean("notif_preprompt_shown", true).apply()
                showStyledPrompt(
                    title = "Turn on notifications",
                    message = "Get instant alerts for new bookings, messages and updates — even when the app is in the background.",
                    primary = "Allow notifications", secondary = "Maybe later",
                    onPrimary = {
                        try { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 5150) } catch (_: Throwable) {}
                    },
                    onSecondary = {
                        if ((batteryOptimizationEnabled || keepAliveEnabled) && !isBatteryUnrestricted())
                            requestBatteryExemptionDirectly(force = true)
                    })
                return true
            }
        } catch (_: Throwable) {}
        return false
    }

    // ---- Runtime app URL ---------------------------------------------------------
    // The wrapped site URL is baked at build time, but owners can change it on the
    // dashboard at any point. Installed apps therefore ask the backend for the current
    // URL, cache it locally, and switch over live — no rebuild / store update needed.

    private fun configPrefs() = getSharedPreferences("appduct_config", MODE_PRIVATE)

    private fun resolveStartupWebsiteUrl(): String {
        return try {
            val prefs = configPrefs()
            val savedBaked = prefs.getString("baked_url", null)
            if (savedBaked != bakedWebsiteUrl) {
                // App was rebuilt with a different URL — the baked value wins and any
                // previously cached override is dropped.
                prefs.edit().putString("baked_url", bakedWebsiteUrl).remove("website_url").apply()
                bakedWebsiteUrl
            } else {
                val override = prefs.getString("website_url", null)
                if (!override.isNullOrBlank()) override else bakedWebsiteUrl
            }
        } catch (_: Exception) { bakedWebsiteUrl }
    }

    private fun isUsableHttpUrl(url: String): Boolean {
        val lower = url.lowercase()
        return (lower.startsWith("http://") || lower.startsWith("https://")) &&
            !(Uri.parse(url).host ?: "").isEmpty()
    }

    /** Ask the backend for this project's current app URL and switch to it if it changed. */
    private fun refreshRemoteWebsiteUrl(force: Boolean = false) {
        if (!syncConfigured()) return
        val now = System.currentTimeMillis()
        if (!force && now - lastUrlCheckAt < urlCheckIntervalMs) return
        lastUrlCheckAt = now
        Thread {
            try {
                val urlStr = syncSupabaseUrl.trimEnd('/') +
                    "/functions/v1/app-config?project_id=" + syncProjectId
                val conn = URL(urlStr).openConnection() as HttpURLConnection
                conn.connectTimeout = 6000
                conn.readTimeout = 6000
                conn.setRequestProperty("apikey", syncAnonKey)
                conn.setRequestProperty("Authorization", "Bearer " + syncAnonKey)
                conn.setRequestProperty("Accept", "application/json")
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader().readText()
                    val remote = Regex("\"website_url\"\\s*:\\s*\"([^\"]+)\"")
                        .find(body)?.groupValues?.get(1)
                        ?.replace("\\/", "/")
                        ?.trim() ?: ""
                    if (remote.isNotEmpty() && isUsableHttpUrl(remote) &&
                        remote.trimEnd('/') != websiteUrl.trimEnd('/')
                    ) {
                        runOnUiThread { applyNewWebsiteUrl(remote) }
                    }
                }
                conn.disconnect()
            } catch (_: Exception) {}
        }.start()
    }

    private fun applyNewWebsiteUrl(newUrl: String) {
        websiteUrl = newUrl
        try {
            configPrefs().edit()
                .putString("website_url", newUrl)
                .putString("baked_url", bakedWebsiteUrl)
                .apply()
        } catch (_: Exception) {}
        try {
            if (::webView.isInitialized) {
                triedCacheFallback = false
                mainFrameErrorOccurred = false
                webView.stopLoading()
                webView.clearHistory()
                errorView.visibility = View.GONE
                webView.visibility = View.VISIBLE
                loadUrl()
            }
        } catch (_: Exception) {}
    }


    /**
     * Ask the backend whether a newer release has been published for this app. When the
     * announced version code is higher than the installed one, notify the user once.
     */
    private fun checkForBackendRelease(force: Boolean = false) {
        if (!syncConfigured()) return
        val now = System.currentTimeMillis()
        if (!force && now - lastReleaseCheckAt < releaseCheckIntervalMs) return
        lastReleaseCheckAt = now
        Thread {
            try {
                val urlStr = syncSupabaseUrl.trimEnd('/') +
                    "/rest/v1/app_releases?project_id=eq." + syncProjectId +
                    "&select=version_code,version_name,release_notes,store_url" +
                    "&order=version_code.desc&limit=1"
                val conn = URL(urlStr).openConnection() as HttpURLConnection
                conn.connectTimeout = 6000
                conn.readTimeout = 6000
                conn.setRequestProperty("apikey", syncAnonKey)
                conn.setRequestProperty("Authorization", "Bearer " + syncAnonKey)
                conn.setRequestProperty("Accept", "application/json")
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader().readText()
                    val code = Regex("\"version_code\"\\s*:\\s*(\\d+)").find(body)
                        ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    val name = Regex("\"version_name\"\\s*:\\s*\"([^\"]*)\"").find(body)?.groupValues?.get(1) ?: ""
                    val notes = Regex("\"release_notes\"\\s*:\\s*\"([^\"]*)\"").find(body)?.groupValues?.get(1) ?: ""
                    val store = Regex("\"store_url\"\\s*:\\s*\"([^\"]*)\"").find(body)?.groupValues?.get(1) ?: ""
                    if (code > installedVersionCode()) {
                        runOnUiThread { announceUpdateAvailable(code, name, notes, store) }
                    }
                }
                conn.disconnect()
            } catch (_: Exception) {}
        }.start()
    }

    private fun storeIntentForUpdate(storeUrl: String): android.content.Intent {
        val target = if (storeUrl.isNotEmpty()) storeUrl else "market://details?id=$packageName"
        return android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(target)).apply {
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** Post a system notification (once per version) and, if visible, an in-app prompt. */
    private fun announceUpdateAvailable(code: Long, name: String, notes: String, storeUrl: String) {
        val appName = try { applicationInfo.loadLabel(packageManager).toString() } catch (_: Throwable) { "App" }
        val text = if (notes.isNotEmpty()) notes
            else "A new version${if (name.isNotEmpty()) " (v$name)" else ""} of $appName is available."
        val prefs = getSharedPreferences("appduct_release", MODE_PRIVATE)
        val notifiedKey = "notified_$code"
        if (!prefs.getBoolean(notifiedKey, false)) {
            prefs.edit().putBoolean(notifiedKey, true).apply()
            try {
                ensureNotificationPermission()
                val mgr = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                    mgr.getNotificationChannel("appduct_app_updates") == null
                ) {
                    mgr.createNotificationChannel(
                        android.app.NotificationChannel(
                            "appduct_app_updates",
                            "App updates",
                            android.app.NotificationManager.IMPORTANCE_DEFAULT
                        ).apply { description = "Tells you when a new version of the app is available." }
                    )
                }
                val flags = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M)
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                else android.app.PendingIntent.FLAG_UPDATE_CURRENT
                val pi = android.app.PendingIntent.getActivity(
                    this, code.toInt(), storeIntentForUpdate(storeUrl), flags
                )
                val notif = androidx.core.app.NotificationCompat.Builder(this, "appduct_app_updates")
                    .setSmallIcon(applicationInfo.icon)
                    .setContentTitle("Update available")
                    .setContentText(text)
                    .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(text))
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build()
                mgr.notify(7241, notif)
            } catch (_: Throwable) {}
        }
        val promptedKey = "prompted_$code"
        if (prefs.getBoolean(promptedKey, false)) return
        try {
            if (isFinishing || isDestroyed) return
            prefs.edit().putBoolean(promptedKey, true).apply()
            showStyledPrompt(
                title = "New version available",
                message = text,
                primary = "Update", secondary = "Later",
                onPrimary = { try { startActivity(storeIntentForUpdate(storeUrl)) } catch (_: Throwable) {} })
        } catch (_: Throwable) {}
    }

    private fun nextSyncRef(): String = (syncRefCounter++).toString()

    private fun syncConfigured(): Boolean =
        !(syncProjectId.isEmpty() || syncProjectId.startsWith("%%") ||
          syncSupabaseUrl.isEmpty() || syncSupabaseUrl.startsWith("%%") ||
          syncAnonKey.isEmpty() || syncAnonKey.startsWith("%%"))

    private fun startSyncRealtime() {
        if (!shouldRunLiveSync() || !syncConfigured() || syncSocket != null) return
        try {
            val wsBase = syncSupabaseUrl.trimEnd('/').replace("https://", "wss://").replace("http://", "ws://")
            val encodedKey = URLEncoder.encode(syncAnonKey, "UTF-8")
            val request = Request.Builder()
                .url("$wsBase/realtime/v1/websocket?apikey=$encodedKey&vsn=1.0.0")
                .addHeader("apikey", syncAnonKey)
                .addHeader("Authorization", "Bearer $syncAnonKey")
                .build()
            syncSocket = syncHttpClient.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: OkHttpResponse) {
                    if (!shouldRunLiveSync()) {
                        webSocket.close(1000, "inactive")
                        return
                    }
                    val ref = nextSyncRef()
                    webSocket.send("""{"topic":"realtime:public:app_sync_signals","event":"phx_join","payload":{"config":{"broadcast":{"self":false},"presence":{"key":""},"postgres_changes":[{"event":"INSERT","schema":"public","table":"app_sync_signals","filter":"project_id=eq.$syncProjectId"}]},"access_token":"$syncAnonKey"},"ref":"$ref"}""")
                    syncHandler.removeCallbacks(syncHeartbeatRunnable)
                    syncHandler.postDelayed(syncHeartbeatRunnable, 25000L)
                    checkSyncSignal()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains("\"event\":\"postgres_changes\"") && text.contains(syncProjectId)) {
                        reloadFromSyncSignal()
                        checkForBackendRelease(true)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: OkHttpResponse?) {
                    syncHandler.post {
                        if (syncSocket !== webSocket) return@post
                        syncSocket = null
                        syncHandler.removeCallbacks(syncHeartbeatRunnable)
                        if (shouldRunLiveSync()) syncHandler.postDelayed({ startSyncRealtime() }, 5000L)
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    syncHandler.post {
                        if (syncSocket !== webSocket) return@post
                        syncSocket = null
                        syncHandler.removeCallbacks(syncHeartbeatRunnable)
                        if (shouldRunLiveSync()) syncHandler.postDelayed({ startSyncRealtime() }, 5000L)
                    }
                }
            })
        } catch (_: Exception) {
            syncSocket = null
        }
    }

    private fun stopSyncRealtime() {
        syncHandler.removeCallbacks(syncHeartbeatRunnable)
        try { syncSocket?.close(1000, "paused") } catch (_: Exception) {}
        syncSocket = null
    }

    /**
     * Poll the backend for a reload signal. When a newer signal exists than the
     * last one we observed, reload the WebView so users get fresh content within
     * seconds of a backend-side update — without waiting for a backgrounding cycle.
     */
    private fun checkSyncSignal() {
        if (!syncConfigured()) return
        Thread {
            try {
                val urlStr = syncSupabaseUrl.trimEnd('/') +
                    "/rest/v1/app_sync_signals?project_id=eq." + syncProjectId +
                    "&select=created_at&order=created_at.desc&limit=1"
                val conn = URL(urlStr).openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.setRequestProperty("apikey", syncAnonKey)
                conn.setRequestProperty("Authorization", "Bearer " + syncAnonKey)
                conn.setRequestProperty("Accept", "application/json")
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader().readText()
                    val match = Regex("\"created_at\"\\s*:\\s*\"([^\"]+)\"").find(body)
                    val ts = match?.groupValues?.get(1) ?: ""
                    if (ts.isNotEmpty() && ts != lastSignalAt) {
                        val wasInitialized = syncSignalInitialized
                        lastSignalAt = ts
                        syncSignalInitialized = true
                        // Reload on any new signal we observe after the first poll.
                        // (First poll just establishes a baseline so we don't reload on launch.)
                        // Any new signal may also mean the owner changed the app URL —
                        // check that BEFORE reloading so we reload the right site.
                        if (wasInitialized) refreshRemoteWebsiteUrl(true)
                        if (wasInitialized) reloadFromSyncSignal()
                        if (wasInitialized) checkForBackendRelease(true)
                    } else if (ts.isEmpty()) {
                        // No signals yet — still mark baseline so the first ever signal triggers a reload.
                        syncSignalInitialized = true
                    }
                }
                conn.disconnect()
            } catch (_: Exception) {}
        }.start()
    }

    /**
     * Offline pre-warm: harvest same-origin links from the current page, then silently
     * load the top N in a hidden WebView with default cache mode so the HTTP cache is
     * populated. Result: when the user goes offline later, those pages load from cache.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun prewarmOfflineCache() {
        try {
            val origin = Uri.parse(websiteUrl).let { "${it.scheme}://${it.host}" }
            val js = """
                (function() {
                  try {
                    var origin = location.origin;
                    var seen = {};
                    var out = [];
                    var anchors = document.querySelectorAll('a[href]');
                    for (var i = 0; i < anchors.length && out.length < 8; i++) {
                      var href = anchors[i].href;
                      if (!href) continue;
                      if (href.indexOf(origin) !== 0) continue;
                      if (href.indexOf('#') !== -1) href = href.split('#')[0];
                      if (href === location.href) continue;
                      if (seen[href]) continue;
                      seen[href] = 1;
                      out.push(href);
                    }
                    return JSON.stringify(out);
                  } catch (e) { return '[]'; }
                })();
            """.trimIndent()
            webView.evaluateJavascript(js) { value ->
                val urls = mutableListOf<String>()
                try {
                    var raw = value ?: "[]"
                    // evaluateJavascript returns a JSON-encoded string; strip outer quotes & unescape
                    if (raw.startsWith("\"") && raw.endsWith("\"")) {
                        raw = raw.substring(1, raw.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
                    }
                    // Naive parse: split on quoted entries
                    val regex = Regex("\"(https?://[^\"]+)\"")
                    regex.findAll(raw).forEach { urls.add(it.groupValues[1]) }
                } catch (_: Exception) {}
                // Never silently open call / live-room / auth-sensitive routes in the hidden
                // pre-warm WebView: it shares cookies with the visible page, so the site sees a
                // second live session ("microphone in use by another tab / open studio room")
                // and may even grab the microphone in the background.
                val unsafe = Regex(
                    "(call|meet|meeting|room|studio|live|stream|broadcast|record|conference|video|voice|audio|webrtc|logout|sign-?out)",
                    RegexOption.IGNORE_CASE
                )
                val safeUrls = urls.filter { !unsafe.containsMatchIn(it) }
                if (safeUrls.isEmpty() || mediaCaptureActive) return@evaluateJavascript
                runPrewarmQueue(safeUrls.take(5))
            }
        } catch (_: Exception) {}
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun runPrewarmQueue(urls: List<String>) {
        if (urls.isEmpty() || mediaCaptureActive) return
        if (prewarmWebView == null) {
            prewarmWebView = WebView(this).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.databaseEnabled = true
                settings.allowContentAccess = true
                settings.blockNetworkLoads = false
                // Cookie acceptance is per WebView, not inherited from the visible one.
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                settings.cacheMode = WebSettings.LOAD_DEFAULT
                settings.userAgentString = webView.settings.userAgentString
                settings.mediaPlaybackRequiresUserGesture = true
                visibility = View.GONE
                // Hard-deny any camera/microphone request from the hidden pre-warm page so it
                // can never take the capture devices away from the visible page.
                webChromeClient = object : WebChromeClient() {
                    override fun onPermissionRequest(request: PermissionRequest?) {
                        try { request?.deny() } catch (_: Exception) {}
                    }
                }
            }
        }
        val pw = prewarmWebView ?: return
        val queue = urls.toMutableList()
        pw.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                if (queue.isNotEmpty()) {
                    val next = queue.removeAt(0)
                    Handler(Looper.getMainLooper()).postDelayed({
                        try { pw.loadUrl(next) } catch (_: Exception) {}
                    }, 800)
                } else {
                    try { pw.destroy() } catch (_: Exception) {}
                    prewarmWebView = null
                }
            }
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                // Skip failed url, continue queue
                if (request?.isForMainFrame == true && queue.isNotEmpty()) {
                    val next = queue.removeAt(0)
                    Handler(Looper.getMainLooper()).postDelayed({
                        try { pw.loadUrl(next) } catch (_: Exception) {}
                    }, 500)
                }
            }
        }
        try { pw.loadUrl(queue.removeAt(0)) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        activityDestroyed = true
        activityInForeground = false
        backgroundServiceActive = false
        if (keepAliveEnabled) {
            KeepAliveService.observeState(null)
            KeepAliveService.setAppBackgrounded(false)
        }
        stopSyncRealtime()
        syncHandler.removeCallbacksAndMessages(null)
        try { setMediaCaptureActiveInternal(false) } catch (_: Exception) {}
        try { prewarmWebView?.destroy() } catch (_: Exception) {}
        prewarmWebView = null
        try { appUpdateManager?.unregisterListener(appUpdateListener) } catch (_: Throwable) {}
        clearIncomingShareCache()
        %%KEEP_ALIVE_STOP%%
        super.onDestroy()
    }


    /**
     * JS bridge exposed as `AndroidBiometric` — the wrapped login page can call
     *     window.AndroidBiometric.isAvailable()
     *     window.AndroidBiometric.authenticate("myCallback")
     * The result string ("success" | "failed" | "cancelled" | "unavailable" | "error:...")
     * is delivered by invoking `window[callbackName](result)`.
     */
    inner class NativeBiometricBridge {
        @android.webkit.JavascriptInterface
        fun isAvailable(): Boolean {
            if (!biometricEnabled) return false
            return try {
                val bm = androidx.biometric.BiometricManager.from(this@MainActivity)
                bm.canAuthenticate(androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK) ==
                    androidx.biometric.BiometricManager.BIOMETRIC_SUCCESS
            } catch (_: Throwable) { false }
        }

        @android.webkit.JavascriptInterface
        fun authenticate(callbackName: String?) {
            runOnUiThread {
                promptBiometric { result ->
                    try {
                        val safeName = (callbackName ?: "").filter { it.isLetterOrDigit() || it == '_' || it == '$' }
                        val escaped = result.replace("\\", "\\\\").replace("'", "\\'")
                        val js = if (safeName.isNotEmpty())
                            "try{window['$safeName'] && window['$safeName']('$escaped');}catch(e){};" +
                            "try{window.dispatchEvent(new CustomEvent('android-biometric-result',{detail:'$escaped'}));}catch(e){};"
                        else
                            "try{window.dispatchEvent(new CustomEvent('android-biometric-result',{detail:'$escaped'}));}catch(e){};"
                        webView.evaluateJavascript(js, null)
                    } catch (_: Throwable) {}
                }
            }
        }
    }

    /**
     * JS bridge exposed as `AndroidShareBridge` — opens the Android system share
     * sheet so users get WhatsApp / Messages / Email / etc. as native options
     * when the wrapped site calls navigator.share().
     */
    inner class NativeShareBridge {
        @android.webkit.JavascriptInterface
        fun share(title: String?, text: String?, url: String?) {
            runOnUiThread {
                try {
                    val parts = mutableListOf<String>()
                    if (!text.isNullOrBlank()) parts.add(text)
                    if (!url.isNullOrBlank()) parts.add(url)
                    val body = parts.joinToString("\n").ifEmpty { url ?: title ?: "" }
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        if (!title.isNullOrBlank()) putExtra(Intent.EXTRA_SUBJECT, title)
                        putExtra(Intent.EXTRA_TEXT, body)
                    }
                    val chooser = Intent.createChooser(intent, title?.ifBlank { "Share" } ?: "Share")
                    chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(chooser)
                } catch (_: Exception) {}
            }
        }

        /** Force a URL to leave the WebView and open in its native app / browser. */
        @android.webkit.JavascriptInterface
        fun openExternal(url: String?) {
            if (url.isNullOrBlank()) return
            runOnUiThread {
                try { handleExternalUrl(url, forceExternal = true) } catch (_: Exception) {}
            }
        }

        /** Show a short toast (used by injected JS to surface errors back to the user). */
        @android.webkit.JavascriptInterface
        fun toast(msg: String?) {
            runOnUiThread {
                try {
                    android.widget.Toast.makeText(
                        this@MainActivity, msg ?: "", android.widget.Toast.LENGTH_SHORT
                    ).show()
                } catch (_: Exception) {}
            }
        }

        /** Native fallback used by the completion watcher; independent of pull-to-refresh. */
        @android.webkit.JavascriptInterface
        fun requestCompletionRevalidation(reason: String?) {
            runOnUiThread {
                try { this@MainActivity.requestCompletionRevalidation(reason) } catch (_: Exception) {}
            }
        }

        /**
         * Reported by the injected media-capture shim whenever the page starts or stops using
         * the microphone/camera (WebRTC audio & video calls, recorders, screen share).
         */
        /**
         * Called by the background alert shim when the minimized page plays an alert sound
         * (new ride request, order, chat). Shows a native heads-up notification instead.
         */
        @android.webkit.JavascriptInterface
        fun showBackgroundAlert(title: String, body: String) {
            runOnUiThread {
                try { this@MainActivity.postBackgroundAlert(title, body) } catch (_: Exception) {}
            }
        }

        /** This phone's native push token ("" until Firebase issues one or when push isn't built in). */
        @android.webkit.JavascriptInterface
        fun getPushToken(): String = this@MainActivity.currentPushToken()

        @android.webkit.JavascriptInterface
        fun isPushSupported(): Boolean = this@MainActivity.pushEnabled

        @android.webkit.JavascriptInterface
        fun setMediaCaptureActive(active: Boolean) {
            runOnUiThread {
                try { this@MainActivity.setMediaCaptureActiveInternal(active) } catch (_: Exception) {}
            }
        }



        /**
         * Save a base64-encoded blob (e.g. from a blob: download or a generated PDF) into
         * the public Downloads folder. Called from the JS shim when WebView cannot handle
         * the download natively.
         */
        @android.webkit.JavascriptInterface
        fun saveBase64(base64: String?, fileName: String?, mimeType: String?) {
            if (base64.isNullOrBlank()) return
            runOnUiThread {
                try {
                    val name = fileName?.takeIf { it.isNotBlank() } ?: "download"
                    val mt = mimeType?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
                    val bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                    saveBytesToDownloads(bytes, name, mt)
                } catch (e: Exception) {
                    try {
                        android.widget.Toast.makeText(
                            this@MainActivity, "Save failed: ${e.message ?: e.javaClass.simpleName}",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    } catch (_: Exception) {}
                }
            }
        }

        /**
         * Share a single base64-encoded file via the Android system share sheet. The bytes
         * are written to the app's cache and exposed through a FileProvider so target apps
         * (WhatsApp, Gmail, Drive, ...) can read them.
         */
        @android.webkit.JavascriptInterface
        fun shareBase64(base64: String?, fileName: String?, mimeType: String?, title: String?, text: String?) {
            if (base64.isNullOrBlank()) return
            runOnUiThread {
                try {
                    val name = fileName?.takeIf { it.isNotBlank() } ?: "shared"
                    val mt = mimeType?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
                    val bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                    val uri = writeToShareCache(bytes, name) ?: return@runOnUiThread
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = mt
                        putExtra(Intent.EXTRA_STREAM, uri)
                        if (!title.isNullOrBlank()) putExtra(Intent.EXTRA_SUBJECT, title)
                        if (!text.isNullOrBlank()) putExtra(Intent.EXTRA_TEXT, text)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    val chooser = Intent.createChooser(send, title?.ifBlank { "Share" } ?: "Share")
                    chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(chooser)
                } catch (e: Exception) {
                    try {
                        android.widget.Toast.makeText(
                            this@MainActivity, "Share failed: ${e.message ?: e.javaClass.simpleName}",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    } catch (_: Exception) {}
                }
            }
        }
    }

    /** Write bytes into cache/shared and return a content:// uri via FileProvider. */
    private fun writeToShareCache(bytes: ByteArray, fileName: String): Uri? {
        return try {
            val dir = java.io.File(cacheDir, "shared")
            if (!dir.exists()) dir.mkdirs()
            val safe = fileName.replace("[^A-Za-z0-9._-]".toRegex(), "_").ifEmpty { "shared" }
            val file = java.io.File(dir, safe)
            file.outputStream().use { it.write(bytes) }
            androidx.core.content.FileProvider.getUriForFile(
                this, "${packageName}.fileprovider", file
            )
        } catch (_: Exception) { null }
    }

    /** Save raw bytes into the public Downloads folder using MediaStore on Q+. */
    private fun saveBytesToDownloads(bytes: ByteArray, fileName: String, mimeType: String) {
        val resolver = contentResolver
        val savedUri: Uri? = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, mimeType)
                put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                values.clear()
                values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        } else {
            val dir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS
            )
            if (!dir.exists()) dir.mkdirs()
            val file = java.io.File(dir, fileName)
            file.outputStream().use { it.write(bytes) }
            Uri.fromFile(file)
        }
        try {
            android.widget.Toast.makeText(
                this, "Saved $fileName to Downloads", android.widget.Toast.LENGTH_SHORT
            ).show()
        } catch (_: Exception) {}
        savedUri?.let { /* future open-after-download hook */ }
    }



    /**
     * Override navigator.share / canShare AND intercept share-link clicks + window.open,
     * so the wrapped website's share button routes to the device's native share sheet
     * or directly to the target app. WebView's shouldOverrideUrlLoading is not always
     * invoked for JS-driven navigations, so we also pre-empt at the JS layer.
     */
    private fun injectNativeShareShim(view: WebView?) {
        val js = "(function(){try{" +
            "if(window.__appductShareShim)return;window.__appductShareShim=1;" +
            "var b=window.AndroidShareBridge;if(!b)return;" +
            "function _readFile(f){return new Promise(function(res,rej){var r=new FileReader();r.onloadend=function(){try{var s=String(r.result||'');var i=s.indexOf(',');res({name:f.name||'file',type:f.type||'application/octet-stream',data:i>=0?s.substring(i+1):''});}catch(e){rej(e);}};r.onerror=rej;r.readAsDataURL(f);});}" +
            "navigator.share=function(d){try{d=d||{};if(d.files&&d.files.length){var fs=[].slice.call(d.files);return Promise.all(fs.map(_readFile)).then(function(arr){var first=arr[0]||{};b.shareBase64(first.data||'',first.name||'shared',first.type||'application/octet-stream',String(d.title||''),String(d.text||d.url||''));});}b.share(String(d.title||''),String(d.text||''),String(d.url||''));return Promise.resolve();}catch(e){return Promise.reject(e);}};" +
            "navigator.canShare=function(){return true;};" +
            "var SHARE_RE=/(^mailto:|^tel:|^sms:|^whatsapp:|^fb-messenger:|^tg:|^viber:|^intent:|^market:|^geo:|^skype:|wa\\.me\\/|api\\.whatsapp\\.com|web\\.whatsapp\\.com|whatsapp\\.com|chat\\.whatsapp\\.com|t\\.me\\/|telegram\\.me\\/|twitter\\.com\\/intent|x\\.com\\/intent|facebook\\.com\\/sharer|facebook\\.com\\/dialog\\/share|m\\.facebook\\.com\\/sharer|linkedin\\.com\\/sharing|linkedin\\.com\\/shareArticle|pinterest\\.com\\/pin\\/create|reddit\\.com\\/submit|mail\\.google\\.com\\/mail\\/\\?view=cm|messenger\\.com\\/share)/i;" +
            "function isShare(u){try{u=String(u||'');return !!u&&SHARE_RE.test(u);}catch(e){return false;}}" +
            "function ext(u,ev){try{if(isShare(u)){if(ev){ev.preventDefault();ev.stopImmediatePropagation();ev.stopPropagation();}b.openExternal(String(u));return true;}}catch(e){}return false;}" +
            "var _open=window.open;window.open=function(u,n,f){try{if(isShare(u)){b.openExternal(String(u));return null;}}catch(e){}return _open?_open.apply(window,arguments):null;};" +
            "document.addEventListener('click',function(ev){try{var t=ev.target;while(t&&t!==document){if(t.tagName==='A'&&t.href){if(ext(t.href,ev))return false;break;}t=t.parentNode;}}catch(e){}},true);" +
            "document.addEventListener('submit',function(ev){try{var f=ev.target;if(f&&f.action&&ext(f.action,ev))return false;}catch(e){}},true);" +
            "var _assign=Location.prototype.assign;Location.prototype.assign=function(u){if(ext(u,null))return;return _assign.call(this,u);};" +
            "var _replace=Location.prototype.replace;Location.prototype.replace=function(u){if(ext(u,null))return;return _replace.call(this,u);};" +
            "}catch(e){}})();"
        try { view?.evaluateJavascript(js, null) } catch (_: Exception) {}
    }

    /**
     * Auto-wires "Sign in with biometrics" buttons on the wrapped web page to the native
     * AndroidBiometric bridge. Sites don't need any code changes — any element matching
     * common selectors (`[data-biometric-login]`, `#biometric-login`, `.biometric-login`,
     * or a button whose visible text contains "biometric" / "fingerprint" / "face id" /
     * "face unlock" / "touch id") is intercepted; on success we:
     *   1. dispatch a `appduct:biometric-success` CustomEvent on window,
     *   2. call `window.onBiometricLoginSuccess()` if defined,
     *   3. click the element referenced by the button's `data-biometric-success-target`
     *      selector (usually the real sign-in submit button), OR submit the closest form.
     * The site can also call `window.appductBiometricLogin(cb)` directly.
     */
    private fun injectBiometricLoginShim(view: WebView?) {
        if (!biometricEnabled) return
        val js = """
            (function(){try{
            if(window.__appductBioShim)return;window.__appductBioShim=1;
            var b=window.AndroidBiometric;if(!b)return;
            var KEY='__appductBioCreds_'+location.origin;
            var nativeToast=(window.AndroidShareBridge&&window.AndroidShareBridge.toast)?function(m){try{window.AndroidShareBridge.toast(m);}catch(e){}}:function(){};
            function avail(){try{return !!(b.isAvailable&&b.isAvailable());}catch(e){return false;}}
            function run(cb){try{if(!avail()){cb&&cb('unavailable');return;}var name='__appductBioCb_'+Math.random().toString(36).slice(2);window[name]=function(r){try{delete window[name];}catch(e){}try{cb&&cb(r);}catch(e){}};b.authenticate(name);}catch(e){cb&&cb('error');}}
            window.appductBiometricLogin=run;
            function q(sel,root){try{return (root||document).querySelector(sel);}catch(e){return null;}}
            function qa(sel,root){try{return Array.prototype.slice.call((root||document).querySelectorAll(sel));}catch(e){return [];}}
            function visible(el){try{if(!el||el.disabled)return false;var s=getComputedStyle(el);var r=el.getBoundingClientRect();return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0;}catch(e){return !!el&&!el.disabled;}}
            function firstVisible(sel,root){var a=qa(sel,root);for(var i=0;i<a.length;i++){if(visible(a[i]))return a[i];}return null;}
            function findPass(root){return firstVisible('input[type=password]:not([disabled]):not([aria-hidden=true])',root);}
            function findUser(root){if(!root)return null;var sels=['input[type=email]','input[name*=email i]','input[name*=user i]','input[name*=login i]','input[id*=email i]','input[id*=user i]','input[autocomplete=username]','input[autocomplete=email]','input[type=tel]','input[type=text]'];for(var i=0;i<sels.length;i++){var el=firstVisible(sels[i],root);if(el)return el;}return null;}
            function fire(el,name){try{el.dispatchEvent(new Event(name,{bubbles:true,cancelable:true}));}catch(e){}}
            function setVal(el,v){try{var old=el.value;var proto=Object.getPrototypeOf(el);var d=Object.getOwnPropertyDescriptor(proto,'value')||Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value');if(d&&d.set){d.set.call(el,v);}else{el.value=v;}try{el.setAttribute('value',v);el.defaultValue=v;}catch(e){}try{var tr=el._valueTracker;if(tr)tr.setValue(old);}catch(e){}fire(el,'input');fire(el,'change');fire(el,'keyup');fire(el,'blur');}catch(e){try{el.value=v;fire(el,'input');fire(el,'change');}catch(e2){}}}
            function saveCreds(u,p){try{if(!u||!p)return;localStorage.setItem(KEY,JSON.stringify({u:u,p:p,t:Date.now()}));}catch(e){}}
            function loadCreds(){try{var s=localStorage.getItem(KEY);return s?JSON.parse(s):null;}catch(e){return null;}}
            function ensureSilentStyle(){try{if(document.getElementById('__appductBioStyle'))return;var st=document.createElement('style');st.id='__appductBioStyle';st.textContent='html.__appductBioSubmitting input[data-appduct-bio-filled="1"]{color:transparent!important;-webkit-text-fill-color:transparent!important;caret-color:transparent!important;text-shadow:none!important;}html.__appductBioSubmitting input[data-appduct-bio-filled="1"]::selection{background:transparent!important;color:transparent!important;}';document.head.appendChild(st);}catch(e){}}
            function beginSilent(fields){try{ensureSilentStyle();for(var i=0;i<fields.length;i++){fields[i].setAttribute('data-appduct-bio-filled','1');}document.documentElement.classList.add('__appductBioSubmitting');}catch(e){}}
            function endSilent(clear){try{var fields=qa('input[data-appduct-bio-filled="1"]');for(var i=0;i<fields.length;i++){if(clear)setVal(fields[i],'');fields[i].removeAttribute('data-appduct-bio-filled');}document.documentElement.classList.remove('__appductBioSubmitting');}catch(e){}}
            function findScope(el){try{var n=el;for(var i=0;n&&n!==document&&i<8;i++,n=n.parentElement){if(findPass(n)&&findUser(n))return n;}var forms=qa('form');for(var j=0;j<forms.length;j++){if(findPass(forms[j])&&findUser(forms[j]))return forms[j];}}catch(e){}return document;}
            function findSubmit(scope,bioEl){try{var sels='button[type=submit],input[type=submit],button:not([disabled]),[role=button]:not([disabled])';var a=qa(sels,scope);var LOGIN_RE=/(log\s*in|sign\s*in|submit|continue|next)/i;for(var i=0;i<a.length;i++){var el=a[i];if(el===bioEl||!visible(el)||isBioEl(el))continue;var txt=((el.innerText||el.textContent||'')+' '+(el.value||'')+' '+(el.getAttribute('aria-label')||'')).trim();if(el.type==='submit'||LOGIN_RE.test(txt))return el;}}catch(e){}return null;}
            function capture(root){try{var scope=root||document;var pw=findPass(scope);var u=findUser(scope);if(pw&&pw.value&&u&&u.value)saveCreds(u.value,pw.value);}catch(e){}}
            document.addEventListener('submit',function(ev){try{capture(ev.target);}catch(e){}},true);
            document.addEventListener('click',function(ev){try{var t=ev.target;if(!t||!t.closest)return;var btn=t.closest('button,[type=submit],input[type=submit],[role=button]');if(!btn||isBioEl(btn))return;capture(btn.form||btn.closest('form')||findScope(btn));}catch(e){}},true);
            function missing(reason){try{window.dispatchEvent(new CustomEvent('appduct:biometric-credentials-missing',{detail:reason||'credentials'}));}catch(e){}nativeToast('Sign in once with email and password to enable biometric login.');}
            function clickLike(el){try{['pointerdown','mousedown','mouseup','click'].forEach(function(n){try{el.dispatchEvent(new MouseEvent(n,{view:window,bubbles:true,cancelable:true}));}catch(e){}});if(el.click)el.click();return true;}catch(e){return false;}}
            function requestForm(form,submitter){if(!form)return false;try{if(typeof form.requestSubmit==='function'){if(submitter)form.requestSubmit(submitter);else form.requestSubmit();return true;}}catch(e){}try{var ev=new Event('submit',{bubbles:true,cancelable:true});var ok=form.dispatchEvent(ev);if(ok&&form.action&&form.action.indexOf('javascript:')!==0&&HTMLFormElement.prototype.submit){HTMLFormElement.prototype.submit.call(form);}return true;}catch(e){}return false;}
            function submitPrepared(ctx){try{var done=false;function attempt(n){if(done)return;var scope=ctx.form||ctx.scope||document;var target=null;var sel=ctx.el&&ctx.el.getAttribute&&ctx.el.getAttribute('data-biometric-success-target');if(sel)target=q(sel);var sb=target||findSubmit(scope,ctx.el);if(sb&&visible(sb)){done=true;clickLike(sb);setTimeout(function(){try{if(location.href===ctx.start&&findPass(document))requestForm(ctx.form,sb);}catch(e){}},900);return;}if(n<16){setTimeout(function(){attempt(n+1);},150);return;}done=true;if(!requestForm(ctx.form,null)){endSilent(true);missing('submit');}}setTimeout(function(){attempt(0);},180);setTimeout(function(){try{if(location.href===ctx.start&&findPass(document))endSilent(true);else endSilent(false);}catch(e){}},15000);return true;}catch(e){endSilent(true);missing('submit');return false;}}
            function prepare(el){try{var creds=loadCreds();if(!creds||!creds.u||!creds.p){missing('credentials');return null;}var scope=findScope(el);var pw=findPass(scope)||findPass(document);var user=findUser(scope)||findUser(document);if(!pw||!user){missing('fields');return null;}var form=(pw.form||user.form||(scope&&scope.tagName==='FORM'?scope:null)||(el&&el.closest&&el.closest('form')));beginSilent([user,pw]);setVal(user,creds.u);setVal(pw,creds.p);try{user.blur();pw.blur();}catch(e){}return {el:el,scope:scope,pw:pw,user:user,form:form,start:location.href};}catch(e){endSilent(true);missing('error');return null;}}
            function onSuccess(el){var ctx=prepare(el);if(!ctx)return;var handled=false;try{if(typeof window.onBiometricLoginSuccess==='function'){handled=window.onBiometricLoginSuccess()===true;}}catch(e){}try{window.dispatchEvent(new CustomEvent('appduct:biometric-success',{detail:{submitted:!handled}}));}catch(e){}if(!handled)submitPrepared(ctx);}
            var BIO_RE=/(biometric|fingerprint|face\s*id|face\s*unlock|touch\s*id)/i;
            function isBioEl(el){try{if(!el||el.nodeType!==1)return false;var explicit=el.matches&&el.matches('[data-biometric-login],#biometric-login,.biometric-login,[data-biometric]');if(explicit)return true;var tag=(el.tagName||'').toLowerCase();var type=((el.getAttribute&&el.getAttribute('type'))||'').toLowerCase();var interactive=tag==='button'||tag==='a'||el.getAttribute('role')==='button'||(tag==='input'&&(type==='button'||type==='submit'));if(!interactive)return false;var role=(el.getAttribute&&(el.getAttribute('aria-label')||''))||'';var txt=((el.innerText||el.textContent||'')+' '+role+' '+(el.title||'')+' '+(el.value||'')).trim();if(!txt||txt.length>80)return false;return BIO_RE.test(txt);}catch(e){return false;}}
            function findBio(target){try{if(!target||!target.closest)return null;var el=target.closest('button,a,[role=button],input[type=button],input[type=submit],[data-biometric-login],#biometric-login,.biometric-login,[data-biometric]');return isBioEl(el)?el:null;}catch(e){}return null;}
            document.addEventListener('click',function(ev){try{var el=findBio(ev.target);if(!el)return;if(el.__appductBioHandled)return;if(!avail())return;ev.preventDefault();ev.stopImmediatePropagation();ev.stopPropagation();el.__appductBioHandled=true;run(function(r){el.__appductBioHandled=false;if(r==='success')onSuccess(el);});}catch(e){}},true);
            }catch(e){}})();
        """.trimIndent()
        try { view?.evaluateJavascript(js, null) } catch (_: Exception) {}
    }

    /**
     * Audio/video calling support.
     *
     * WebRTC calls work in Chrome but failed inside the wrapped app with
     * "Your microphone is being used by another app or browser tab" because:
     *  1. background reload paths (sync poll, connectivity regained, resume, completion
     *     watcher, offline pre-warm) could reload or silently open the site while a call
     *     was live — the abandoned page kept its MediaStreamTracks, so the mic stayed
     *     occupied and the new page's getUserMedia() failed with NotReadableError;
     *  2. the hidden pre-warm WebView loaded other same-origin pages (including call /
     *     studio room routes) with the same cookies, so the site saw a second live
     *     session — exactly the "or any open studio room" case in the error message;
     *  3. the audio session stayed in normal media mode, so mic capture and playback
     *     fought over routing.
     *
     * This shim tracks live capture in the page and reports it to the native layer, and
     * always stops tracks before the page unloads so the mic is free for the next page.
     */
    /** Tells the page whether the app is minimized so alert sounds become native notifications. */
    private fun setPageMinimized(minimized: Boolean) {
        if (!keepAliveEnabled || !::webView.isInitialized) return
        try { webView.evaluateJavascript("window.__appductMinimized=$minimized;", null) } catch (_: Exception) {}
    }

    /**
     * Keep-Alive only. While minimized: keeps document.visibilityState "visible" and swallows
     * hidden visibilitychange events (so realtime clients never stop reconnecting), and turns
     * an alert sound played by the page (e.g. a new ride request) into a native notification
     * built from the newest on-screen toast text.
     */
    private fun injectBackgroundAlertShim(view: WebView?) {
        if (!keepAliveEnabled) return
        val minimized = !activityInForeground
        val js = """
            (function(){try{
              window.__appductMinimized=$minimized;
              if(window.__appductBgAlertShim)return;window.__appductBgAlertShim=1;
              try{Object.defineProperty(document,'visibilityState',{configurable:true,get:function(){return 'visible'}});}catch(e){}
              try{Object.defineProperty(document,'hidden',{configurable:true,get:function(){return false}});}catch(e){}
              window.addEventListener('visibilitychange',function(e){if(window.__appductMinimized){e.stopImmediatePropagation();}},true);
              function toastText(){try{var n=document.querySelectorAll('[data-sonner-toast],.Toastify__toast,[role="alert"],[role="status"]');for(var i=n.length-1;i>=0;i--){var t=(n[i].innerText||'').trim();if(t)return t.slice(0,400);}}catch(e){}return '';}
              var last=0;
              function raise(){try{if(!window.__appductMinimized)return;var now=Date.now();if(now-last<8000)return;last=now;var b=window.AndroidShareBridge;if(b&&b.showBackgroundAlert)b.showBackgroundAlert(document.title||'',toastText());}catch(e){}}
              var op=HTMLMediaElement.prototype.play;
              HTMLMediaElement.prototype.play=function(){try{if(window.__appductMinimized){var d=this.duration;if(!(d>45))setTimeout(raise,400);}}catch(e){}return op.apply(this,arguments);};
            }catch(e){}})();
        """.trimIndent()
        try { view?.evaluateJavascript(js, null) } catch (_: Exception) {}
    }

    private val backgroundAlertId = 7300

    private fun postBackgroundAlert(pageTitle: String, toast: String) {
        if (!keepAliveEnabled || activityInForeground || activityDestroyed) return
        try {
            val appName = applicationInfo.loadLabel(packageManager).toString()
            val ignored = setOf("view", "close", "dismiss", "ok", "x")
            val lines = toast.lines().map { it.trim() }
                .filter { it.length > 1 && it.lowercase() !in ignored }
            val title = lines.firstOrNull() ?: "New activity in $appName"
            val body = if (lines.size > 1) lines.drop(1).joinToString(" ").take(240)
                else "Tap to open $appName."
            val mgr = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                mgr.getNotificationChannel("appduct_live_alerts") == null
            ) {
                mgr.createNotificationChannel(
                    android.app.NotificationChannel(
                        "appduct_live_alerts",
                        "Live alerts",
                        android.app.NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "New requests and messages received while the app is minimized."
                        enableVibration(true)
                    }
                )
            }
            val open = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val flags = android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            val pi = android.app.PendingIntent.getActivity(this, backgroundAlertId, open, flags)
            val notif = androidx.core.app.NotificationCompat.Builder(this, "appduct_live_alerts")
                .setSmallIcon(applicationInfo.icon)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .setCategory(androidx.core.app.NotificationCompat.CATEGORY_EVENT)
                .setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PUBLIC)
                .setDefaults(androidx.core.app.NotificationCompat.DEFAULT_VIBRATE)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            mgr.notify(backgroundAlertId, notif)
        } catch (_: Throwable) {}
    }

    private fun cancelBackgroundAlert() {
        try {
            (getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager).cancel(backgroundAlertId)
        } catch (_: Throwable) {}
    }

    private fun injectMediaCaptureShim(view: WebView?) {
        val js = """
            (function(){try{
              if(window.__appductMediaCaptureShim)return;window.__appductMediaCaptureShim=1;
              var live=[];
              function report(){
                var active=false;
                for(var i=0;i<live.length;i++){try{if(live[i].readyState==='live'){active=true;break;}}catch(e){}}
                window.__appductCaptureActive=active;
                try{if(window.AndroidShareBridge&&window.AndroidShareBridge.setMediaCaptureActive)window.AndroidShareBridge.setMediaCaptureActive(active);}catch(e){}
              }
              function track(stream){
                try{
                  var ts=stream.getTracks?stream.getTracks():[];
                  for(var i=0;i<ts.length;i++){(function(t){
                    if(live.indexOf(t)===-1)live.push(t);
                    try{t.addEventListener('ended',function(){setTimeout(report,0);});}catch(e){}
                    try{var stop=t.stop.bind(t);t.stop=function(){try{return stop();}finally{setTimeout(report,0);}};}catch(e){}
                  })(ts[i]);}
                }catch(e){}
                report();
              }
              function releaseAll(){
                for(var i=0;i<live.length;i++){try{live[i].stop();}catch(e){}}
                live=[];report();
              }
              try{
                var md=navigator.mediaDevices;
                if(md&&md.getUserMedia){
                  var gum=md.getUserMedia.bind(md);
                  md.getUserMedia=function(c){return gum(c).then(function(s){track(s);return s;});};
                }
                if(md&&md.getDisplayMedia){
                  var gdm=md.getDisplayMedia.bind(md);
                  md.getDisplayMedia=function(c){return gdm(c).then(function(s){track(s);return s;});};
                }
              }catch(e){}
              // Legacy API some libraries still fall back to.
              try{
                if(navigator.getUserMedia){var lg=navigator.getUserMedia.bind(navigator);
                  navigator.getUserMedia=function(c,ok,err){return lg(c,function(s){try{track(s);}catch(e){}if(ok)ok(s);},err);};}
              }catch(e){}
              // Free the microphone/camera BEFORE the document goes away, otherwise the
              // next page load inherits an occupied device.
              try{window.addEventListener('pagehide',releaseAll,true);}catch(e){}
              try{window.addEventListener('beforeunload',releaseAll,true);}catch(e){}
              try{setInterval(report,4000);}catch(e){}
              report();
            }catch(e){}})();
        """.trimIndent()
        try { view?.evaluateJavascript(js, null) } catch (_: Exception) {}
    }

    /**
     * Puts the audio session into voice-communication mode (and back) so mic capture and
     * call playback route correctly and the OS does not hand the mic to another stream.
     */
    private fun applyCallAudioSession(active: Boolean) {
        try {
            val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
            if (active) {
                if (previousAudioMode == null) previousAudioMode = am.mode
                if (!audioFocusRequested) {
                    @Suppress("DEPRECATION")
                    am.requestAudioFocus(
                        null,
                        android.media.AudioManager.STREAM_VOICE_CALL,
                        android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                    )
                    audioFocusRequested = true
                }
                am.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
                try { window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } catch (_: Exception) {}
            } else {
                if (audioFocusRequested) {
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(null)
                    audioFocusRequested = false
                }
                am.mode = previousAudioMode ?: android.media.AudioManager.MODE_NORMAL
                previousAudioMode = null
                try { window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    private fun setMediaCaptureActiveInternal(active: Boolean) {
        if (mediaCaptureActive == active) return
        mediaCaptureActive = active
        applyCallAudioSession(active)
        if (active) {
            // Cancel every pending automatic reload so a live call is never interrupted.
            try { syncHandler.removeCallbacks(syncRunnable) } catch (_: Exception) {}
            try { syncHandler.post(syncRunnable) } catch (_: Exception) {}
            try { prewarmWebView?.stopLoading() } catch (_: Exception) {}
            try { prewarmWebView?.destroy() } catch (_: Exception) {}
            prewarmWebView = null
        }
    }



    /**
     * Some wrapped apps complete a save/upload, show a success toast, then rely on a
     * browser focus / visibility / realtime revalidation to update the previous list
     * screen. Android's file picker + SwipeRefreshLayout can briefly suspend the WebView,
     * so the first completion event is easy to miss. Observe successful save/upload toasts
     * inside the page and immediately trigger the same revalidation signals a browser tab
     * would emit; for document-upload workflows, fall back to one automatic route reload so
     * the user never has to manually pull-to-refresh before the next stage unlocks.
     */
    private fun injectRealtimeCompletionShim(view: WebView?) {
        val js = """
            (function(){try{
              if(window.__appductRealtimeCompletionShim)return;window.__appductRealtimeCompletionShim=1;
              var lastAt=0,reloadQueued=false;
              function emit(name,detail){try{window.dispatchEvent(new CustomEvent(name,{detail:detail||{}}));}catch(e){try{window.dispatchEvent(new Event(name));}catch(_){}}}
              function browserNudge(reason){
                try{Object.defineProperty(document,'visibilityState',{configurable:true,get:function(){return 'visible';}});}catch(e){}
                try{Object.defineProperty(document,'hidden',{configurable:true,get:function(){return false;}});}catch(e){}
                try{document.dispatchEvent(new Event('visibilitychange'));}catch(e){}
                try{window.dispatchEvent(new Event('focus'));}catch(e){}
                try{window.dispatchEvent(new Event('online'));}catch(e){}
                try{window.dispatchEvent(new PageTransitionEvent('pageshow',{persisted:false}));}catch(e){try{window.dispatchEvent(new Event('pageshow'));}catch(_){}}
                emit('app-resumed',{source:'appduct',reason:reason});
                emit('appduct:revalidate',{source:'appduct',reason:reason});
                emit('appduct:upload-complete',{source:'appduct',reason:reason});
                try{if(navigator.serviceWorker&&navigator.serviceWorker.controller)navigator.serviceWorker.controller.postMessage({type:'appduct:revalidate',reason:reason});}catch(e){}
              }
              function isBusy(){try{
                var ae=document.activeElement;if(ae){var t=(ae.tagName||'').toLowerCase();if(t==='input'||t==='textarea'||t==='select'||ae.isContentEditable)return true;}
                if(document.querySelector('[aria-busy="true"],[data-loading="true"],[data-pending="true"],[data-uploading="true"],.loading,.uploading,.pending,.spinner,.progress'))return true;
                return false;
              }catch(e){return true;}}
              function inDocumentWorkflow(){try{
                var text=((document.body&&document.body.innerText)||'').slice(0,12000)+' '+location.href;
                return /(upload\s+documents?|driver'?s?\s+licen[cs]e|vehicle\s+(details|documents)|document\s+(upload|verification|review))/i.test(text);
              }catch(e){return false;}}
              function queueDocumentReload(){
                if(reloadQueued||!inDocumentWorkflow())return;reloadQueued=true;
                try{if(window.AndroidShareBridge&&window.AndroidShareBridge.requestCompletionRevalidation){window.AndroidShareBridge.requestCompletionRevalidation('success-toast');return;}}catch(e){}
                setTimeout(function(){try{if(!isBusy())location.reload();else reloadQueued=false;}catch(e){reloadQueued=false;}},1800);
              }
              function looksLikeCompletion(text){try{
                text=String(text||'').replace(/\s+/g,' ').trim();
                if(!text||text.length>700)return false;
                var ok=/(success|successful|successfully|saved|saving complete|uploaded|upload complete|completed|submitted)/i.test(text);
                var relevant=/(save|saved|saving|upload|uploaded|document|driver|licen[cs]e|vehicle|stage|details|submission)/i.test(text);
                return ok&&relevant;
              }catch(e){return false;}}
              function handle(text){
                if(!looksLikeCompletion(text))return;
                var now=Date.now();if(now-lastAt<2500)return;lastAt=now;
                browserNudge('success-toast');
                setTimeout(function(){browserNudge('success-toast-delayed');},450);
                setTimeout(function(){browserNudge('success-toast-final');queueDocumentReload();},1000);
              }
              function scanNode(n){try{
                if(!n)return;
                if(n.nodeType===3){handle(n.nodeValue||'');return;}
                if(n.nodeType!==1)return;
                var role=(n.getAttribute&&((n.getAttribute('role')||'')+' '+(n.getAttribute('aria-live')||'')+' '+(n.className||'')))||'';
                var text=(n.innerText||n.textContent||'').trim();
                if(/toast|alert|status|snackbar|notification|sonner/i.test(role)||looksLikeCompletion(text))handle(text);
              }catch(e){}}
              function start(){try{
                if(!document.body){setTimeout(start,250);return;}
                var mo=new MutationObserver(function(list){try{for(var i=0;i<list.length;i++){var m=list[i];scanNode(m.target);for(var j=0;j<m.addedNodes.length;j++)scanNode(m.addedNodes[j]);}}catch(e){}});
                mo.observe(document.body,{childList:true,subtree:true,characterData:true});
                scanNode(document.body);
              }catch(e){}}
              start();
            }catch(e){}})();
        """.trimIndent()
        try { view?.evaluateJavascript(js, null) } catch (_: Exception) {}
    }




    /** Throttled, URL-free connectivity notice. */
    private fun showOfflineToast() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastOfflineToastAt < 4000L) return
        lastOfflineToastAt = now
        try {
            android.widget.Toast.makeText(
                this, "Please Check your Internet Connection", android.widget.Toast.LENGTH_SHORT
            ).show()
        } catch (_: Exception) {}
    }

    /** Cover Chromium's URL-bearing error document, then run bounded live/cache recovery. */
    private fun handleMainFrameLoadError(view: WebView?) {
        val target = view ?: if (::webView.isInitialized) webView else return
        val sequence = navigationSequence
        val retryUrl = failedPageUrl ?: websiteUrl
        target.visibility = View.GONE
        try { target.stopLoading() } catch (_: Exception) {}
        // A site/DNS/TLS failure is not proof that the phone has no internet.
        handleUnreachable()
        // Render behind the native overlay so successful commits still arrive.
        swipeRefresh.visibility = View.VISIBLE
        target.visibility = View.VISIBLE

        if (!triedCacheFallback && loadRetryCount < maxLoadRetries && isNetworkAvailable()) {
            loadRetryCount++
            recoveringFailedPage = true
            Handler(Looper.getMainLooper()).postDelayed({
                if (activityDestroyed || navigationSequence != sequence || !mainFrameErrorOccurred) return@postDelayed
                try {
                    target.settings.cacheMode = WebSettings.LOAD_DEFAULT
                    mainFrameErrorOccurred = false
                    target.loadUrl(retryUrl)
                } catch (_: Exception) { recoveringFailedPage = false }
            }, 1000L * loadRetryCount)
            return
        }

        if (offlineModeEnabled && !triedCacheFallback) {
            // Set BEFORE navigating: a failed cache read must not recurse forever.
            triedCacheFallback = true
            recoveringFailedPage = true
            try {
                target.settings.cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK
                mainFrameErrorOccurred = false
                target.loadUrl(retryUrl)
            } catch (_: Exception) { recoveringFailedPage = false }
        } else {
            recoveringFailedPage = false
        }
    }

    /**
     * The site and cached copy could not be reached. Keep the failed document hidden and
     * replace it with the native offline screen; never leave Chromium's error document visible.
     */
    private fun handleUnreachable() {
        if (isNetworkAvailable()) {
            showError("Unable to load this page right now. Please try again.")
        } else {
            showOfflineToast()
            showError("Please check your internet connection and try again.")
        }
    }

    private fun showError(message: String) {
        // Keep webView hidden and show the native offline screen.
        // Never load about:blank as it wipes the page and can flash/stagnate on subsequent visibility updates.
        webView.visibility = View.GONE
        swipeRefresh.visibility = View.GONE
        splashView.visibility = View.GONE
        errorView.visibility = View.VISIBLE
        errorText.text = message
        progressBar.visibility = View.GONE
        try {
            webView.stopLoading()
        } catch (_: Exception) {}
    }
    private fun showExpiredScreen() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            gravity = android.view.Gravity.CENTER
            setPadding(64, 64, 64, 64)
        }
        val title = TextView(this).apply {
            text = "Trial Expired"
            setTextColor(Color.WHITE)
            textSize = 26f
            gravity = android.view.Gravity.CENTER
            setPadding(0, 0, 0, 24)
        }
        val msg = TextView(this).apply {
            text = "Your 4-day free trial of this app has ended.\n\nPlease contact the app owner to upgrade and continue using this app."
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 15f
            gravity = android.view.Gravity.CENTER
        }
        container.addView(title)
        container.addView(msg)
        setContentView(container)
        window.statusBarColor = Color.parseColor("#0F172A")
    }

    private fun requestUploadPermissions() {
        try {
            val perms = mutableListOf<String>()
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                perms.add(android.Manifest.permission.READ_MEDIA_IMAGES)
                perms.add(android.Manifest.permission.READ_MEDIA_VIDEO)
            } else {
                perms.add(android.Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            perms.add(android.Manifest.permission.CAMERA)
            val needed = perms.filter {
                androidx.core.content.ContextCompat.checkSelfPermission(this, it) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            }
            if (needed.isNotEmpty()) {
                androidx.core.app.ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1001)
            }
        } catch (_: Exception) {}
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2002) {
            val granted = grantResults.isNotEmpty() &&
                grantResults.any { it == android.content.pm.PackageManager.PERMISSION_GRANTED }
            try {
                pendingGeoCallback?.invoke(pendingGeoOrigin, granted, false)
            } catch (_: Exception) {}
            pendingGeoOrigin = null
            pendingGeoCallback = null
        }
        if (requestCode == 2003) {
            val req = pendingMediaRequest
            pendingMediaRequest = null
            try {
                if (req != null) {
                    val allGranted = grantResults.isNotEmpty() &&
                        grantResults.all { it == android.content.pm.PackageManager.PERMISSION_GRANTED }
                    if (allGranted) req.grant(req.resources) else req.deny()
                }
            } catch (_: Exception) { try { req?.deny() } catch (_: Exception) {} }
        }
        if (requestCode == 5150) {
            if ((batteryOptimizationEnabled || keepAliveEnabled) && !isBatteryUnrestricted()) {
                Handler(Looper.getMainLooper()).postDelayed({
                    if (!activityDestroyed) requestBatteryExemptionDirectly(force = true)
                }, 800L)
            }
        }
        // Self-heal: permission dialog dismiss returns control; ensure content is visible
        if (::webView.isInitialized && splashDismissed && !landingEnabled && errorView.visibility != View.VISIBLE) {
            webView.visibility = View.VISIBLE
            swipeRefresh.visibility = View.VISIBLE
            ensureContentVisible()
        }
    }

    /** Decode a data: URI download and save it to the public Downloads folder. */
    private fun saveDataUriToDownloads(dataUri: String, fileName: String, mimeType: String?) {
        try {
            val comma = dataUri.indexOf(',')
            if (comma < 0) return
            val header = dataUri.substring(5, comma)
            val payload = dataUri.substring(comma + 1)
            val bytes = if (header.contains("base64")) {
                android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
            } else {
                java.net.URLDecoder.decode(payload, "UTF-8").toByteArray()
            }
            val resolver = contentResolver
            val savedUri: Uri? = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fileName)
                    if (!mimeType.isNullOrBlank()) put(android.provider.MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    values.clear()
                    values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
                uri
            } else {
                val dir = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS
                )
                if (!dir.exists()) dir.mkdirs()
                val file = java.io.File(dir, fileName)
                file.outputStream().use { it.write(bytes) }
                Uri.fromFile(file)
            }
            android.widget.Toast.makeText(
                this, "Saved $fileName to Downloads", android.widget.Toast.LENGTH_SHORT
            ).show()
            savedUri?.let { /* available for future open-after-download hook */ }
        } catch (e: Exception) {
            try {
                android.widget.Toast.makeText(
                    this, "Save failed: ${e.message ?: e.javaClass.simpleName}",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {}
        }
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
    @Deprecated("Use onBackPressedDispatcher")
    override fun onBackPressed() {
        if (fullscreenView != null) {
            exitFullscreenAndRestoreContent()
            return
        }

        val deviceNavEnabled = %%DEVICE_NAVIGATION%%
        if (!deviceNavEnabled) {
            try {
                android.widget.Toast.makeText(this, "Please use in-app navigation", android.widget.Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {}
            return
        }
        // Landing is native home: navigate normally inside linked pages, but once the
        // linked page is back at its first entry, the next device Back returns home.
        if (handleLandingBack()) {
            return
        } else if (webView.canGoBack()) { webView.goBack() }
        else { @Suppress("DEPRECATION") super.onBackPressed() }
    }

    // ===================== AdMob =====================

    private fun initAdMobIfEnabled() {
        if (!admobEnabled) return
        // Only guard against unresolved template placeholders / empty values so
        // MobileAds.initialize() doesn't crash. Also refuse Google's public demo
        // App ID so we never accidentally serve test ads in a shipped build.
        val appIdTrim = admobAppId.trim()
        if (appIdTrim.isEmpty() || appIdTrim.startsWith("%%")) {
            android.util.Log.w("AdMob", "Skipping AdMob init: App ID is empty or a placeholder.")
            return
        }
        if (appIdTrim.equals("ca-app-pub-3940256099942544~3347511713", ignoreCase = true)) {
            android.util.Log.w("AdMob", "Skipping AdMob init: Google demo App ID detected.")
            return
        }
        try {
            com.google.android.gms.ads.MobileAds.initialize(this) {
                mobileAdsInitialized = true
                loadBannerAd()
                loadInterstitialAd()
                loadAppOpenAd()
            }
        } catch (t: Throwable) {
            android.util.Log.w("AdMob", "MobileAds.initialize failed: ${t.message}")
        }
    }

    private fun isRealAdUnit(id: String): Boolean {
        val v = id.trim()
        // Reject empty/sentinel/placeholder values and Google's public demo ad unit
        // prefix (ca-app-pub-3940256099942544/...) so demo ads never ship.
        if (v.isEmpty() || v.equals("none", ignoreCase = true) || v.startsWith("%%")) return false
        if (v.startsWith("ca-app-pub-3940256099942544/", ignoreCase = true)) return false
        return true
    }

    private fun loadBannerAd() {
        if (!isRealAdUnit(admobBannerId)) return
        try {
            val container = findViewById<FrameLayout>(R.id.adContainer) ?: return
            // Remove any previous instance.
            try { bannerAdView?.let { container.removeView(it); it.destroy() } } catch (_: Throwable) {}
            val ad = com.google.android.gms.ads.AdView(this).apply {
                adUnitId = admobBannerId
                setAdSize(com.google.android.gms.ads.AdSize.BANNER)
            }
            container.removeAllViews()
            container.addView(ad)
            bannerAdView = ad
            ad.loadAd(com.google.android.gms.ads.AdRequest.Builder().build())
        } catch (t: Throwable) {
            android.util.Log.w("AdMob", "Banner load failed: ${t.message}")
        }
    }

    private fun loadInterstitialAd() {
        if (!isRealAdUnit(admobInterstitialId)) return
        try {
            com.google.android.gms.ads.interstitial.InterstitialAd.load(
                this,
                admobInterstitialId,
                com.google.android.gms.ads.AdRequest.Builder().build(),
                object : com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback() {
                    override fun onAdLoaded(ad: com.google.android.gms.ads.interstitial.InterstitialAd) {
                        interstitialAd = ad
                        ad.fullScreenContentCallback = object : com.google.android.gms.ads.FullScreenContentCallback() {
                            override fun onAdDismissedFullScreenContent() {
                                interstitialAd = null
                                loadInterstitialAd()
                            }
                            override fun onAdFailedToShowFullScreenContent(error: com.google.android.gms.ads.AdError) {
                                interstitialAd = null
                                loadInterstitialAd()
                            }
                        }
                    }
                    override fun onAdFailedToLoad(error: com.google.android.gms.ads.LoadAdError) {
                        interstitialAd = null
                    }
                }
            )
        } catch (t: Throwable) {
            android.util.Log.w("AdMob", "Interstitial load failed: ${t.message}")
        }
    }

    private fun maybeShowInterstitial(url: String? = null) {
        if (!isRealAdUnit(admobInterstitialId)) return
        val interval = if (admobInterstitialInterval > 0) admobInterstitialInterval else 3

        // Dedupe: only count when this navigation resolves to a NEW page. Normalize
        // by scheme+host+path (ignore query/hash/trailing slash) so redirects, hash
        // routing, and refreshes don't each count as a page.
        val key = normalizeUrlForAdCount(url)
        if (key.isEmpty() || key == lastCountedAdUrl) return
        lastCountedAdUrl = key
        pageLoadCounter += 1

        // Strict interval: show exactly every `interval` unique pages. The counter
        // is reset to 0 on a successful show so cadence stays consistent even if a
        // previous attempt was skipped (e.g. ad not yet loaded).
        if (pageLoadCounter < interval) return

        val ad = interstitialAd
        if (ad == null) {
            // Ad not ready — keep counter pegged at the threshold so the very next
            // page shows the ad as soon as loading completes, instead of skipping
            // ahead by another full interval.
            pageLoadCounter = interval
            loadInterstitialAd()
            return
        }
        try {
            ad.show(this)
            pageLoadCounter = 0
        } catch (t: Throwable) {
            android.util.Log.w("AdMob", "Interstitial show failed: ${t.message}")
        }
    }

    private fun normalizeUrlForAdCount(url: String?): String {
        val u = url?.trim().orEmpty()
        if (u.isEmpty() || u == "about:blank" || u.startsWith("data:") || u.startsWith("javascript:")) return ""
        return try {
            val parsed = Uri.parse(u)
            val scheme = parsed.scheme?.lowercase() ?: ""
            val host = parsed.host?.lowercase() ?: ""
            var path = parsed.path ?: ""
            if (path.length > 1 && path.endsWith("/")) path = path.dropLast(1)
            "$scheme://$host$path"
        } catch (_: Throwable) {
            u
        }
    }


    private fun loadAppOpenAd() {
        if (!admobAppOpenEnabled || !isRealAdUnit(admobAppOpenId)) return
        try {
            com.google.android.gms.ads.appopen.AppOpenAd.load(
                this,
                admobAppOpenId,
                com.google.android.gms.ads.AdRequest.Builder().build(),
                object : com.google.android.gms.ads.appopen.AppOpenAd.AppOpenAdLoadCallback() {
                    override fun onAdLoaded(ad: com.google.android.gms.ads.appopen.AppOpenAd) {
                        appOpenAd = ad
                    }
                    override fun onAdFailedToLoad(error: com.google.android.gms.ads.LoadAdError) {
                        appOpenAd = null
                    }
                }
            )
        } catch (t: Throwable) {
            android.util.Log.w("AdMob", "AppOpen load failed: ${t.message}")
        }
    }

    private fun showAppOpenAdIfAvailable() {
        if (!admobAppOpenEnabled || !isRealAdUnit(admobAppOpenId)) return
        if (isShowingAppOpenAd) return
        val ad = appOpenAd ?: run { loadAppOpenAd(); return }
        ad.fullScreenContentCallback = object : com.google.android.gms.ads.FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() {
                appOpenAd = null
                isShowingAppOpenAd = false
                loadAppOpenAd()
            }
            override fun onAdFailedToShowFullScreenContent(error: com.google.android.gms.ads.AdError) {
                appOpenAd = null
                isShowingAppOpenAd = false
                loadAppOpenAd()
            }
            override fun onAdShowedFullScreenContent() {
                isShowingAppOpenAd = true
            }
        }
        try { ad.show(this) } catch (t: Throwable) {
            android.util.Log.w("AdMob", "AppOpen show failed: ${t.message}")
        }
    }
}

/**
 * The app's WebView, inflated straight from activity_main.xml (never swapped at runtime, so the
 * WebViewClient and settings configured in onCreate always apply). For Keep-Alive apps
 * [keepAwakeWhileHidden] is switched on: when the activity is minimized or the screen locks,
 * Android hides the window/decor view, which makes Chromium mark the page hidden, throttle its
 * timers (down to once a minute) and let realtime sockets miss heartbeats and drop. While the
 * flag is set those system-driven hides are reported to Chromium as visible, so the wrapped
 * site keeps its live connection running. Visibility changes made on the WebView itself
 * (fullscreen video, offline screen) still pass through unchanged.
 */
class KeepAwakeWebView @JvmOverloads constructor(
    context: android.content.Context,
    attrs: android.util.AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.webViewStyle
) : WebView(context, attrs, defStyleAttr) {
    @Volatile var keepAwakeWhileHidden: Boolean = false

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (keepAwakeWhileHidden && visibility != View.VISIBLE) {
            super.onWindowVisibilityChanged(View.VISIBLE)
            return
        }
        super.onWindowVisibilityChanged(visibility)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        if (keepAwakeWhileHidden && changedView !== this && visibility != View.VISIBLE) {
            super.onVisibilityChanged(changedView, View.VISIBLE)
            return
        }
        super.onVisibilityChanged(changedView, visibility)
    }
}
