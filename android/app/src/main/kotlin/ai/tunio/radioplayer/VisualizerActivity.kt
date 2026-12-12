package ai.tunio.radioplayer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.util.Log
import android.webkit.CookieManager
import android.net.http.SslError
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import kotlin.math.abs
import kotlin.math.roundToInt

class VisualizerActivity : Activity() {
    private enum class PlaybackMode {
        ORDERED,
        RANDOM,
    }

    private class BandwidthLimitedDataSource(
        private val upstream: DataSource,
        private val maxBytesPerSecond: Long,
    ) : DataSource by upstream {
        private var openedAtMs = 0L
        private var transferredBytes = 0L

        override fun open(dataSpec: DataSpec): Long {
            openedAtMs = SystemClock.elapsedRealtime()
            transferredBytes = 0L
            return upstream.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val readBytes = upstream.read(buffer, offset, length)
            if (readBytes > 0) {
                transferredBytes += readBytes
                throttleBackgroundTransfer(transferredBytes, openedAtMs, maxBytesPerSecond)
            }
            return readBytes
        }

        override fun close() {
            upstream.close()
            openedAtMs = 0L
            transferredBytes = 0L
        }
    }

    private data class VideoPlacement(
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
    )

    companion object {
        const val EXTRA_URL = "visualizer_url"
        const val EXTRA_LOW_PERFORMANCE_MODE = "low_performance_mode"
        const val EXTRA_ROTATION = "screen_rotation"
        private const val TAG = "VisualizerActivity"
        private const val PAGE_HEARTBEAT_INTERVAL_MS = 30_000L
        private const val PAGE_HEARTBEAT_LOST_AFTER_MS = 90_000L
        private const val RENDER_RECOVERY_WINDOW_MS = 10 * 60_000L
        private const val RENDER_RECOVERY_MAX = 3
        private const val MEDIA_ERROR_THROTTLE_MS = 60_000L
        private const val VIDEO_CACHE_DIR_NAME = "visualizer_video_cache"
        private const val IMAGE_CACHE_DIR_NAME = "visualizer_image_cache"
        private const val IMAGE_CACHE_MAX_BYTES = 512L * 1024L * 1024L // 512 MB
        private const val IMAGE_CACHE_MAX_ITEM_BYTES = 32L * 1024L * 1024L // 32 MB
        private const val IMAGE_CACHE_FREE_SPACE_FRACTION = 0.25
        private const val IMAGE_PREFETCH_MAX_ITEMS = 512
        private const val IMAGE_PREFETCH_DELAY_MS = 150L
        private const val IMAGE_DOWNLOAD_CONNECT_TIMEOUT_MS = 10_000
        private const val IMAGE_DOWNLOAD_READ_TIMEOUT_MS = 30_000
        // Offline copy of the screen page (document, scripts, styles, screen
        // JSON). A few megabytes in all, so the only budget is per item;
        // entries nobody asked for in a month are dropped at startup.
        private const val PAGE_CACHE_DIR_NAME = "visualizer_page_cache"
        private const val PAGE_CACHE_MAX_ITEM_BYTES = 16L * 1024L * 1024L // 16 MB
        private const val PAGE_CACHE_MAX_AGE_MS = 30L * 24L * 60L * 60L * 1000L
        private const val PAGE_FETCH_CONNECT_TIMEOUT_MS = 10_000
        private const val PAGE_FETCH_READ_TIMEOUT_MS = 20_000
        // Image prefetch stays tiny — images are small and non-urgent.
        private const val IMAGE_PREFETCH_MAX_BYTES_PER_SECOND = 32L * 1024L
        // Video trickle must actually GROW the cache-only rotation while a
        // scene plays: at 32KB/s one low clip took ~85s and long scenes looped
        // two clips forever. 96KB/s caches a low clip in ~30s while leaving a
        // weak (~1.5-2 Mbit) link enough headroom for the radio stream.
        private const val VIDEO_PREFETCH_MAX_BYTES_PER_SECOND = 96L * 1024L
        // Hard ceiling for the on-disk video cache. The effective cap preserves existing
        // cached clips and only grows from currently-free space — see resolveVideoCacheMaxBytes.
        private const val VIDEO_CACHE_MAX_BYTES = 3L * 1024L * 1024L * 1024L // 3 GB
        // Do not allocate additional cache space from this reserved part of free storage.
        private const val MEDIA_CACHE_FREE_SPACE_RESERVE_BYTES = 1L * 1024L * 1024L * 1024L // 1 GB
        // Never add more than this fraction of the usable free space at creation time.
        private const val VIDEO_CACHE_FREE_SPACE_FRACTION = 0.5
        // How many distinct playlist clips to prefetch (whole clips, for offline playback).
        private const val VIDEO_PREFETCH_MAX_ITEMS = 64
        // Cache-only playback: when a scene arrives with nothing cached, the
        // first clip downloads at full speed and playback starts when it lands;
        // on failure (network down) the download retries this often.
        private const val PRIORITY_CLIP_RETRY_MS = 15_000L
        // Next-scene precache (the page announces upcoming clips): make sure a
        // couple of clips are cached before the switch — never the whole list,
        // category playlists can hold hundreds. Rate sits between the 32KB/s
        // trickle and full speed so the radio stream survives on weak links.
        private const val PRECACHE_CLIPS_PER_SCENE = 2
        private const val PRECACHE_MAX_BYTES_PER_SECOND = 128L * 1024L
        private const val PRECACHE_MAX_SOURCES = 200
        // A scene switch delivers "clear" (old scene unmounting) immediately
        // followed by "setPlaylist" (new scene mounting) from the same page
        // commit. Deferring the teardown this briefly lets that setPlaylist
        // cancel it and take over the live pipeline (seamless video→video).
        // If nothing follows — the next scene has no video — the teardown runs
        // moments later, invisible behind the already-opaque page.
        private const val CLEAR_COALESCE_MS = 150L
        private const val PLAYBACK_GUARD_CHECK_INTERVAL_MS = 3000L
        // Watchdog for a decoder that never emits the first frame — without it
        // a pre-first-frame stall left the screen black forever (the regular
        // guard deliberately skips the waitingForFirstFrame phase).
        private const val FIRST_FRAME_STALL_TIMEOUT_MS = 8000L
        // Prefer the real rendered-frame callback. A few old hardware decoders
        // never emit it, so use READY only as a delayed fallback after giving
        // the SurfaceView time to receive a frame.
        private const val FIRST_FRAME_READY_FALLBACK_MS = 750L
        private const val PLAYBACK_GUARD_STALL_TIMEOUT_MS = 12000L
        // The pipeline plays hidden until its first rendered frame (old
        // decoders emit no frame while paused). If the reveal got delayed and
        // the clip drifted past this, realign to zero so viewers never see a
        // clip start from its middle.
        private const val REVEAL_REALIGN_THRESHOLD_MS = 500L
        // Rebuffers past this position count as mid-play (startup/seek
        // buffering is expected and excluded); this many per clip per session
        // marks its cache entry as bad and schedules a clean re-download.
        private const val MID_CLIP_REBUFFER_POSITION_MS = 2_000L
        private const val MID_CLIP_REBUFFERS_BEFORE_EVICTION = 2
        // Sync with the group's program: a drift past the first is seeked,
        // past the second nudged by ±3% speed. A seek aims ahead by at most
        // the third (a slow first seek must not make every next one overshoot).
        private const val SYNC_HARD_SEEK_DRIFT_MS = 200L
        private const val SYNC_SOFT_DRIFT_MS = 60L
        private const val SYNC_SOFT_EXIT_MS = 20L
        // Up to 3 s: an exact seek far from a keyframe (the clips have one
        // every ~8 s) takes that long on an S905-class box.
        private const val SYNC_SEEK_LATENCY_MAX_MS = 3_000L
        private const val SYNC_SEEK_LEAD_MARGIN_MS = 150L
        // A seek that took longer than this was not the decoder's doing.
        private const val SYNC_SEEK_STALE_MS = 5_000L
        // Ahead of the program by up to this: pause on the frame and wait.
        private const val SYNC_HOLD_MAX_MS = 3_000L
        // A handover whose first frame is never reported stops blocking
        // correction after this.
        private const val SYNC_HANDOVER_GRACE_MS = 1_500L
        // A clip just started (gapless or handed over) lands a little off the
        // program: whole-second catalog durations against the file's own end.
        // That is eased in at ±3% speed; a seek or pause there is what viewers
        // saw as a freeze on every clip of an appliance.
        private const val SYNC_START_SETTLE_MS = 3_000L
        private const val SYNC_START_HARD_DRIFT_MS = 1_500L
        // The queued next clip is waited for when the current file ends this soon.
        private const val SYNC_QUEUED_NEXT_WAIT_MS = 1_000L
        private const val SYNC_CLIP_RETRY_MS = 3_000L
        // The program's next clip downloads above the clips' bitrate (720p up
        // to 2.5 Mbit/s) so it keeps ahead of playback; the precache's rate
        // would fall behind a run of clips not on disk.
        private const val SYNC_NEXT_CLIP_MAX_BYTES_PER_SECOND = 384L * 1024L
        // The page announces the scene duration with setPlaylist. Inside this
        // window before the scene ends, a finishing clip freezes on its last
        // frame instead of rolling into a fresh pass that the scene switch
        // would cut off after a couple of seconds.
        private const val SCENE_END_HOLD_WINDOW_MS = 4_000L
        // If the promised scene switch never comes, resume the rotation.
        private const val SCENE_END_HOLD_MAX_MS = 10_000L
        private const val PLAYBACK_GUARD_RECOVERY_COOLDOWN_MS = 2500L
        private const val PLAYBACK_PROGRESS_EPSILON_MS = 250L

        private fun throttleBackgroundTransfer(
            transferredBytes: Long,
            startedAtMs: Long,
            maxBytesPerSecond: Long,
        ) {
            if (startedAtMs <= 0L || maxBytesPerSecond <= 0L) {
                return
            }
            val expectedElapsedMs = transferredBytes * 1000L / maxBytesPerSecond
            val actualElapsedMs = SystemClock.elapsedRealtime() - startedAtMs
            val delayMs = expectedElapsedMs - actualElapsedMs
            if (delayMs <= 0L) {
                return
            }
            try {
                Thread.sleep(delayMs)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Media prefetch interrupted").apply {
                    initCause(error)
                }
            }
        }

        @Volatile
        private var sharedVideoCache: SimpleCache? = null

        @Volatile
        private var sharedVideoCachePath: String? = null

        @Volatile
        private var sharedDatabaseProvider: StandaloneDatabaseProvider? = null

        // The cap the shared cache was actually created with. The SimpleCache is a
        // process-wide singleton, so its LRU cap is fixed at first creation; callers
        // read this back to keep their prefetch budget aligned with the real cap.
        @Volatile
        private var sharedVideoCacheMaxBytes: Long = VIDEO_CACHE_MAX_BYTES

        private fun obtainSharedVideoCache(context: Context, cacheDir: File, maxBytes: Long): SimpleCache {
            synchronized(this) {
                val desiredPath = cacheDir.absolutePath
                val existing = sharedVideoCache
                if (existing != null && sharedVideoCachePath == desiredPath) {
                    return existing
                }
                if (existing != null) {
                    try {
                        existing.release()
                    } catch (_: Throwable) {
                        // no-op
                    }
                    sharedVideoCache = null
                    sharedVideoCachePath = null
                }

                val provider = sharedDatabaseProvider ?: StandaloneDatabaseProvider(context).also {
                    sharedDatabaseProvider = it
                }
                val cache = SimpleCache(
                    cacheDir,
                    LeastRecentlyUsedCacheEvictor(maxBytes),
                    provider,
                )
                sharedVideoCache = cache
                sharedVideoCachePath = desiredPath
                sharedVideoCacheMaxBytes = maxBytes
                return cache
            }
        }

        fun ensureDirectoryWritable(dir: File): Boolean {
            return try {
                if (!dir.exists() && !dir.mkdirs()) {
                    return false
                }
                dir.isDirectory && dir.canWrite()
            } catch (_: Throwable) {
                false
            }
        }

        fun resolveVideoCacheDir(context: Context): File {
            val externalDirs = context.getExternalFilesDirs(null).filterNotNull()
            val removableDir = externalDirs.firstOrNull {
                Environment.isExternalStorageRemovable(it) && ensureDirectoryWritable(it)
            }
            if (removableDir != null) {
                return File(removableDir, VIDEO_CACHE_DIR_NAME).apply { mkdirs() }
            }
            val internalExternalDir = externalDirs.firstOrNull {
                !Environment.isExternalStorageRemovable(it) && ensureDirectoryWritable(it)
            }
            if (internalExternalDir != null) {
                return File(internalExternalDir, VIDEO_CACHE_DIR_NAME).apply { mkdirs() }
            }
            val internalDir = context.cacheDir.takeIf { ensureDirectoryWritable(it) }
            if (internalDir != null) {
                return File(internalDir, VIDEO_CACHE_DIR_NAME).apply { mkdirs() }
            }
            return File(context.cacheDir, VIDEO_CACHE_DIR_NAME).apply { mkdirs() }
        }

        private fun imageCacheDirFor(context: Context): File {
            val root = resolveVideoCacheDir(context).parentFile ?: context.cacheDir
            return File(root, IMAGE_CACHE_DIR_NAME).apply { mkdirs() }
        }

        private fun shortNameFromUrl(url: String): String {
            val withoutQuery = url.substringBefore('?')
            val last = withoutQuery.substringAfterLast('/')
            return if (last.isNotEmpty()) last else url
        }

        // Snapshot of the on-device screen cache for the web-admin "Screen Cache"
        // card. Returns primitives/lists that MethodChannel serializes as-is.
        fun collectScreenCacheInfo(context: Context): Map<String, Any?> {
            val videoDir = resolveVideoCacheDir(context)
            val imageDir = imageCacheDirFor(context)

            val videoItems = ArrayList<Map<String, Any?>>()
            var videoBytes = 0L
            var videoCount = 0
            val cache = sharedVideoCache
            if (cache != null) {
                for (key in HashSet(cache.keys)) {
                    val bytes = try {
                        cache.getCachedBytes(key, 0, Long.MAX_VALUE)
                    } catch (_: Throwable) {
                        0L
                    }
                    videoBytes += bytes
                    videoCount++
                    videoItems.add(
                        mapOf(
                            "name" to shortNameFromUrl(key),
                            // Cache key is "video:<absolute source URL>" — strip the
                            // prefix to expose the original CDN URL for a view link.
                            "url" to key.removePrefix("video:"),
                            "bytes" to bytes,
                        ),
                    )
                }
            } else {
                // No live SimpleCache instance: fall back to a directory size probe
                // (chunks can't be mapped back to clip URLs without opening it).
                videoDir.walkTopDown().filter { it.isFile }.forEach {
                    videoBytes += it.length()
                    videoCount++
                }
            }

            val imageFiles = imageDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".webp", ignoreCase = true) }
                ?: emptyList()
            val imageBytes = imageFiles.fold(0L) { acc, file -> acc + file.length() }

            var newestMs = 0L
            imageFiles.forEach { if (it.lastModified() > newestMs) newestMs = it.lastModified() }
            videoDir.walkTopDown().filter { it.isFile }.forEach {
                if (it.lastModified() > newestMs) newestMs = it.lastModified()
            }

            videoItems.sortByDescending { (it["bytes"] as? Long) ?: 0L }

            val pageFiles = pageCacheDirFor(context).listFiles()
                ?.filter { it.isFile && it.name.endsWith(".body") }
                ?: emptyList()
            val pageBytes = pageFiles.fold(0L) { acc, file -> acc + file.length() }

            return mapOf(
                "video" to mapOf(
                    "count" to videoCount,
                    "bytes" to videoBytes,
                    "items" to videoItems.take(100),
                ),
                "images" to mapOf(
                    "count" to imageFiles.size,
                    "bytes" to imageBytes,
                ),
                "page" to mapOf(
                    "count" to pageFiles.size,
                    "bytes" to pageBytes,
                ),
                "newestMs" to newestMs,
            )
        }

        private fun pageCacheDirFor(context: Context): File {
            val root = resolveVideoCacheDir(context).parentFile ?: context.cacheDir
            return File(root, PAGE_CACHE_DIR_NAME).apply { mkdirs() }
        }

        fun clearScreenCache(context: Context) {
            val cache = sharedVideoCache
            if (cache != null) {
                for (key in HashSet(cache.keys)) {
                    try {
                        cache.removeResource(key)
                    } catch (_: Throwable) {
                        // best effort
                    }
                }
            } else {
                // Safe to delete on disk only when no SimpleCache instance holds it.
                resolveVideoCacheDir(context).listFiles()?.forEach { it.deleteRecursively() }
            }
            imageCacheDirFor(context).listFiles()
                ?.filter { it.isFile && it.name.endsWith(".webp", ignoreCase = true) }
                ?.forEach { it.delete() }
            pageCacheDirFor(context).listFiles()
                ?.filter { it.isFile }
                ?.forEach { it.delete() }
        }
    }

    private lateinit var stageLayout: FrameLayout
    private lateinit var rootLayout: FrameLayout
    private var screenRotation: Int = 0
    @Volatile
    private var codecRotation: Int = 0
    private var uprightVideoWidth = 0
    private var uprightVideoHeight = 0
    private lateinit var videoLayer: FrameLayout
    private lateinit var videoPlayerView: PlayerView
    private lateinit var dimOverlayView: View
    private lateinit var transitionOverlayView: View
    private lateinit var webView: WebView
    private lateinit var marqueeOverlayController: MarqueeOverlayController


    private var player: ExoPlayer? = null
    private var playlist: List<String> = emptyList()
    private val playQueue = mutableListOf<Int>()
    private val mediaIdToPlaylistIndex = mutableMapOf<String, Int>()
    private var mediaIdSerial: Long = 0
    private var currentIndex: Int = -1
    private var currentOwnerId: String? = null
    private var currentPlaylistKey: String = ""
    private var currentPlaybackMode = PlaybackMode.RANDOM
    private var currentDimAlpha: Float = 0f
    private var currentPlacement: VideoPlacement? = null
    private var cachedSceneViewportRect: RectF? = null
    private var waitingForFirstFrame = false
    private var firstFrameWaitToken = 0L
    private var revealRealignToken = -1L
    private var pendingRevealAfterTransform = false
    private var firstFrameWaitStartedAtMs = 0L
    private var pendingClearRunnable: Runnable? = null
    // A handover cut is waiting for the new clip's first rendered frame; the
    // clock may drift while a slow decoder warms up (the old clip's last frame
    // holds meanwhile), so that first frame must realign to zero too.
    private var handoverAwaitingFirstFrame = false
    // Scene-length awareness (0 = unknown / old web bundle): lets a clip end
    // on its last frame right before the scene switch instead of looping.
    private var currentSceneDurationMs = 0L
    private var scenePlaybackStartedAtMs = 0L
    // Cache self-heal: a clip that repeatedly rebuffers mid-play despite being
    // "fully cached" usually has corrupt spans or wrong length metadata (a
    // truncated download) — evict it so it re-downloads cleanly.
    private val midClipRebufferCounts = HashMap<String, Int>()
    private val pendingCacheEvictions = HashSet<String>()
    // Cache-only playback: true while the current playlist has no fully cached
    // clip yet — the video layer stays hidden, the page renders the scene
    // opaquely, and the first clip is being downloaded with priority.
    private var awaitingFirstCachedClip = false
    // Quiet first-frame wait: the video joins a scene already on screen, so
    // the page keeps its normal background instead of the black shutter.
    private var suppressWaitingBlackout = false
    private val closeTapSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop.toFloat() }
    private var closeTapDownX: Float = 0f
    private var closeTapDownY: Float = 0f
    private var lowPerformanceMode: Boolean = false
    private val playbackGuardHandler = Handler(Looper.getMainLooper())
    private var playbackGuardRunnable: Runnable? = null
    private var lastObservedPlaybackPositionMs: Long = -1L
    private var lastPlaybackProgressRealtimeMs: Long = 0L
    private var lastRecoveryAttemptRealtimeMs: Long = 0L
    private lateinit var playbackCacheDataSourceFactory: CacheDataSource.Factory
    private lateinit var prefetchCacheDataSourceFactory: CacheDataSource.Factory
    private lateinit var precacheCacheDataSourceFactory: CacheDataSource.Factory
    private lateinit var syncClipCacheDataSourceFactory: CacheDataSource.Factory
    private lateinit var syncDueCacheDataSourceFactory: CacheDataSource.Factory
    private val syncClipExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var syncClipFuture: Future<*>? = null
    @Volatile
    private var syncClipWriter: CacheWriter? = null
    private var syncClipSource: String? = null
    private var syncClipDueNow = false
    @Volatile
    private var syncClipRetryAtMs = 0L
    private var lastPrecacheKey: String = ""
    private val mediaPrefetchPermit = Semaphore(1, true)
    private val prefetchExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var prefetchFuture: Future<*>? = null
    @Volatile
    private var prefetchToken: Int = 0
    @Volatile
    private var activeCacheWriter: CacheWriter? = null
    private lateinit var videoCache: SimpleCache
    private var videoCacheMaxBytes: Long = VIDEO_CACHE_MAX_BYTES
    private lateinit var imageCacheDir: File
    private var imageCacheMaxBytes: Long = IMAGE_CACHE_MAX_BYTES
    private val imageCacheLocks = ConcurrentHashMap<String, Any>()
    private lateinit var pageCacheDir: File
    private val pageCacheLocks = ConcurrentHashMap<String, Any>()
    // Host of the page being shown; its static assets are what the page cache
    // keeps besides the document and the screen JSON.
    @Volatile
    private var pageHost: String? = null
    private val imagePrefetchExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var imagePrefetchFuture: Future<*>? = null
    @Volatile
    private var imagePrefetchToken: Int = 0
    @Volatile
    private var activeImagePrefetchConnection: HttpURLConnection? = null

    // Diagnostics: what the screen did, for Spot's lifecycle events.
    private var createdAtMs = 0L
    private var openedReported = false
    private var currentPageUrl: String? = null
    private var pageLoadStartedAtMs = 0L
    private var pageLoadReported = false
    private var mainFrameErrorSeen = false
    private var closeCause: String? = null
    private var closeDetail: String? = null
    private var lastPageHeartbeatAtMs = 0L
    private var pageHeartbeatLostReported = false
    private val renderRecoveries = ArrayDeque<Long>()
    private val pageHeartbeatRunnable = object : Runnable {
        override fun run() {
            checkPageHeartbeat()
            playbackGuardHandler.postDelayed(this, PAGE_HEARTBEAT_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SpotDiagnostics.init(applicationContext)
        createdAtMs = SystemClock.elapsedRealtime()
        lowPerformanceMode = intent?.getBooleanExtra(EXTRA_LOW_PERFORMANCE_MODE, false) ?: false
        screenRotation = normalizeRotation(intent?.getIntExtra(EXTRA_ROTATION, 0) ?: 0)
        // Allow inspecting the screen-player WebView from desktop Chrome via
        // chrome://inspect (Elements/Console/Performance/Paint-flashing) — only
        // in debuggable builds, so production/release stays locked down.
        if (0 != (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        setupWindow()
        initPlayer()

        marqueeOverlayController = MarqueeOverlayController(this)
        try {
            webView = createWebView()
        } catch (error: Throwable) {
            // No WebView provider, or one mid-update: the screen cannot exist.
            // Report it and close instead of crashing the whole app.
            SpotDiagnostics.e(TAG, "WebView construction failed", error)
            VisualizerController.notifyEvent(
                "screen_webview_unavailable",
                mapOf("exception" to "${error.javaClass.name}: ${error.message}"),
            )
            closeCause = "error"
            closeDetail = "webview_unavailable"
            VisualizerController.notifyError("Screen is unavailable on this device (WebView)")
            finish()
            return
        }
        setContentView(createLayout())

        videoPlayerView.player = player
        VisualizerController.currentActivity = this

        val url = intent?.getStringExtra(EXTRA_URL)
        if (url.isNullOrEmpty()) {
            VisualizerController.notifyError("Missing visualizer URL")
            finish()
        } else {
            loadUrl(url)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!openedReported && ::webView.isInitialized) {
            openedReported = true
            VisualizerController.notifyEvent(
                "screen_opened",
                mapOf("ms" to (SystemClock.elapsedRealtime() - createdAtMs), "url_host" to pageHost),
            )
        }
    }

    @Deprecated("Still delivered for the targets Spot runs on")
    override fun onBackPressed() {
        closeCause = closeCause ?: "back_button"
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        SpotDiagnostics.i(TAG, "user left the screen (home)")
        if (closeCause == null) closeDetail = "user_leave"
    }

    fun closeWithCause(cause: String) {
        if (closeCause == null) closeCause = cause
        finish()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        lowPerformanceMode = intent?.getBooleanExtra(EXTRA_LOW_PERFORMANCE_MODE, lowPerformanceMode) ?: lowPerformanceMode
        if (intent?.hasExtra(EXTRA_ROTATION) == true) {
            setScreenRotation(intent.getIntExtra(EXTRA_ROTATION, 0))
        }
        intent?.getStringExtra(EXTRA_URL)?.let { loadUrl(it) }
    }

    fun setScreenRotation(degrees: Int) {
        val normalized = normalizeRotation(degrees)
        if (normalized == screenRotation) return
        screenRotation = normalized
        applyScreenRotation()
    }

    private fun normalizeRotation(degrees: Int): Int =
        when (degrees) {
            90, 180, 270 -> degrees
            else -> 0
        }

    private fun applyScreenRotation() {
        val stageWidth = stageLayout.width
        val stageHeight = stageLayout.height
        if (stageWidth <= 0 || stageHeight <= 0) return
        val sideways = screenRotation == 90 || screenRotation == 270
        val width = if (sideways) stageHeight else stageWidth
        val height = if (sideways) stageWidth else stageHeight
        val params = rootLayout.layoutParams as FrameLayout.LayoutParams
        if (params.width != width || params.height != height) {
            rootLayout.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
        }
        rootLayout.rotation = screenRotation.toFloat()
        placeVideoLayerForRotation()
    }

    // On a rotated screen the video layer leaves the rotated root
    // for the unrotated stage (a SurfaceView inside a rotated parent is neither
    // placed nor turned), its rect is mapped onto the stage and the decoder
    // turns the picture. The root goes transparent so the stage's video shows
    // through the page.
    private fun isVideoOnStage(): Boolean = screenRotation != 0

    private fun placeVideoLayerForRotation() {
        codecRotation = if (isVideoOnStage()) screenRotation else 0
        val target = if (isVideoOnStage()) stageLayout else rootLayout
        if (videoLayer.parent !== target) {
            (videoLayer.parent as? android.view.ViewGroup)?.removeView(videoLayer)
            target.addView(videoLayer, 0, FrameLayout.LayoutParams(videoLayer.layoutParams ?: FrameLayout.LayoutParams(0, 0)))
        }
        rootLayout.setBackgroundColor(if (isVideoOnStage()) Color.TRANSPARENT else Color.BLACK)
        if (videoLayer.visibility == View.VISIBLE) {
            applyStoredPlacement()
        }
        layoutRotatedVideo()
    }

    // The player sizes its surface by the frame it decodes, before the decoder
    // turns it, so a turned clip came out squeezed. On the stage the surface is
    // sized here instead: the clip shown whole in the layer as the turned page
    // sees it, then turned back into stage axes. Whole, not cropped: Amlogic's
    // video plane ignores a source crop and squeezes a surface larger than the
    // screen into it (x96 mini, 2026-11-17). The server's other-orientation
    // version of each clip makes "whole" fill the layer.
    private fun layoutRotatedVideo() {
        val layerParams = videoLayer.layoutParams
        val layerW = layerParams?.width ?: 0
        val layerH = layerParams?.height ?: 0
        if (!isVideoOnStage() || uprightVideoWidth <= 0 || uprightVideoHeight <= 0 || layerW <= 0 || layerH <= 0) {
            if (videoPlayerView.resizeMode != AspectRatioFrameLayout.RESIZE_MODE_ZOOM) {
                videoPlayerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                videoPlayerView.layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                )
            }
            return
        }
        val sideways = screenRotation == 90 || screenRotation == 270
        val pageW = if (sideways) layerH else layerW
        val pageH = if (sideways) layerW else layerH
        val videoAspect = uprightVideoWidth.toFloat() / uprightVideoHeight
        val (fitW, fitH) = if (pageW.toFloat() / pageH > videoAspect) {
            (pageH * videoAspect).roundToInt() to pageH
        } else {
            pageW to (pageW / videoAspect).roundToInt()
        }
        val stageW = if (sideways) fitH else fitW
        val stageH = if (sideways) fitW else fitH
        videoPlayerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
        val current = videoPlayerView.layoutParams as? FrameLayout.LayoutParams
        if (current?.width != stageW || current.height != stageH || current.gravity != Gravity.CENTER) {
            videoPlayerView.layoutParams = FrameLayout.LayoutParams(stageW, stageH, Gravity.CENTER)
        }
    }

    private fun rootRectOnStage(left: Int, top: Int, w: Int, h: Int, rootW: Int, rootH: Int): IntArray {
        val dx = left + w / 2f - rootW / 2f
        val dy = top + h / 2f - rootH / 2f
        val (rx, ry) = when (screenRotation) {
            90 -> -dy to dx
            180 -> -dx to -dy
            270 -> dy to -dx
            else -> dx to dy
        }
        val sideways = screenRotation == 90 || screenRotation == 270
        val stageW = if (sideways) h else w
        val stageH = if (sideways) w else h
        val cx = stageLayout.width / 2f + rx
        val cy = stageLayout.height / 2f + ry
        return intArrayOf((cx - stageW / 2f).roundToInt(), (cy - stageH / 2f).roundToInt(), stageW, stageH)
    }

    override fun onDestroy() {
        super.onDestroy()
        playbackGuardHandler.removeCallbacks(pageHeartbeatRunnable)
        val shownMs = SystemClock.elapsedRealtime() - createdAtMs
        val cause = closeCause
            ?: if (closeDetail == "user_leave") "user_leave" else if (isFinishing) "other" else "destroyed"
        VisualizerController.notifyEvent(
            "screen_closed",
            mapOf(
                "cause" to cause,
                "detail" to closeDetail,
                "shown_ms" to shownMs,
                "finishing" to isFinishing,
                "changing_configurations" to isChangingConfigurations,
            ),
        )
        if (!::webView.isInitialized) {
            if (VisualizerController.currentActivity == this) {
                VisualizerController.currentActivity = null
            }
            prefetchExecutor.shutdownNow()
            syncClipExecutor.shutdownNow()
            imagePrefetchExecutor.shutdownNow()
            player?.release()
            player = null
            VisualizerController.notifyClosed()
            return
        }
        stopPlaybackGuard()
        if (VisualizerController.currentActivity == this) {
            VisualizerController.currentActivity = null
        }
        clearNativeVideo()
        marqueeOverlayController.clearAll()
        cancelVideoPrefetch()
        prefetchExecutor.shutdownNow()
        try {
            syncClipWriter?.cancel()
        } catch (_: Throwable) {
            // no-op
        }
        syncClipExecutor.shutdownNow()
        cancelImagePrefetch()
        imagePrefetchExecutor.shutdownNow()
        videoPlayerView.player = null
        player?.release()
        player = null
        webView.destroy()
        VisualizerController.notifyClosed()
    }

    fun runJavaScript(script: String) {
        if (!::webView.isInitialized) return
        webView.evaluateJavascript(script, null)
    }

    private fun urlHost(url: String?): String? = try {
        url?.let { Uri.parse(it).host }
    } catch (_: Throwable) {
        null
    }

    // A download cancelled for a newer need surfaces wrapped (HttpDataSource
    // around InterruptedIOException); it is not a media failure.
    private fun isCancellation(error: Throwable): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 8) {
            if (current is InterruptedIOException || current is InterruptedException) return true
            current = current.cause
            depth++
        }
        return false
    }

    private fun reportMediaError(kind: String, source: String?, error: String?) {
        VisualizerController.notifyEvent(
            "media_error",
            mapOf("kind" to kind, "url_host" to urlHost(source), "url" to source, "error" to error),
            throttleKey = "media_error:$kind",
            throttleMs = MEDIA_ERROR_THROTTLE_MS,
        )
    }

    private fun startPageHeartbeat() {
        playbackGuardHandler.removeCallbacks(pageHeartbeatRunnable)
        lastPageHeartbeatAtMs = SystemClock.elapsedRealtime()
        pageHeartbeatLostReported = false
        playbackGuardHandler.postDelayed(pageHeartbeatRunnable, PAGE_HEARTBEAT_INTERVAL_MS)
    }

    // The page's JS must answer a trivial evaluate; a hung renderer or a
    // frozen main thread of the page never calls back.
    private fun checkPageHeartbeat() {
        if (isFinishing || isDestroyed || !::webView.isInitialized) return
        val now = SystemClock.elapsedRealtime()
        val silentMs = now - lastPageHeartbeatAtMs
        if (silentMs >= PAGE_HEARTBEAT_LOST_AFTER_MS && !pageHeartbeatLostReported) {
            pageHeartbeatLostReported = true
            VisualizerController.notifyEvent(
                "screen_heartbeat_lost",
                mapOf("silent_ms" to silentMs, "url_host" to pageHost),
            )
        }
        val view = webView
        try {
            view.evaluateJavascript("1") {
                if (view !== webView) return@evaluateJavascript
                val wasLost = pageHeartbeatLostReported
                lastPageHeartbeatAtMs = SystemClock.elapsedRealtime()
                pageHeartbeatLostReported = false
                if (wasLost) {
                    SpotDiagnostics.w(TAG, "page heartbeat recovered after ${SystemClock.elapsedRealtime() - now + silentMs}ms")
                }
            }
        } catch (error: Throwable) {
            SpotDiagnostics.w(TAG, "page heartbeat evaluate failed", error)
        }
    }

    private fun reportPageError(kind: String, code: Int, description: String?, url: String?) {
        mainFrameErrorSeen = true
        SpotDiagnostics.w(TAG, "page error kind=$kind code=$code description=$description url=$url")
        VisualizerController.notifyEvent(
            "screen_page_error",
            mapOf(
                "kind" to kind,
                "code" to code,
                "description" to description,
                "url_host" to urlHost(url),
                "url" to url,
            ),
            throttleKey = "page_error:$kind:$code",
            throttleMs = MEDIA_ERROR_THROTTLE_MS,
        )
    }

    // The renderer died (crash or killed for memory). Returning true keeps the
    // app alive; the screen comes back on a fresh WebView. A renderer that
    // keeps dying is given up on and the screen closed.
    private fun recoverFromRenderProcessGone(view: WebView?, didCrash: Boolean, priority: Int) {
        val now = SystemClock.elapsedRealtime()
        while (renderRecoveries.isNotEmpty() && now - renderRecoveries.first() > RENDER_RECOVERY_WINDOW_MS) {
            renderRecoveries.removeFirst()
        }
        renderRecoveries.addLast(now)
        val giveUp = renderRecoveries.size > RENDER_RECOVERY_MAX
        VisualizerController.notifyEvent(
            "screen_render_process_gone",
            mapOf(
                "did_crash" to didCrash,
                "priority" to priority,
                "recoveries_in_window" to renderRecoveries.size,
                "gave_up" to giveUp,
                "url_host" to pageHost,
            ),
        )
        val dead = view ?: webView
        val parent = dead.parent as? ViewGroup
        val index = parent?.indexOfChild(dead) ?: -1
        parent?.removeView(dead)
        try {
            dead.destroy()
        } catch (_: Throwable) {
        }
        if (giveUp || isFinishing || isDestroyed) {
            closeCause = "error"
            closeDetail = "render_process_gone"
            finish()
            return
        }
        try {
            marqueeOverlayController.clearAll()
            val fresh = createWebView()
            webView = fresh
            val target = parent ?: rootLayout
            val params = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            if (index >= 0) target.addView(fresh, index, params) else target.addView(fresh, params)
            val url = currentPageUrl
            if (url != null) loadUrl(url)
        } catch (error: Throwable) {
            SpotDiagnostics.e(TAG, "WebView could not be recreated", error)
            closeCause = "error"
            closeDetail = "render_recreate_failed"
            finish()
        }
    }

    private fun setupWindow() {
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.decorView.post {
                window.insetsController?.hide(
                    WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars(),
                )
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                    android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    private fun initPlayer() {
        initVideoCaching()
        initImageCaching()
        val mediaSourceFactory = DefaultMediaSourceFactory(playbackCacheDataSourceFactory)
        val silentVideoAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val noAudioTracks = TrackSelectionParameters.Builder(this)
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()

        val renderersFactory = RotatingVideoRenderersFactory(this, { codecRotation }) { width, height ->
            runOnUiThread {
                uprightVideoWidth = width
                uprightVideoHeight = height
                layoutRotatedVideo()
            }
        }
        player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
            .apply {
            repeatMode = Player.REPEAT_MODE_OFF
            playWhenReady = true
            videoScalingMode = if (lowPerformanceMode) {
                C.VIDEO_SCALING_MODE_SCALE_TO_FIT
            } else {
                C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
            }
            volume = 0f
            trackSelectionParameters = noAudioTracks
            // Do not participate in Android audio focus - audio app remains authoritative.
            setAudioAttributes(silentVideoAttrs, false)
            addListener(
                object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        adoptQueuedSyncClip(mediaItem?.mediaId)
                        val mediaId = mediaItem?.mediaId
                        if (!mediaId.isNullOrEmpty()) {
                            val transitionedIndex = mediaIdToPlaylistIndex[mediaId]
                            if (transitionedIndex != null) {
                                currentIndex = transitionedIndex
                            }
                        }

                        processPendingCacheEvictions()

                        dropPlayedItems()
                        ensureQueueDepth()
                        // A loop resets currentPosition to zero. Treat the item
                        // transition itself as progress so the watchdog does not
                        // mistake the next loop for a 12-second decoder stall.
                        markPlaybackProgressIfAdvanced(forceRefresh = true)

                        // Keep transitions hard-cut here: visual overlay fade can drift
                        // behind the actual decoder frame switch on some devices.
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY && waitingForFirstFrame) {
                            scheduleFirstFrameReadyFallback()
                        }
                        if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                            onSyncSeekSettled()
                        }
                        // Mid-playback rebuffer = the visible "micro-freeze".
                        // Cheap diagnostic, visible via `adb logcat -s VisualizerActivity`.
                        // A seek of the sync's own buffers too; it says nothing
                        // about the cache entry and must not get it evicted.
                        if (playbackState == Player.STATE_BUFFERING && !waitingForFirstFrame && syncSeekRequestedAtMs == 0L) {
                            val position = player?.currentPosition ?: 0L
                            val source = player?.currentMediaItem?.localConfiguration?.uri?.toString()
                            Log.w(TAG, "rebuffering at ${position}ms of $source")
                            // A "fully cached" clip must never rebuffer mid-play;
                            // when one does repeatedly, its cache entry is bad
                            // (corrupt span / truncated length metadata) —
                            // schedule a clean re-download.
                            if (source != null && position > MID_CLIP_REBUFFER_POSITION_MS) {
                                val count = (midClipRebufferCounts[source] ?: 0) + 1
                                midClipRebufferCounts[source] = count
                                if (count >= MID_CLIP_REBUFFERS_BEFORE_EVICTION) {
                                    Log.w(TAG, "clip rebuffered mid-play $count times, scheduling cache eviction: $source")
                                    pendingCacheEvictions.add(source)
                                }
                            }
                        }
                        markPlaybackProgressIfAdvanced()
                        if (playbackState == Player.STATE_ENDED) {
                            if (syncVideoPositionMs != null) {
                                // The group's program picks what plays next; a
                                // cut here would restart the clip out of step.
                                Log.d(TAG, "clip ended in sync, holding last frame for the program")
                            } else if (isInSceneEndWindow()) {
                                // Scene switch imminent: hold the last frame.
                                // The guard resumes rotation if it never comes.
                                Log.d(TAG, "clip ended inside the scene-end window, holding last frame")
                            } else {
                                hardCutToNext()
                            }
                        }
                    }

                    override fun onRenderedFirstFrame() {
                        if (waitingForFirstFrame) {
                            pendingRevealAfterTransform = true
                            maybeRevealVideoAfterFirstFrame()
                        } else {
                            // Handover cut: the clock ran while the decoder
                            // warmed up behind the old clip's held frame —
                            // snap the new clip back to zero, same rule as
                            // the reveal path.
                            if (handoverAwaitingFirstFrame) {
                                handoverAwaitingFirstFrame = false
                                val instance = player
                                // In sync the clip is eased onto the program by
                                // the correction's start window, not seeked here.
                                if (instance != null && syncVideoPositionMs == null && instance.currentPosition > REVEAL_REALIGN_THRESHOLD_MS) {
                                    Log.d(
                                        TAG,
                                        "handover realign: clip drifted to ${instance.currentPosition}ms before first frame, restarting from 0",
                                    )
                                    realignRevealedClip(instance)
                                }
                            }
                            // Report readiness — the page anchors the scene
                            // timer on this event.
                            notifyNativeVideoReady(currentOwnerId)
                        }
                    }

                    override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                        maybeRevealVideoAfterFirstFrame()
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (isPlaying) {
                            markPlaybackProgressIfAdvanced(forceRefresh = true)
                        }
                    }

                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        Log.w(TAG, "player error, hard cut fallback: ${error.message}")
                        reportMediaError(
                            "player",
                            player?.currentMediaItem?.localConfiguration?.uri?.toString(),
                            "${error.errorCodeName}: ${error.message}",
                        )
                        transitionOverlayView.alpha = 0f
                        if (tryPlayCachedFallback()) {
                            return
                        }
                        hardCutToNext()
                    }
                },
            )
        }
    }

    private fun initVideoCaching() {
        val cacheDir = resolveVideoCacheDir(this)
        val appContext = applicationContext
        val desiredCap = resolveVideoCacheMaxBytes(cacheDir)
        val cache = obtainSharedVideoCache(appContext, cacheDir, desiredCap)
        videoCache = cache
        // The cache is a process-wide singleton whose cap is fixed at first creation;
        // read that real cap back so the prefetch budget can't overshoot it.
        videoCacheMaxBytes = sharedVideoCacheMaxBytes
        Log.d(TAG, "Video cache cap=${videoCacheMaxBytes / (1024L * 1024L)}MB dir=${cacheDir.absolutePath}")
        val httpFactory = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
        val upstreamFactory = DefaultDataSource.Factory(appContext, httpFactory)
        val limitedPrefetchUpstreamFactory = DataSource.Factory {
            BandwidthLimitedDataSource(
                upstreamFactory.createDataSource(),
                VIDEO_PREFETCH_MAX_BYTES_PER_SECOND,
            )
        }
        val cacheKeyFactory = CacheKeyFactory { dataSpec ->
            buildVideoCacheKey(dataSpec.uri)
        }
        Log.d(TAG, "Video cache directory: ${cacheDir.absolutePath}")

        // Let normal playback populate the cache. Otherwise the active video
        // and its background prefetch download the same bytes twice.
        playbackCacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheKeyFactory(cacheKeyFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        // Background prefetch fills cache out-of-band.
        prefetchCacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(limitedPrefetchUpstreamFactory)
            .setCacheKeyFactory(cacheKeyFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        // Next-scene precache: faster than the trickle, gentler than playback.
        val limitedPrecacheUpstreamFactory = DataSource.Factory {
            BandwidthLimitedDataSource(
                upstreamFactory.createDataSource(),
                PRECACHE_MAX_BYTES_PER_SECOND,
            )
        }
        precacheCacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(limitedPrecacheUpstreamFactory)
            .setCacheKeyFactory(cacheKeyFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        // A synced screen's next clip: ahead of playback, below full speed.
        val limitedSyncClipUpstreamFactory = DataSource.Factory {
            BandwidthLimitedDataSource(
                upstreamFactory.createDataSource(),
                SYNC_NEXT_CLIP_MAX_BYTES_PER_SECOND,
            )
        }
        // Blocking: a file another writer still holds is waited for, not read
        // past the cache (that downloaded all of it and stored nothing).
        syncClipCacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(limitedSyncClipUpstreamFactory)
            .setCacheKeyFactory(cacheKeyFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR or CacheDataSource.FLAG_BLOCK_ON_CACHE)
        // The clip due while the one before it holds: full speed.
        syncDueCacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheKeyFactory(cacheKeyFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR or CacheDataSource.FLAG_BLOCK_ON_CACHE)
    }


    // Preserve the cache already on disk, then allow it to grow by a fraction of currently
    // usable free space. Counting existing data separately is important: availableBytes does
    // not include it, and using only availableBytes would shrink and evict the offline cache
    // every time the process starts.
    private fun resolveVideoCacheMaxBytes(cacheDir: File): Long {
        return try {
            val stat = StatFs(cacheDir.absolutePath)
            val existingCacheBytes = cacheDirectoryBytes(cacheDir, VIDEO_CACHE_MAX_BYTES)
                .coerceIn(0L, VIDEO_CACHE_MAX_BYTES)
            val usableFree = (stat.availableBytes - MEDIA_CACHE_FREE_SPACE_RESERVE_BYTES)
                .coerceAtLeast(0L)
            val growthBudget = (usableFree.toDouble() * VIDEO_CACHE_FREE_SPACE_FRACTION).toLong()
            (existingCacheBytes + growthBudget)
                .coerceAtMost(VIDEO_CACHE_MAX_BYTES)
        } catch (error: Throwable) {
            Log.d(TAG, "Cache size probe failed, using default cap: ${error.message}")
            VIDEO_CACHE_MAX_BYTES
        }
    }

    private fun cacheDirectoryBytes(cacheDir: File, maxBytes: Long): Long {
        return cacheDir.walkTopDown()
            .filter { it.isFile }
            .fold(0L) { total, file ->
                (total + file.length()).coerceAtMost(maxBytes)
            }
    }

    private fun initImageCaching() {
        val videoCacheDir = resolveVideoCacheDir(this)
        val mediaCacheRoot = videoCacheDir.parentFile ?: cacheDir
        imageCacheDir = File(mediaCacheRoot, IMAGE_CACHE_DIR_NAME).apply { mkdirs() }
        imageCacheDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".tmp") }
            ?.forEach { it.delete() }
        imageCacheMaxBytes = resolveImageCacheMaxBytes(imageCacheDir)
        trimImageCache()
        Log.d(
            TAG,
            "Image cache cap=${imageCacheMaxBytes / (1024L * 1024L)}MB dir=${imageCacheDir.absolutePath}",
        )
        pageCacheDir = File(mediaCacheRoot, PAGE_CACHE_DIR_NAME).apply { mkdirs() }
        prunePageCache()
    }

    private fun resolveImageCacheMaxBytes(cacheDir: File): Long {
        return try {
            val stat = StatFs(cacheDir.absolutePath)
            val existingCacheBytes = cacheDirectoryBytes(cacheDir, IMAGE_CACHE_MAX_BYTES)
                .coerceIn(0L, IMAGE_CACHE_MAX_BYTES)
            val usableFree = (stat.availableBytes - MEDIA_CACHE_FREE_SPACE_RESERVE_BYTES)
                .coerceAtLeast(0L)
            val growthBudget = (usableFree.toDouble() * IMAGE_CACHE_FREE_SPACE_FRACTION).toLong()
            (existingCacheBytes + growthBudget)
                .coerceAtMost(IMAGE_CACHE_MAX_BYTES)
        } catch (error: Throwable) {
            Log.d(TAG, "Image cache size probe failed, using default cap: ${error.message}")
            IMAGE_CACHE_MAX_BYTES
        }
    }

    private fun buildVideoCacheKey(uri: Uri?): String {
        if (uri == null) {
            return "video:unknown"
        }
        // Keep the complete absolute URL so equal file names from different paths or hosts
        // can never share cached spans. Only fragments are excluded because they are not sent
        // to the server and therefore cannot identify different media bytes.
        val normalized = uri.buildUpon().fragment(null).build().toString()
        return "video:$normalized"
    }

    private fun createWebView(): WebView {
        return WebView(this).apply {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.loadsImagesAutomatically = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true)
            }
            setBackgroundColor(Color.TRANSPARENT)
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        closeTapDownX = event.x
                        closeTapDownY = event.y
                    }
                    MotionEvent.ACTION_UP -> {
                        val movedX = abs(event.x - closeTapDownX)
                        val movedY = abs(event.y - closeTapDownY)
                        if (event.pointerCount == 1 && movedX <= closeTapSlop && movedY <= closeTapSlop) {
                            closeVisualizerFromWebTap()
                        }
                    }
                }
                false
            }
            addJavascriptInterface(NativeVideoJsBridge(), "TunioNativeVideo")
            addJavascriptInterface(NativeImageCacheJsBridge(), "TunioNativeImageCache")
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    val message = consoleMessage?.message().orEmpty()
                    if (message.startsWith("[TunioImage]")) {
                        Log.d(
                            TAG,
                            "Image component ${message.removePrefix("[TunioImage]").trim()}",
                        )
                        return true
                    }
                    return super.onConsoleMessage(consoleMessage)
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    if (request?.method != "GET") {
                        return null
                    }
                    return interceptCachedImageRequest(request.url)
                        ?: interceptPageRequest(request)
                }

                @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
                override fun shouldInterceptRequest(view: WebView?, url: String?): WebResourceResponse? {
                    return interceptCachedImageRequest(url?.let(Uri::parse))
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame != true) return
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        reportPageError(
                            "network",
                            error?.errorCode ?: 0,
                            error?.description?.toString(),
                            request.url?.toString(),
                        )
                    }
                }

                @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
                override fun onReceivedError(
                    view: WebView?,
                    errorCode: Int,
                    description: String?,
                    failingUrl: String?,
                ) {
                    super.onReceivedError(view, errorCode, description, failingUrl)
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                        reportPageError("network", errorCode, description, failingUrl)
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?,
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    if (request?.isForMainFrame != true) return
                    reportPageError(
                        "http",
                        errorResponse?.statusCode ?: 0,
                        errorResponse?.reasonPhrase,
                        request.url?.toString(),
                    )
                }

                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                    val issuer = try {
                        error?.certificate?.issuedBy?.dName
                    } catch (_: Throwable) {
                        null
                    }
                    reportPageError(
                        "ssl",
                        error?.primaryError ?: -1,
                        "issuer=$issuer",
                        error?.url,
                    )
                    handler?.cancel()
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    val didCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) detail?.didCrash() ?: false else false
                    val priority = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) detail?.rendererPriorityAtExit() ?: -1 else -1
                    SpotDiagnostics.e(TAG, "render process gone crash=$didCrash priority=$priority")
                    recoverFromRenderProcessGone(view, didCrash, priority)
                    return true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    Log.d(TAG, "onPageFinished url=$url")
                    if (!pageLoadReported && pageLoadStartedAtMs > 0L) {
                        pageLoadReported = true
                        VisualizerController.notifyEvent(
                            "screen_page_loaded",
                            mapOf(
                                "ms" to (SystemClock.elapsedRealtime() - pageLoadStartedAtMs),
                                "url_host" to urlHost(url),
                                "had_error" to mainFrameErrorSeen,
                            ),
                        )
                    }
                    startPageHeartbeat()
                    // A fresh page re-registers its marquees; drop overlays the
                    // previous page never got to clear (crash, reload).
                    marqueeOverlayController.clearAll()
                    enforceWebViewMediaMuted(view)
                    syncPageTransparencyForNativeVideo(view)
                    applyLowPerformanceWebMode(view)
                    rootLayout.postDelayed({ enforceWebViewMediaMuted(view) }, 350L)
                    rootLayout.postDelayed({ syncPageTransparencyForNativeVideo(view) }, 350L)
                    rootLayout.postDelayed({ applyLowPerformanceWebMode(view) }, 350L)
                    rootLayout.postDelayed({ enforceWebViewMediaMuted(view) }, 1200L)
                    rootLayout.postDelayed({ syncPageTransparencyForNativeVideo(view) }, 1200L)
                    rootLayout.postDelayed({ applyLowPerformanceWebMode(view) }, 1200L)
                    view?.evaluateJavascript(
                        """
                        (function() {
                          var bridgeType = typeof (window.TunioNativeVideo && window.TunioNativeVideo.postMessage);
                          return JSON.stringify({
                            href: String(window.location.href || ''),
                            bridgeType: bridgeType
                          });
                        })();
                        """.trimIndent(),
                    ) { result ->
                        Log.d(TAG, "pageContext=$result")
                    }
                    VisualizerController.notifyReady()
                }
            }
        }
    }

    private fun closeVisualizerFromWebTap() {
        if (isFinishing || isDestroyed) {
            return
        }
        closeCause = closeCause ?: "other"
        closeDetail = "web_tap"
        clearNativeVideo()
        finish()
    }

    private fun enforceWebViewMediaMuted(view: WebView?) {
        view?.evaluateJavascript(
            """
            (function() {
              try {
                function muteElement(el) {
                  if (!el) return;
                  el.muted = true;
                  el.defaultMuted = true;
                  el.volume = 0;
                }

                var media = document.querySelectorAll('video,audio');
                for (var i = 0; i < media.length; i += 1) {
                  muteElement(media[i]);
                }

                if (!window.__tunioMuteObserver) {
                  window.__tunioMuteObserver = new MutationObserver(function(mutations) {
                    for (var i = 0; i < mutations.length; i += 1) {
                      var nodes = mutations[i].addedNodes || [];
                      for (var j = 0; j < nodes.length; j += 1) {
                        var node = nodes[j];
                        if (!node || node.nodeType !== 1) continue;
                        if (node.matches && node.matches('video,audio')) {
                          muteElement(node);
                        }
                        var nested = node.querySelectorAll ? node.querySelectorAll('video,audio') : [];
                        for (var k = 0; k < nested.length; k += 1) {
                          muteElement(nested[k]);
                        }
                      }
                    }
                  });
                  window.__tunioMuteObserver.observe(document.documentElement || document.body, {
                    childList: true,
                    subtree: true
                  });
                }

                return media.length;
              } catch (e) {
                return -1;
              }
            })();
            """.trimIndent(),
            null,
        )
    }

    private fun applyLowPerformanceWebMode(view: WebView?) {
        if (!lowPerformanceMode) {
            return
        }
        view?.evaluateJavascript(
            """
            (function() {
              try {
                var root = document.documentElement;
                var body = document.body;
                if (root && root.dataset) {
                  root.dataset.tunioPerformanceMode = 'low';
                }
                if (body && body.dataset) {
                  body.dataset.tunioPerformanceMode = 'low';
                }

                var stage = document.getElementById('tunio-scene-stage');
                var appRoot = document.getElementById('tunio-screen-player-root');
                if (stage && stage.dataset) stage.dataset.tunioPerformanceMode = 'low';
                if (appRoot && appRoot.dataset) appRoot.dataset.tunioPerformanceMode = 'low';

                var styleId = '__tunio_low_performance_style';
                var style = document.getElementById(styleId);
                if (!style) {
                  style = document.createElement('style');
                  style.id = styleId;
                  style.textContent = [
                    ':root{--tunio-performance-mode:low;}',
                    '*{-webkit-backdrop-filter:none !important;backdrop-filter:none !important;}',
                    '[style*="blur("],[style*="backdrop-filter"],[class*="blur"],[class*="glass"],[class*="frost"]{',
                    '  -webkit-backdrop-filter:none !important;',
                    '  backdrop-filter:none !important;',
                    '  filter:none !important;',
                    '}'
                  ].join('');
                  (document.head || root || body).appendChild(style);
                }

                return true;
              } catch (e) {
                return false;
              }
            })();
            """.trimIndent(),
            null,
        )
    }

    private fun createLayout(): FrameLayout {
        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        videoLayer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }

        videoPlayerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            setShutterBackgroundColor(Color.BLACK)
            alpha = 0f
            addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                val newWidth = right - left
                val newHeight = bottom - top
                val oldWidth = oldRight - oldLeft
                val oldHeight = oldBottom - oldTop
                if (newWidth <= 0 || newHeight <= 0) {
                    return@addOnLayoutChangeListener
                }
                if (newWidth == oldWidth && newHeight == oldHeight) {
                    return@addOnLayoutChangeListener
                }
                if (applyVideoCenterCropTransform()) {
                    maybeRevealVideoAfterFirstFrame()
                }
            }
        }

        dimOverlayView = View(this).apply {
            setBackgroundColor(Color.BLACK)
            alpha = 0f
        }

        transitionOverlayView = View(this).apply {
            setBackgroundColor(Color.BLACK)
            alpha = 0f
        }

        val matchParent = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )

        videoLayer.addView(videoPlayerView, FrameLayout.LayoutParams(matchParent))
        videoLayer.addView(dimOverlayView, FrameLayout.LayoutParams(matchParent))
        videoLayer.addView(transitionOverlayView, FrameLayout.LayoutParams(matchParent))

        rootLayout.addView(videoLayer, FrameLayout.LayoutParams(matchParent))
        rootLayout.addView(webView, FrameLayout.LayoutParams(matchParent))
        rootLayout.addView(marqueeOverlayController.layer, FrameLayout.LayoutParams(matchParent))

        rootLayout.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val newWidth = right - left
            val newHeight = bottom - top
            val oldWidth = oldRight - oldLeft
            val oldHeight = oldBottom - oldTop
            if (newWidth <= 0 || newHeight <= 0) {
                return@addOnLayoutChangeListener
            }
            if (newWidth == oldWidth && newHeight == oldHeight) {
                return@addOnLayoutChangeListener
            }
            if (videoLayer.visibility == View.VISIBLE) {
                applyStoredPlacement()
            }
        }

        stageLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            clipChildren = true
        }
        stageLayout.addView(
            rootLayout,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )
        stageLayout.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left == oldRight - oldLeft && bottom - top == oldBottom - oldTop) {
                return@addOnLayoutChangeListener
            }
            stageLayout.post { applyScreenRotation() }
        }

        return stageLayout
    }

    private fun loadUrl(url: String) {
        marqueeOverlayController.clearAll()
        pageHost = Uri.parse(url).host
        currentPageUrl = url
        pageLoadStartedAtMs = SystemClock.elapsedRealtime()
        pageLoadReported = false
        mainFrameErrorSeen = false
        webView.loadUrl(url)
    }

    private fun syncPageTransparencyForNativeVideo(view: WebView?) {
        val forceBlackBackground = waitingForFirstFrame && !suppressWaitingBlackout
        // No renderable video yet (nothing cached, or a quiet prepare): the
        // page must stay opaque and show the scene normally — neither the
        // transparent video hole nor the black shutter.
        val suppressVideoLayer = awaitingFirstCachedClip || (waitingForFirstFrame && suppressWaitingBlackout)
        if (view == null) {
            return
        }
        view.evaluateJavascript(
            """
            (function() {
              try {
                var stage = document.getElementById('tunio-scene-stage');
                var root = document.getElementById('tunio-screen-player-root');
                var hasVideoLayer =
                  (stage && stage.dataset && stage.dataset.tunioHasVideoLayer === '1') ||
                  (root && root.dataset && root.dataset.tunioHasVideoLayer === '1') ||
                  (document.documentElement.dataset && document.documentElement.dataset.tunioHasVideoLayer === '1') ||
                  (document.body && document.body.dataset && document.body.dataset.tunioHasVideoLayer === '1');
                var nativeMode =
                  (stage && stage.dataset && stage.dataset.tunioNativeVideoMode === '1') ||
                  (root && root.dataset && root.dataset.tunioNativeVideoMode === '1') ||
                  (document.documentElement.dataset && document.documentElement.dataset.tunioNativeVideoMode === '1') ||
                  (document.body && document.body.dataset && document.body.dataset.tunioNativeVideoMode === '1');
                var forceBlack = ${if (forceBlackBackground) "true" else "false"};
                var suppressVideo = ${if (suppressVideoLayer) "true" else "false"};
                var shouldBeTransparent = Boolean(hasVideoLayer && nativeMode && !forceBlack && !suppressVideo);

                var styleId = '__tunio_native_video_transparency';
                var style = document.getElementById(styleId);
                var blackoutStyleId = '__tunio_native_video_blackout';
                var blackoutStyle = document.getElementById(blackoutStyleId);

                if (shouldBeTransparent) {
                  if (blackoutStyle && blackoutStyle.parentNode) {
                    blackoutStyle.parentNode.removeChild(blackoutStyle);
                  }
                  if (!style) {
                    style = document.createElement('style');
                    style.id = styleId;
                    style.textContent = 'html,body,#__next,#tunio-screen-player-root{background:transparent!important;}';
                    (document.head || document.documentElement).appendChild(style);
                  }
                  if (document.documentElement) {
                    document.documentElement.style.background = 'transparent';
                  }
                  if (document.body) {
                    document.body.style.background = 'transparent';
                  }
                } else {
                  if (style && style.parentNode) {
                    style.parentNode.removeChild(style);
                  }
                  if (forceBlack) {
                    if (!blackoutStyle) {
                      blackoutStyle = document.createElement('style');
                      blackoutStyle.id = blackoutStyleId;
                      blackoutStyle.textContent = 'html,body,#__next,#tunio-screen-player-root{background:#000!important;}';
                      (document.head || document.documentElement).appendChild(blackoutStyle);
                    }
                    if (document.documentElement) {
                      document.documentElement.style.background = '#000';
                    }
                    if (document.body) {
                      document.body.style.background = '#000';
                    }
                  } else {
                    if (blackoutStyle && blackoutStyle.parentNode) {
                      blackoutStyle.parentNode.removeChild(blackoutStyle);
                    }
                    if (document.documentElement) {
                      document.documentElement.style.removeProperty('background');
                    }
                    if (document.body) {
                      document.body.style.removeProperty('background');
                    }
                  }
                }

                return JSON.stringify({
                  hasVideoLayer: Boolean(hasVideoLayer),
                  nativeMode: Boolean(nativeMode),
                  shouldBeTransparent: shouldBeTransparent,
                  forceBlack: forceBlack
                });
              } catch (e) {}
            })();
            """.trimIndent(),
        ) { result ->
            Log.d(TAG, "nativeVideoTransparency=$result")
        }
    }

    private var syncVideoPositionMs: Long? = null
    private var syncVideoReceivedAtMs = 0L
    private var syncVideoDurationMs = 0L
    // The program's clip after the one on screen (the same one when it loops).
    private var syncNextSource: String? = null
    // The program moved on to a clip that is not on disk yet while another one
    // shows: that one stays (its last frame) until this one is cached, rather
    // than dropping to the page's bare background for the download.
    private var syncAwaitingSource: String? = null
    // Sources seen on disk, so the per-message check of the next clip does not
    // query the cache (its lock is shared with the writers) four times a second.
    private val syncCachedSources = HashSet<String>()
    // Ahead of the program: paused on the frame until the program catches up.
    // A seek back costs an appliance's decoder more than the wait.
    private var syncHolding = false
    private val syncHoldReleaseRunnable = Runnable { releaseSyncHold() }
    // Correction at ±3% speed starts past SYNC_SOFT_DRIFT_MS and stops under
    // SYNC_SOFT_EXIT_MS: no flapping (and codec rate changes) at one threshold.
    private var syncSoftCorrecting = false
    // An appliance's decoder takes hundreds of ms to land a seek (seconds far
    // from a keyframe). Aimed at where the program is when it is asked, every
    // seek lands behind it, past the hard-seek threshold, and the next one
    // follows. Seeks aim ahead by what the previous ones took; landing ahead
    // is waited out with a pause.
    private var syncSeekRequestedAtMs = 0L
    private var syncSeekMeasured = false
    private var syncSeekLatencyMs = 0L
    private var handoverStartedAtMs = 0L
    // The program's next clip queued behind the playing one, for ExoPlayer to
    // start it gaplessly from its first frame when the file ends.
    private var syncQueuedNextSource: String? = null
    private var syncQueuedNextMediaId: String? = null
    private var syncClipStartedAtMs = 0L
    // The clip the program is on, as the last message said.
    private var syncProgramSource: String? = null
    // The clip a gapless start left: the program may still be on it for its
    // last moments, which is no reason to go back to it.
    private var syncLeftSource: String? = null
    private var syncCorrectionPosted = false
    private val syncCorrectionRunnable = Runnable {
        syncCorrectionPosted = false
        correctSyncVideo()
    }

    private fun syncProgramPositionMs(): Long? {
        val position = syncVideoPositionMs ?: return null
        return position + SystemClock.elapsedRealtime() - syncVideoReceivedAtMs
    }

    // Catalog durations are whole seconds; the encoded clip can end earlier.
    private fun syncClipEndMs(): Long {
        val decoded = player?.duration?.takeIf { it != C.TIME_UNSET && it > 0L } ?: syncVideoDurationMs
        return (minOf(syncVideoDurationMs, decoded) - 50L).coerceAtLeast(0L)
    }

    private fun syncTargetPositionMs(): Long {
        val program = syncProgramPositionMs() ?: return 0L
        return program.coerceIn(0L, syncClipEndMs())
    }

    private fun releaseSyncHold() {
        playbackGuardHandler.removeCallbacks(syncHoldReleaseRunnable)
        if (!syncHolding) return
        syncHolding = false
        player?.play()
    }

    // A pipeline (re)start, handover or cut: a seek in flight is not the
    // decoder's measure any more, and nothing is paused for the program.
    private fun resetSyncSeek() {
        syncSeekRequestedAtMs = 0L
        syncHolding = false
        syncSoftCorrecting = false
        playbackGuardHandler.removeCallbacks(syncHoldReleaseRunnable)
    }

    private fun syncSeekTo(instance: ExoPlayer) {
        val program = syncProgramPositionMs() ?: return
        val state = instance.playbackState
        syncSeekMeasured = state == Player.STATE_READY || state == Player.STATE_ENDED
        syncSeekRequestedAtMs = SystemClock.elapsedRealtime()
        syncHolding = false
        playbackGuardHandler.removeCallbacks(syncHoldReleaseRunnable)
        val leadMs = (syncSeekLatencyMs * 5 / 4 + SYNC_SEEK_LEAD_MARGIN_MS).coerceAtMost(SYNC_SEEK_LATENCY_MAX_MS)
        instance.seekTo((program + leadMs).coerceIn(0L, syncClipEndMs()))
        // A seek back is not a stall: without this the guard sees no progress
        // until the clip passes its old position and recovers a healthy player.
        markPlaybackProgressIfAdvanced(forceRefresh = true)
    }

    private fun onSyncSeekSettled() {
        if (syncSeekRequestedAtMs <= 0L) return
        val tookMs = SystemClock.elapsedRealtime() - syncSeekRequestedAtMs
        syncSeekRequestedAtMs = 0L
        // Only a seek of a clip already playing measures the decoder.
        if (!syncSeekMeasured || tookMs > SYNC_SEEK_STALE_MS) return
        syncSeekLatencyMs = (if (syncSeekLatencyMs == 0L) tookMs else (syncSeekLatencyMs * 3 + tookMs) / 4)
            .coerceAtMost(SYNC_SEEK_LATENCY_MAX_MS)
    }

    // Where a clip that just showed goes: in sync to the group's position
    // (only when out of step and no seek is landing yet: an appliance shows
    // every seek), else its start.
    private fun realignRevealedClip(instance: ExoPlayer): Boolean {
        if (syncVideoPositionMs == null) {
            instance.seekTo(0)
            return true
        }
        if (syncSeekRequestedAtMs != 0L) return false
        val program = syncProgramPositionMs() ?: return false
        if (kotlin.math.abs(program - instance.currentPosition) > SYNC_HARD_SEEK_DRIFT_MS) {
            syncSeekTo(instance)
            return true
        }
        return false
    }

    // After the messages already queued: a burst of them, delivered at once
    // after the UI thread stalled, corrects once and to the newest position,
    // not with a seek back to a stale one and another forward.
    private fun scheduleSyncCorrection() {
        if (syncCorrectionPosted) return
        syncCorrectionPosted = true
        playbackGuardHandler.post(syncCorrectionRunnable)
    }

    private fun correctSyncVideo() {
        if (syncVideoPositionMs == null || waitingForFirstFrame) return
        // onRenderedFirstFrame may never come on an appliance: past the grace a
        // handed-over clip is corrected like any other.
        if (handoverAwaitingFirstFrame && SystemClock.elapsedRealtime() - handoverStartedAtMs < SYNC_HANDOVER_GRACE_MS) return
        val instance = player ?: return
        // The program is already on the queued clip, the file before it is
        // finishing: wait for the gapless start. The message's next clip is
        // the one after, and its position is the new clip's, not this one's.
        val queued = syncQueuedNextSource
        val waitingForQueued = queued != null && queued == syncProgramSource && queued != playlist.firstOrNull()
        val programOnLeftClip = syncProgramSource != null && syncProgramSource == syncLeftSource && syncProgramSource != playlist.firstOrNull()
        if (waitingForQueued || programOnLeftClip) {
            releaseSyncHold()
            instance.setPlaybackSpeed(1f)
            return
        }
        val looping = syncAwaitingSource == null && (syncNextSource == null || syncNextSource == playlist.firstOrNull())
        if (!looping) {
            // The next clip is another: queued behind this one when it is on
            // disk, so it starts on time from its first frame. Otherwise (or
            // while the one due still downloads) this one plays to its end and
            // holds its last frame for the program to switch, instead of
            // rolling into a pass of it the other screens never show.
            queueSyncNextOrTrim(instance)
        }
        if (syncAwaitingSource != null) {
            releaseSyncHold()
            return
        }
        val state = instance.playbackState
        if (state != Player.STATE_READY && state != Player.STATE_ENDED) return
        val program = syncProgramPositionMs() ?: return
        val clipEnd = syncClipEndMs()
        // Past the decoded end the group is still on this clip: let it reach
        // its end (or the loop's next pass) and hold until the program wraps
        // or moves on.
        if (program >= clipEnd) {
            releaseSyncHold()
            return
        }
        // Ended a little early: the frame holds. Back inside the clip (the
        // clock was recalibrated, the same clip came again): seek, from ENDED too.
        if (state == Player.STATE_ENDED && !looping && program >= clipEnd - SYNC_HARD_SEEK_DRIFT_MS) return
        val settling = SystemClock.elapsedRealtime() - syncClipStartedAtMs < SYNC_START_SETTLE_MS
        val hardDriftMs = if (settling) SYNC_START_HARD_DRIFT_MS else SYNC_HARD_SEEK_DRIFT_MS
        var drift = program - instance.currentPosition
        // A loop's next pass starts when the file ends, the program's when its
        // catalog duration does: positions compare within the loop.
        val period = instance.duration
        if (looping && period != C.TIME_UNSET && period > 0L) {
            if (drift > period / 2) drift -= period else if (drift < -period / 2) drift += period
        }
        if (syncHolding) {
            if (drift >= -SYNC_SOFT_EXIT_MS) {
                releaseSyncHold()
            } else if (instance.playWhenReady) {
                // Resumed by someone else while it waits: it would run ahead.
                instance.pause()
            }
            return
        }
        val ahead = -drift
        val absDrift = kotlin.math.abs(drift)
        when {
            ahead > hardDriftMs && ahead <= SYNC_HOLD_MAX_MS && state == Player.STATE_READY -> {
                syncSoftCorrecting = false
                instance.setPlaybackSpeed(1f)
                instance.pause()
                syncHolding = true
                // Released on time, not at the next message (up to 250 ms late).
                playbackGuardHandler.removeCallbacks(syncHoldReleaseRunnable)
                playbackGuardHandler.postDelayed(syncHoldReleaseRunnable, ahead)
                return
            }
            absDrift > hardDriftMs -> {
                syncSoftCorrecting = false
                syncSeekTo(instance)
                instance.setPlaybackSpeed(1f)
            }
            else -> {
                syncSoftCorrecting = if (syncSoftCorrecting) absDrift > SYNC_SOFT_EXIT_MS else absDrift > SYNC_SOFT_DRIFT_MS
                instance.setPlaybackSpeed(if (!syncSoftCorrecting) 1f else if (drift > 0) 1.03f else 0.97f)
            }
        }
        if (state != Player.STATE_ENDED) instance.play()
    }

    private fun queueSyncNextOrTrim(instance: ExoPlayer) {
        val next = syncNextSource
        if (next == null || syncAwaitingSource != null || next == playlist.firstOrNull() || !isSyncSourceCached(next)) {
            syncQueuedNextSource = null
            syncQueuedNextMediaId = null
            trimQueueToCurrentItem()
            return
        }
        // A file shorter than its slot loops: the next clip is queued only for
        // the pass that ends when the program moves on.
        val program = syncProgramPositionMs()
        val fileDuration = instance.duration
        if (program != null && fileDuration != C.TIME_UNSET && fileDuration > 0L) {
            val programLeft = syncVideoDurationMs - program
            val fileLeft = fileDuration - instance.currentPosition
            if (programLeft > fileLeft + SYNC_QUEUED_NEXT_WAIT_MS) {
                if (syncQueuedNextSource != null) {
                    syncQueuedNextSource = null
                    syncQueuedNextMediaId = null
                    trimQueueToCurrentItem()
                }
                ensureQueueDepth()
                return
            }
        }
        val followIndex = instance.currentMediaItemIndex + 1
        val queuedId = syncQueuedNextMediaId
        if (
            syncQueuedNextSource == next &&
            queuedId != null &&
            instance.mediaItemCount == followIndex + 1 &&
            instance.getMediaItemAt(followIndex).mediaId == queuedId
        ) {
            return
        }
        trimQueueToCurrentItem()
        val mediaId = "sync-next-${mediaIdSerial++}"
        instance.addMediaItem(MediaItem.Builder().setUri(Uri.parse(next)).setMediaId(mediaId).build())
        syncQueuedNextSource = next
        syncQueuedNextMediaId = mediaId
        Log.d(TAG, "sync: next clip queued for a gapless start: $next")
    }

    // ExoPlayer moved on to the queued next clip by itself: that clip is the
    // playlist now, as if the program had handed it over, without a restart.
    private fun adoptQueuedSyncClip(mediaId: String?): Boolean {
        val source = syncQueuedNextSource ?: return false
        if (mediaId == null || mediaId != syncQueuedNextMediaId) return false
        syncQueuedNextSource = null
        syncQueuedNextMediaId = null
        syncLeftSource = playlist.firstOrNull()
        playlist = listOf(source)
        currentPlaylistKey = "${PlaybackMode.ORDERED.name}\u0000$source"
        currentPlaybackMode = PlaybackMode.ORDERED
        currentIndex = 0
        mediaIdToPlaylistIndex[mediaId] = 0
        playQueue.clear()
        resetSyncSeek()
        syncClipStartedAtMs = SystemClock.elapsedRealtime()
        scenePlaybackStartedAtMs = SystemClock.elapsedRealtime()
        Log.d(TAG, "sync: queued clip started gaplessly: $source")
        notifyNativeVideoReady(currentOwnerId)
        return true
    }

    private fun applyPlacementIfMoved(rect: JSONObject?) {
        val before = currentPlacement
        storePlacement(rect)
        if (currentPlacement != before) {
            applyStoredPlacement()
        }
    }

    private fun isSyncSourceCached(source: String): Boolean {
        if (source in syncCachedSources) return true
        // Still downloading: not on disk yet, and no need to ask the cache.
        if (syncClipSource == source && syncClipFuture?.isDone == false) return false
        val cached = hasCachedDataForSource(source)
        if (cached) syncCachedSources.add(source)
        return cached
    }

    private fun handleSyncVideo(json: JSONObject) {
        val source = json.optString("source")
        val ownerId = json.optString("ownerId")
        val duration = json.optLong("durationMs", 0L)
        if (source.isBlank() || ownerId.isBlank() || duration <= 0L) return
        syncVideoPositionMs = json.optLong("positionMs", 0L).coerceAtLeast(0L)
        syncVideoReceivedAtMs = SystemClock.elapsedRealtime()
        syncVideoDurationMs = duration
        syncNextSource = json.optString("nextSource").ifBlank { null }
        syncProgramSource = source
        cancelPendingClear()
        val instanceNow = player
        val queuedEndsSoon = instanceNow != null &&
            source == syncQueuedNextSource &&
            currentOwnerId == ownerId &&
            instanceNow.duration != C.TIME_UNSET &&
            instanceNow.duration - instanceNow.currentPosition <= SYNC_QUEUED_NEXT_WAIT_MS
        val programLeftMs = duration - (syncVideoPositionMs ?: 0L)
        val stillOnLeftClip = source == syncLeftSource &&
            currentOwnerId == ownerId &&
            programLeftMs <= SYNC_QUEUED_NEXT_WAIT_MS
        if (queuedEndsSoon || stillOnLeftClip) {
            scheduleSyncCorrection()
            return
        }
        if (currentOwnerId != ownerId || playlist != listOf(source)) {
            // Shown, not merely laid out: a clip still waiting for its first
            // frame is one the program has already left.
            val onScreen = currentOwnerId == ownerId &&
                playlist.isNotEmpty() &&
                !waitingForFirstFrame &&
                videoLayer.visibility == View.VISIBLE &&
                videoPlayerView.alpha == 1f &&
                (player?.mediaItemCount ?: 0) > 0
            if (onScreen && !isSyncSourceCached(source)) {
                if (syncAwaitingSource != source) {
                    Log.i(TAG, "sync: $source is not cached yet, the clip on screen holds")
                }
                syncAwaitingSource = source
                downloadSyncClip(source, dueNow = true)
                scheduleSyncCorrection()
                return
            }
            // Another block (scene) or nothing to hold: the regular path, whose
            // priority download must not meet ours on the same file.
            if (currentOwnerId != ownerId || syncClipSource == source) {
                cancelSyncClipDownload()
            }
            syncAwaitingSource = null
            resetSyncSeek()
            val request = JSONObject(json.toString())
                .put("playlist", org.json.JSONArray().put(source))
                .put("playbackMode", "ordered")
                .put("sceneDurationMs", 0L)
            handleSetPlaylist(request)
            syncPageTransparencyForNativeVideo(webView)
        } else {
            syncAwaitingSource = null
            applyPlacementIfMoved(json.optJSONObject("rect"))
        }
        // The next clip, ahead of time; not while the first clip of a scene
        // downloads at full speed, it goes first.
        val next = syncNextSource
        if (next != null && next != source && !awaitingFirstCachedClip && !isSyncSourceCached(next)) {
            downloadSyncClip(next, dueNow = false)
        }
        scheduleSyncCorrection()
    }

    // The sync's own downloads: the program's next clip ahead of time, or the
    // one due and not on disk while the clip before it holds. One at a time,
    // the newest need wins (a cancelled download keeps its cached spans). The
    // precache yields to it (one background download, as before), and its
    // factories block on a file another writer still holds instead of reading
    // past the cache and storing nothing.
    private fun downloadSyncClip(source: String, dueNow: Boolean) {
        val running = syncClipFuture?.isDone == false
        if (running && syncClipSource == source && (syncClipDueNow || !dueNow)) return
        if (!running && syncClipSource == source && SystemClock.elapsedRealtime() < syncClipRetryAtMs) return
        cancelSyncClipDownload()
        if (!awaitingFirstCachedClip) {
            cancelVideoPrefetch()
        }
        syncClipSource = source
        syncClipDueNow = dueNow
        val factory = if (dueNow) syncDueCacheDataSourceFactory else syncClipCacheDataSourceFactory
        syncClipFuture = syncClipExecutor.submit {
            val uri = Uri.parse(source)
            val writer = CacheWriter(
                factory.createDataSource(),
                DataSpec.Builder().setUri(uri).setKey(buildVideoCacheKey(uri)).build(),
                null,
                null,
            )
            syncClipWriter = writer
            try {
                writer.cache()
                if (hasCachedDataForSource(source)) {
                    Log.i(TAG, "sync clip cached (${if (dueNow) "due" else "next"}): $source")
                } else {
                    syncClipRetryAtMs = SystemClock.elapsedRealtime() + SYNC_CLIP_RETRY_MS
                    Log.w(TAG, "sync clip download ended without the file on disk: $source")
                    reportMediaError("clip_cache", source, "sync clip download ended without the file on disk")
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: InterruptedIOException) {
                // Cancelled for a newer need.
            } catch (error: Throwable) {
                syncClipRetryAtMs = SystemClock.elapsedRealtime() + SYNC_CLIP_RETRY_MS
                Log.d(TAG, "sync clip caching failed for $source: ${error.message}")
                if (!isCancellation(error)) {
                    reportMediaError("clip_cache", source, "sync: ${error.javaClass.simpleName}: ${error.message}")
                }
            } finally {
                if (syncClipWriter === writer) {
                    syncClipWriter = null
                }
            }
        }
    }

    private fun cancelSyncClipDownload() {
        try {
            syncClipWriter?.cancel()
        } catch (_: Throwable) {
            // no-op
        }
        syncClipFuture?.cancel(true)
        syncClipFuture = null
        syncClipSource = null
    }

    private fun handleNativeVideoMessage(payload: String) {
        // Posted before the WebView went away and run after onDestroy shut the
        // executors down: a submit there would crash the app, radio and all.
        if (isDestroyed) {
            return
        }
        val json = try {
            JSONObject(payload)
        } catch (_: Throwable) {
            return
        }

        when (json.optString("action")) {
            "syncVideo" -> { handleSyncVideo(json); return }
            "setPlaylist" -> {
                syncVideoPositionMs = null
                syncNextSource = null
                syncAwaitingSource = null
                syncCachedSources.clear()
                resetSyncSeek()
                cancelSyncClipDownload()
                player?.setPlaybackSpeed(1f)
                handleSetPlaylist(json)
            }
            "precache" -> handlePrecache(json)
            "clear" -> requestClearNativeVideo(json.optString("ownerId"))
            "setMarquee" -> marqueeOverlayController.setMarquee(json)
            "clearMarquee" -> marqueeOverlayController.clearMarquee(json.optString("ownerId"))
            else -> {
                // no-op (older/newer web bundles may send unknown actions,
                // e.g. the retired "sceneEnding" hint)
            }
        }

        // SPA can switch between web-rendered and native video layers without page reload.
        // Re-sync transparency on every bridge message so visual updates apply immediately.
        syncPageTransparencyForNativeVideo(webView)
    }

    // Owner-guarded and briefly deferred: a late "clear" from an unmounting
    // outgoing scene must not kill the playlist a newer scene already owns,
    // and the clear+setPlaylist pair of a video→video switch coalesces into a
    // pipeline handover instead of a teardown.
    private fun requestClearNativeVideo(ownerId: String?) {
        if (!ownerId.isNullOrEmpty() && currentOwnerId != null && ownerId != currentOwnerId) {
            Log.d(TAG, "clear ignored, owner mismatch: $ownerId != $currentOwnerId")
            return
        }
        cancelPendingClear()
        val runnable = Runnable {
            pendingClearRunnable = null
            clearNativeVideo()
        }
        pendingClearRunnable = runnable
        playbackGuardHandler.postDelayed(runnable, CLEAR_COALESCE_MS)
    }

    private fun cancelPendingClear() {
        pendingClearRunnable?.let { playbackGuardHandler.removeCallbacks(it) }
        pendingClearRunnable = null
    }

    private fun handleNativeImageCacheMessage(payload: String) {
        val json = try {
            JSONObject(payload)
        } catch (_: Throwable) {
            return
        }
        if (json.optString("action") != "setSources") {
            return
        }

        val sourceJson = json.optJSONArray("sources") ?: return
        val sources = buildList {
            for (index in 0 until sourceJson.length()) {
                val source = sourceJson.optString(index)
                if (source.isNotBlank() && isCacheableImageUri(Uri.parse(source))) {
                    add(source)
                }
            }
        }.distinct().take(IMAGE_PREFETCH_MAX_ITEMS)
        scheduleImagePrefetch(sources)
    }

    private fun scheduleImagePrefetch(sources: List<String>) {
        cancelImagePrefetch()
        if (sources.isEmpty() || imageCacheMaxBytes <= 0L) {
            return
        }

        val token = ++imagePrefetchToken
        imagePrefetchFuture = imagePrefetchExecutor.submit {
            setBackgroundPrefetchPriority()
            for (source in sources) {
                if (Thread.currentThread().isInterrupted || token != imagePrefetchToken) {
                    return@submit
                }
                val wasCached = imageCacheFileForSource(source).isFile
                try {
                    mediaPrefetchPermit.acquire()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@submit
                }
                val cachedFile = try {
                    if (token != imagePrefetchToken) {
                        return@submit
                    }
                    getOrDownloadCachedImage(source, isPrefetch = true)
                } finally {
                    mediaPrefetchPermit.release()
                }
                if (!wasCached && cachedFile != null) {
                    try {
                        Thread.sleep(IMAGE_PREFETCH_DELAY_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@submit
                    }
                }
            }
        }
    }

    private fun cancelImagePrefetch() {
        imagePrefetchToken += 1
        activeImagePrefetchConnection?.disconnect()
        activeImagePrefetchConnection = null
        imagePrefetchFuture?.cancel(true)
        imagePrefetchFuture = null
    }

    private fun interceptCachedImageRequest(uri: Uri?): WebResourceResponse? {
        val imageUri = uri ?: return null
        if (!isCacheableImageUri(imageUri)) {
            return null
        }
        val startedAtMs = SystemClock.elapsedRealtime()
        val cacheFileBeforeRequest = imageCacheFileForSource(imageUri.toString())
        val wasCached = cacheFileBeforeRequest.isFile && hasWebpSignature(cacheFileBeforeRequest)
        val cacheFile = getOrDownloadCachedImage(imageUri.toString()) ?: return null
        Log.d(
            TAG,
            "Image request cache=${if (wasCached) "hit" else "miss"} " +
                "duration=${SystemClock.elapsedRealtime() - startedAtMs}ms " +
                "bytes=${cacheFile.length()} path=${imageUri.path}",
        )
        return try {
            WebResourceResponse("image/webp", null, FileInputStream(cacheFile))
        } catch (error: Throwable) {
            Log.d(TAG, "Cached image open failed for $uri: ${error.message}")
            null
        }
    }

    private fun isCacheableImageUri(uri: Uri?): Boolean {
        if (uri == null || !uri.scheme.equals("https", ignoreCase = true)) {
            return false
        }
        // Any Tunio CDN: the API serves each account from its own one.
        val host = uri.host.orEmpty().lowercase()
        if (host != "tunio.ai" && !host.endsWith(".tunio.ai")) {
            return false
        }
        val path = uri.path.orEmpty()
        return path.startsWith("/screens_media/") && path.endsWith(".webp", ignoreCase = true)
    }

    private fun getOrDownloadCachedImage(source: String, isPrefetch: Boolean = false): File? {
        val uri = Uri.parse(source)
        if (!isCacheableImageUri(uri)) {
            return null
        }

        val cacheKey = hashImageCacheKey(source)
        val cacheFile = imageCacheFileForSource(source)
        readCompleteCachedImage(cacheFile)?.let { return it }
        if (imageCacheMaxBytes <= 0L) {
            return null
        }

        val lock = imageCacheLocks.getOrPut(cacheKey) { Any() }
        return synchronized(lock) {
            readCompleteCachedImage(cacheFile) ?: downloadImageToCache(source, cacheFile, isPrefetch)
        }
    }

    private fun readCompleteCachedImage(cacheFile: File): File? {
        if (!cacheFile.isFile || !hasWebpSignature(cacheFile)) {
            cacheFile.delete()
            return null
        }
        cacheFile.setLastModified(System.currentTimeMillis())
        return cacheFile
    }

    private fun downloadImageToCache(source: String, cacheFile: File, isPrefetch: Boolean): File? {
        val tempFile = File(imageCacheDir, "${cacheFile.name}.tmp")
        val maxCacheableBytes = minOf(IMAGE_CACHE_MAX_ITEM_BYTES, imageCacheMaxBytes)
        var connection: HttpURLConnection? = null
        try {
            if (Thread.currentThread().isInterrupted) {
                return null
            }
            connection = (URL(source).openConnection() as HttpURLConnection).apply {
                connectTimeout = IMAGE_DOWNLOAD_CONNECT_TIMEOUT_MS
                readTimeout = IMAGE_DOWNLOAD_READ_TIMEOUT_MS
                instanceFollowRedirects = true
                requestMethod = "GET"
                useCaches = false
            }
            if (isPrefetch) {
                activeImagePrefetchConnection = connection
            }
            connection.connect()
            if (connection.responseCode !in 200..299) {
                return null
            }
            val contentType = connection.contentType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
            val supportedContentType = contentType == "image/webp" ||
                contentType == "image/x-webp" ||
                contentType == "application/octet-stream"
            if (!supportedContentType) {
                Log.d(TAG, "Image cache rejected content type for $source: $contentType")
                return null
            }
            val declaredLength = connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            if (declaredLength > maxCacheableBytes) {
                Log.d(TAG, "Image cache item too large: $source ($declaredLength bytes)")
                return null
            }

            var writtenBytes = 0L
            val transferStartedAtMs = SystemClock.elapsedRealtime()
            BufferedInputStream(connection.inputStream).use { input ->
                BufferedOutputStream(tempFile.outputStream()).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) {
                            throw InterruptedException("Image prefetch interrupted")
                        }
                        val readBytes = input.read(buffer)
                        if (readBytes < 0) {
                            break
                        }
                        writtenBytes += readBytes
                        if (writtenBytes > maxCacheableBytes) {
                            throw IllegalStateException("Image exceeds cache item limit")
                        }
                        output.write(buffer, 0, readBytes)
                        if (isPrefetch) {
                            throttleBackgroundTransfer(
                                writtenBytes,
                                transferStartedAtMs,
                                IMAGE_PREFETCH_MAX_BYTES_PER_SECOND,
                            )
                        }
                    }
                }
            }
            if (writtenBytes <= 0L || (declaredLength >= 0L && writtenBytes != declaredLength)) {
                return null
            }
            if (!hasWebpSignature(tempFile)) {
                Log.d(TAG, "Image cache rejected invalid WebP body: $source")
                return null
            }
            if (!tempFile.renameTo(cacheFile)) {
                return null
            }
            cacheFile.setLastModified(System.currentTimeMillis())
            trimImageCache(cacheFile)
            return cacheFile
        } catch (error: Throwable) {
            Log.d(TAG, "Image cache download failed for $source: ${error.message}")
            return null
        } finally {
            if (activeImagePrefetchConnection === connection) {
                activeImagePrefetchConnection = null
            }
            connection?.disconnect()
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    private fun hasWebpSignature(file: File): Boolean {
        if (!file.isFile || file.length() < 12L) {
            return false
        }
        return try {
            val header = ByteArray(12)
            FileInputStream(file).use { input ->
                var offset = 0
                while (offset < header.size) {
                    val readBytes = input.read(header, offset, header.size - offset)
                    if (readBytes < 0) {
                        return false
                    }
                    offset += readBytes
                }
            }
            header[0] == 'R'.code.toByte() &&
                header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() &&
                header[3] == 'F'.code.toByte() &&
                header[8] == 'W'.code.toByte() &&
                header[9] == 'E'.code.toByte() &&
                header[10] == 'B'.code.toByte() &&
                header[11] == 'P'.code.toByte()
        } catch (_: Throwable) {
            false
        }
    }

    private fun trimImageCache(protectedFile: File? = null) {
        try {
            val files = imageCacheDir.listFiles()
                ?.filter { it.isFile && it.extension.equals("webp", ignoreCase = true) }
                ?.sortedBy { it.lastModified() }
                .orEmpty()
            var totalBytes = files.sumOf { it.length() }
            for (file in files) {
                if (totalBytes <= imageCacheMaxBytes) {
                    break
                }
                if (file == protectedFile) {
                    continue
                }
                val fileBytes = file.length()
                if (file.delete()) {
                    totalBytes -= fileBytes
                }
            }
        } catch (error: Throwable) {
            Log.d(TAG, "Image cache trim failed: ${error.message}")
        }
    }

    private fun hashImageCacheKey(source: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    private fun imageCacheFileForSource(source: String): File {
        return File(imageCacheDir, "${hashImageCacheKey(source)}.webp")
    }

    // ---- Offline copy of the screen page ----
    //
    // The WebView runs with LOAD_NO_CACHE, so without this a page opened while
    // the network is down -- a point that boots before its router does, or one
    // that reopens its screen while playing from the cache -- gets the
    // browser's error page, cached video and all. Network first: every
    // successful load refreshes the copy on disk, and when the network fails
    // the copy is served instead. Covers the document, its scripts and styles
    // (same host) and the screen JSON the page fetches; live-only traffic (the
    // SSE stream) is left alone.

    private sealed class PageFetch {
        class Fresh(val response: WebResourceResponse) : PageFetch()

        /** The server answered and said no; the page should see that. */
        object Rejected : PageFetch()

        /** No usable answer: offline, timed out, or the backend mid-deploy. */
        object Unavailable : PageFetch()
    }

    private fun interceptPageRequest(request: WebResourceRequest): WebResourceResponse? {
        val uri = request.url ?: return null
        if (!isPageCacheableRequest(request, uri)) {
            return null
        }
        val url = uri.toString()
        val key = hashImageCacheKey(url)
        val lock = pageCacheLocks.getOrPut(key) { Any() }
        return synchronized(lock) {
            when (val fetched = fetchPageResource(url, request.requestHeaders, key)) {
                is PageFetch.Fresh -> fetched.response
                PageFetch.Rejected -> null
                PageFetch.Unavailable -> readCachedPageResource(key, url)
            }
        }
    }

    private fun isPageCacheableRequest(request: WebResourceRequest, uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            return false
        }
        val headers = request.requestHeaders.orEmpty()
        if (headers.keys.any { it.equals("Range", ignoreCase = true) }) {
            return false
        }
        val accept = headers.entries.firstOrNull { it.key.equals("Accept", ignoreCase = true) }?.value
        if (accept != null && accept.contains("text/event-stream")) {
            return false
        }
        if (request.isForMainFrame) {
            return true
        }
        val path = uri.path.orEmpty()
        if (path.contains("/public/v1/screens/")) {
            // The SSE stream is live by definition and never ends.
            return !path.endsWith("/events")
        }
        val host = pageHost ?: return false
        return uri.host.equals(host, ignoreCase = true)
    }

    private fun fetchPageResource(
        url: String,
        requestHeaders: Map<String, String>?,
        key: String,
    ): PageFetch {
        val tempFile = File(pageCacheDir, "$key.tmp")
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = PAGE_FETCH_CONNECT_TIMEOUT_MS
                readTimeout = PAGE_FETCH_READ_TIMEOUT_MS
                instanceFollowRedirects = true
                requestMethod = "GET"
                useCaches = false
            }
            requestHeaders?.forEach { (name, value) ->
                // Conditional headers would turn a hit into a 304 there is
                // nothing to store from; the encoding is negotiated -- and
                // decoded -- by HttpURLConnection itself.
                when (name.lowercase()) {
                    "if-none-match", "if-modified-since", "accept-encoding", "connection", "host" -> Unit
                    else -> connection.setRequestProperty(name, value)
                }
            }
            CookieManager.getInstance().getCookie(url)?.let { cookie ->
                connection.setRequestProperty("Cookie", cookie)
            }

            val status = connection.responseCode
            if (status !in 200..299) {
                Log.d(TAG, "Page fetch $status for $url")
                return if (status >= 500) PageFetch.Unavailable else PageFetch.Rejected
            }
            val contentType = connection.contentType.orEmpty()
            val mimeType = contentType.substringBefore(';').trim().ifEmpty { "application/octet-stream" }
            val encoding = Regex("charset=([^;\\s]+)", RegexOption.IGNORE_CASE)
                .find(contentType)?.groupValues?.get(1)?.trim('"')
            val headers = LinkedHashMap<String, String>()
            connection.headerFields.forEach { (name, values) ->
                if (name == null || values.isNullOrEmpty()) return@forEach
                when (name.lowercase()) {
                    // The body is stored decoded and re-served from a file.
                    "content-encoding", "content-length", "transfer-encoding", "connection", "keep-alive" -> return@forEach
                    "set-cookie" -> {
                        values.forEach { CookieManager.getInstance().setCookie(url, it) }
                        return@forEach
                    }
                }
                headers[name] = values.joinToString(", ")
            }

            var written = 0L
            BufferedInputStream(connection.inputStream).use { input ->
                BufferedOutputStream(tempFile.outputStream()).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) {
                            break
                        }
                        written += read
                        if (written > PAGE_CACHE_MAX_ITEM_BYTES) {
                            throw IllegalStateException("Page resource exceeds cache item limit")
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }

            val bodyFile = File(pageCacheDir, "$key.body")
            val metaFile = File(pageCacheDir, "$key.meta")
            val reason = connection.responseMessage?.takeIf { it.isNotBlank() } ?: "OK"
            val meta = JSONObject().apply {
                put("url", url)
                put("status", status)
                put("reason", reason)
                put("mimeType", mimeType)
                put("encoding", encoding ?: JSONObject.NULL)
                put("headers", JSONObject(headers as Map<*, *>))
            }
            if (!tempFile.renameTo(bodyFile)) {
                throw IllegalStateException("Could not place page resource in cache")
            }
            metaFile.writeText(meta.toString())
            val now = System.currentTimeMillis()
            bodyFile.setLastModified(now)
            metaFile.setLastModified(now)
            return PageFetch.Fresh(
                WebResourceResponse(mimeType, encoding, status, reason, headers, FileInputStream(bodyFile)),
            )
        } catch (error: Throwable) {
            Log.d(TAG, "Page fetch failed for $url: ${error.message}")
            return PageFetch.Unavailable
        } finally {
            connection?.disconnect()
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    private fun readCachedPageResource(key: String, url: String): WebResourceResponse? {
        val bodyFile = File(pageCacheDir, "$key.body")
        val metaFile = File(pageCacheDir, "$key.meta")
        if (!bodyFile.isFile || !metaFile.isFile) {
            Log.d(TAG, "Page cache miss while offline: $url")
            return null
        }
        return try {
            val meta = JSONObject(metaFile.readText())
            val headers = LinkedHashMap<String, String>()
            meta.optJSONObject("headers")?.let { stored ->
                stored.keys().forEach { name -> headers[name] = stored.optString(name) }
            }
            headers["X-Tunio-Offline-Copy"] = "1"
            val encoding = if (meta.isNull("encoding")) null else meta.optString("encoding").ifEmpty { null }
            val now = System.currentTimeMillis()
            bodyFile.setLastModified(now)
            metaFile.setLastModified(now)
            Log.i(TAG, "Page cache serving the offline copy: $url")
            WebResourceResponse(
                meta.optString("mimeType").ifEmpty { "application/octet-stream" },
                encoding,
                200,
                "OK",
                headers,
                FileInputStream(bodyFile),
            )
        } catch (error: Throwable) {
            Log.d(TAG, "Page cache entry unreadable for $url: ${error.message}")
            null
        }
    }

    private fun prunePageCache() {
        val cutoff = System.currentTimeMillis() - PAGE_CACHE_MAX_AGE_MS
        pageCacheDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            if (file.name.endsWith(".tmp") || file.lastModified() < cutoff) {
                file.delete()
            }
        }
    }

    private fun setBackgroundPrefetchPriority() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        } catch (_: Throwable) {
            // Prefetch remains safe on its dedicated executor if priority adjustment is unavailable.
        }
    }

    private fun handleSetPlaylist(json: JSONObject) {
        val ownerId = json.optString("ownerId")
        if (ownerId.isEmpty()) {
            return
        }

        val listJson = json.optJSONArray("playlist") ?: return
        val nextPlaylist = mutableListOf<String>()
        for (i in 0 until listJson.length()) {
            val item = listJson.optString(i)
            if (item.isNotBlank()) {
                nextPlaylist.add(item)
            }
        }
        if (nextPlaylist.isEmpty()) {
            clearNativeVideo()
            return
        }

        cancelPendingClear()
        val nextPlaybackMode = if (json.optString("playbackMode") == "ordered") {
            PlaybackMode.ORDERED
        } else {
            PlaybackMode.RANDOM
        }
        val nextPlaylistKey = "${nextPlaybackMode.name}\u0000${nextPlaylist.joinToString("\u0001")}"
        val samePlaylist = ownerId == currentOwnerId &&
            nextPlaylistKey == currentPlaylistKey &&
            playlist.isNotEmpty() &&
            (player?.mediaItemCount ?: 0) > 0

        // Keep scene transitions enabled; low-performance mode should reduce
        // heavy visual effects (blur/backdrop) but not remove transitions.
        currentDimAlpha = json.optDouble("dimAlpha", 0.0).toFloat().coerceIn(0f, 1f)
        currentSceneDurationMs = json.optLong("sceneDurationMs", 0L).coerceAtLeast(0L)
        storePlacement(json.optJSONObject("rect"))
        if (samePlaylist) {
            Log.d(TAG, "setPlaylist skipped restart (same owner/playlist), owner=$ownerId")
            applyStoredPlacement()
            if (!waitingForFirstFrame) {
                // While the first frame is still pending, readiness is reported
                // by the reveal path.
                notifyNativeVideoReady(ownerId)
            }
            return
        }

        // A live pipeline (video→video scene switch) is handed over to the new
        // playlist instead of being torn down — same mechanism as clip changes
        // inside one scene, so there is no black gap.
        val canHandover = !waitingForFirstFrame &&
            videoLayer.visibility == View.VISIBLE &&
            videoPlayerView.alpha == 1f &&
            (player?.mediaItemCount ?: 0) > 0

        currentOwnerId = ownerId
        playlist = nextPlaylist
        currentPlaylistKey = nextPlaylistKey
        currentPlaybackMode = nextPlaybackMode
        // Anchored again when the new playlist actually shows (reveal/handover).
        scenePlaybackStartedAtMs = 0L

        // Cache-only playback: never stream to the screen. If nothing from
        // this playlist is on disk yet, keep the page rendering the scene
        // opaquely, download the first clip with priority and start playback
        // the moment it lands.
        val hasCachedClip = playlist.any { hasCachedDataForSource(it) }
        Log.d(
            TAG,
            "setPlaylist owner=$ownerId tracks=${nextPlaylist.size} mode=$nextPlaybackMode " +
                "handover=$canHandover cached=$hasCachedClip",
        )
        if (!hasCachedClip) {
            awaitingFirstCachedClip = true
            enterAwaitingCachedState()
            // Random playlists start from a random clip — otherwise every
            // cold start would show the same (newest) clip of the category.
            startPriorityClipDownload(
                if (currentPlaybackMode == PlaybackMode.RANDOM) playlist.random() else playlist.first(),
            )
            return
        }

        awaitingFirstCachedClip = false
        applyStoredPlacement()
        refillQueue(avoidCurrent = false)
        if (canHandover) {
            handoverToNewPlaylist()
        } else {
            beginQuietFirstFrameWait()
            startPlaybackPipeline()
        }
        scheduleVideoPrefetch(playlist)
    }

    // No cached clip to show: hide the native layer entirely and let the page
    // render the scene with its normal background — no transparent hole, no
    // black shutter — while the priority download fills the cache.
    private fun enterAwaitingCachedState() {
        firstFrameWaitToken += 1
        resetSyncSeek()
        waitingForFirstFrame = false
        pendingRevealAfterTransform = false
        suppressWaitingBlackout = false
        transitionOverlayView.animate().cancel()
        transitionOverlayView.alpha = 0f
        videoPlayerView.alpha = 0f
        videoLayer.visibility = View.GONE
        webView.setBackgroundColor(Color.TRANSPARENT)
        player?.stop()
        syncPageTransparencyForNativeVideo(webView)
    }

    // Downloads one clip at full speed (unlike the throttled background
    // prefetch — this one gates the scene's video) and starts playback once
    // it is fully cached. Retries while the playlist stays current.
    private fun startPriorityClipDownload(source: String) {
        val playlistKeySnapshot = currentPlaylistKey
        cancelVideoPrefetch()
        val token = ++prefetchToken
        Log.i(TAG, "priority caching first clip: $source")
        prefetchFuture = prefetchExecutor.submit {
            var success = false
            var writer: CacheWriter? = null
            try {
                val uri = Uri.parse(source)
                val dataSpec = DataSpec.Builder()
                    .setUri(uri)
                    .setKey(buildVideoCacheKey(uri))
                    .build()
                val cacheWriter = CacheWriter(
                    playbackCacheDataSourceFactory.createDataSource(),
                    dataSpec,
                    null,
                    null,
                )
                writer = cacheWriter
                activeCacheWriter = cacheWriter
                cacheWriter.cache()
                success = true
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@submit
            } catch (error: Throwable) {
                Log.d(TAG, "Priority clip caching failed for $source: ${error.message}")
                if (!isCancellation(error)) {
                    reportMediaError("clip_cache", source, "priority: ${error.javaClass.simpleName}: ${error.message}")
                }
            } finally {
                if (activeCacheWriter === writer) {
                    activeCacheWriter = null
                }
            }
            if (token != prefetchToken) {
                return@submit
            }
            runOnUiThread {
                if (token != prefetchToken || !awaitingFirstCachedClip || currentPlaylistKey != playlistKeySnapshot) {
                    return@runOnUiThread
                }
                if (success && hasCachedDataForSource(source)) {
                    startPlaybackFromCache()
                } else {
                    playbackGuardHandler.postDelayed(
                        {
                            if (awaitingFirstCachedClip && currentPlaylistKey == playlistKeySnapshot) {
                                startPriorityClipDownload(source)
                            }
                        },
                        PRIORITY_CLIP_RETRY_MS,
                    )
                }
            }
        }
    }

    private fun startPlaybackFromCache() {
        Log.i(TAG, "first clip cached, starting playback")
        awaitingFirstCachedClip = false
        applyStoredPlacement()
        refillQueue(avoidCurrent = false)
        beginQuietFirstFrameWait()
        startPlaybackPipeline()
        scheduleVideoPrefetch(playlist)
    }

    // The page announces the clips the UPCOMING scene will need. Make sure a
    // couple of them are fully cached before the switch, so cache-only
    // playback has something to show immediately. Deliberately never downloads
    // the whole list — category playlists can hold hundreds of clips; the rest
    // trickle in via the regular background prefetch across rotations.
    private fun handlePrecache(json: JSONObject) {
        // The sync's download (next or due clip) goes first: one background
        // download at a time, and never two writers on one file.
        if (syncClipFuture?.isDone == false || syncAwaitingSource != null) {
            return
        }
        if (awaitingFirstCachedClip) {
            // The full-speed first-clip download owns the link right now.
            return
        }
        val listJson = json.optJSONArray("sources") ?: return
        val sources = buildList {
            for (i in 0 until minOf(listJson.length(), PRECACHE_MAX_SOURCES)) {
                val item = listJson.optString(i)
                if (item.isNotBlank()) {
                    add(item)
                }
            }
        }.distinct()
        if (sources.isEmpty()) {
            return
        }

        val ordered = json.optString("playbackMode") == "ordered"
        val requestKey = "${if (ordered) "O" else "R"} ${sources.joinToString("")}"
        if (requestKey == lastPrecacheKey && prefetchFuture?.isDone == false) {
            // Same announcement re-sent while the previous run is still going.
            return
        }

        val cachedCount = sources.count { hasCachedDataForSource(it) }
        val need = PRECACHE_CLIPS_PER_SCENE - cachedCount
        if (need <= 0) {
            return
        }
        val candidates = (if (ordered) sources else sources.shuffled())
            .filter { !hasCachedDataForSource(it) }
            .take(need)
        if (candidates.isEmpty()) {
            return
        }

        Log.i(TAG, "precache: announced=${sources.size} cached=$cachedCount downloading=${candidates.size}")
        lastPrecacheKey = requestKey
        cancelVideoPrefetch()
        val token = ++prefetchToken
        val resumePlaylist = playlist
        prefetchFuture = prefetchExecutor.submit {
            setBackgroundPrefetchPriority()
            for (source in candidates) {
                if (Thread.currentThread().isInterrupted || token != prefetchToken) {
                    return@submit
                }
                try {
                    mediaPrefetchPermit.acquire()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@submit
                }
                try {
                    if (token != prefetchToken) {
                        return@submit
                    }
                    var writer: CacheWriter? = null
                    try {
                        val uri = Uri.parse(source)
                        val dataSpec = DataSpec.Builder()
                            .setUri(uri)
                            .setKey(buildVideoCacheKey(uri))
                            .build()
                        val cacheWriter = CacheWriter(
                            precacheCacheDataSourceFactory.createDataSource(),
                            dataSpec,
                            null,
                            null,
                        )
                        writer = cacheWriter
                        activeCacheWriter = cacheWriter
                        cacheWriter.cache()
                        Log.i(TAG, "precache done: $source")
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@submit
                    } catch (error: Throwable) {
                        Log.d(TAG, "precache failed for $source: ${error.message}")
                    } finally {
                        if (activeCacheWriter === writer) {
                            activeCacheWriter = null
                        }
                    }
                } finally {
                    mediaPrefetchPermit.release()
                }
            }
            // Precache preempted the current scene's trickle — resume it.
            if (token == prefetchToken && resumePlaylist.isNotEmpty()) {
                runOnUiThread {
                    if (token == prefetchToken && playlist == resumePlaylist) {
                        scheduleVideoPrefetch(playlist)
                    }
                }
            }
        }
    }

    // Video→video scene switch without tearing the pipeline down: trim the old
    // queue after the playing item, queue the new scene's first clip and cut to
    // it. The codec and surface stay alive, so the old clip's last frame holds
    // on screen until the new clip's first frame renders — no black gap.
    private fun handoverToNewPlaylist() {
        val instance = player
        val firstIndex = nextIndex()
        val mediaItem = if (firstIndex in playlist.indices) createMediaItemForIndex(firstIndex) else null
        if (instance == null || mediaItem == null) {
            beginQuietFirstFrameWait()
            startPlaybackPipeline()
            return
        }

        val playingItemIndex = instance.currentMediaItemIndex
        val itemCount = instance.mediaItemCount
        if (itemCount > playingItemIndex + 1) {
            for (i in playingItemIndex + 1 until itemCount) {
                mediaIdToPlaylistIndex.remove(instance.getMediaItemAt(i).mediaId)
            }
            instance.removeMediaItems(playingItemIndex + 1, itemCount)
        }
        // The still-playing item's id maps into the REPLACED playlist — drop it
        // so onMediaItemTransition can't resolve it against the new one.
        instance.currentMediaItem?.mediaId?.let(mediaIdToPlaylistIndex::remove)

        currentIndex = firstIndex
        instance.addMediaItem(mediaItem)
        resetSyncSeek()
        instance.seekToNextMediaItem()
        instance.playWhenReady = true
        instance.play()
        handoverAwaitingFirstFrame = true
        handoverStartedAtMs = SystemClock.elapsedRealtime()
        syncClipStartedAtMs = handoverStartedAtMs
        syncLeftSource = null
        syncQueuedNextSource = null
        syncQueuedNextMediaId = null
        scenePlaybackStartedAtMs = SystemClock.elapsedRealtime()
        markPlaybackProgressIfAdvanced(forceRefresh = true)
    }

    private fun clearNativeVideo() {
        syncVideoPositionMs = null
        syncNextSource = null
        syncQueuedNextSource = null
        syncQueuedNextMediaId = null
        syncAwaitingSource = null
        syncCachedSources.clear()
        resetSyncSeek()
        cancelSyncClipDownload()
        player?.setPlaybackSpeed(1f)
        Log.d(TAG, "clearNativeVideo")
        cancelPendingClear()
        cancelVideoPrefetch()
        stopPlaybackGuard()
        playlist = emptyList()
        playQueue.clear()
        mediaIdToPlaylistIndex.clear()
        mediaIdSerial = 0
        currentIndex = -1
        currentOwnerId = null
        currentPlaylistKey = ""
        currentPlaybackMode = PlaybackMode.RANDOM
        currentPlacement = null
        firstFrameWaitToken += 1
        waitingForFirstFrame = false
        pendingRevealAfterTransform = false
        suppressWaitingBlackout = false
        awaitingFirstCachedClip = false
        handoverAwaitingFirstFrame = false
        firstFrameWaitStartedAtMs = 0L
        currentSceneDurationMs = 0L
        scenePlaybackStartedAtMs = 0L
        transitionOverlayView.animate().cancel()
        transitionOverlayView.alpha = 0f
        videoPlayerView.alpha = 0f
        dimOverlayView.alpha = 0f
        videoLayer.visibility = View.GONE
        resetPlaybackGuardState()
        player?.stop()
        player?.clearMediaItems()
        // Nothing is playing anymore — flush any bad-cache evictions now.
        processPendingCacheEvictions()
    }

    private fun scheduleVideoPrefetch(playlistSnapshot: List<String>) {
        // In sync the playlist is the one clip on screen: the sync fetches the
        // program's next clips itself, and this would only cancel the precache.
        if (syncVideoPositionMs != null) {
            return
        }
        // Playback itself writes the active clip to cache. Excluding it here
        // avoids a second concurrent HTTP request for the same video.
        val activeSource = playlistSnapshot.getOrNull(currentIndex)
        val targets = playlistSnapshot
            .asSequence()
            .filter { it.isNotBlank() }
            .filter { it != activeSource }
            .distinct()
            .toList()
            // The backend returns categories newest-first. Downloading in that
            // order made the cache — and therefore the cache-only rotation — a
            // deterministic "top of the list" sample. Shuffling the download
            // order makes the cache a RANDOM sample of the category, so the
            // rotation reproduces the web player's random mechanics.
            .let { if (currentPlaybackMode == PlaybackMode.RANDOM) it.shuffled() else it }
            .take(VIDEO_PREFETCH_MAX_ITEMS)

        cancelVideoPrefetch()
        if (targets.isEmpty() || videoCacheMaxBytes <= 0L) {
            return
        }

        val token = ++prefetchToken
        prefetchFuture = prefetchExecutor.submit {
            setBackgroundPrefetchPriority()
            for (source in targets) {
                if (Thread.currentThread().isInterrupted || token != prefetchToken) {
                    return@submit
                }
                // Let LRU evict older scenes while this pass makes the active scene recent.
                // Stopping based on total cache size would leave new scenes network-only.
                try {
                    mediaPrefetchPermit.acquire()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@submit
                }
                try {
                    if (token != prefetchToken) {
                        return@submit
                    }
                    prefetchVideoToCache(source, token)
                } finally {
                    mediaPrefetchPermit.release()
                }
            }
        }
    }

    private fun cancelVideoPrefetch() {
        prefetchToken += 1
        try {
            activeCacheWriter?.cancel()
        } catch (_: Throwable) {
            // no-op
        }
        prefetchFuture?.cancel(true)
        prefetchFuture = null
    }

    private fun prefetchVideoToCache(source: String, token: Int) {
        var writer: CacheWriter? = null
        try {
            if (token != prefetchToken) {
                return
            }
            val uri = Uri.parse(source)
            // No length set -> DataSpec defaults to the whole resource, so the clip is
            // cached in full and can play end-to-end offline.
            val dataSpec = DataSpec.Builder()
                .setUri(uri)
                .setKey(buildVideoCacheKey(uri))
                .build()
            val cacheWriter = CacheWriter(
                prefetchCacheDataSourceFactory.createDataSource(),
                dataSpec,
                null,
                null,
            )
            writer = cacheWriter
            activeCacheWriter = cacheWriter
            cacheWriter.cache()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Throwable) {
            Log.d(TAG, "Video prefetch skipped for $source: ${error.message}")
            if (!isCancellation(error)) {
                    reportMediaError("clip_cache", source, "prefetch: ${error.javaClass.simpleName}: ${error.message}")
                }
        } finally {
            if (activeCacheWriter === writer) {
                activeCacheWriter = null
            }
        }
    }

    private fun tryPlayCachedFallback(): Boolean {
        val instance = player ?: return false
        if (playlist.isEmpty()) {
            return false
        }
        val currentMediaId = instance.currentMediaItem?.mediaId.orEmpty()
        if (currentMediaId.startsWith("fallback-")) {
            return false
        }

        val candidateSources = if (currentPlaybackMode == PlaybackMode.ORDERED && currentIndex >= 0) {
            (1..playlist.size).map { offset -> playlist[(currentIndex + offset) % playlist.size] }
        } else {
            playlist.shuffled()
        }
        val currentSource = playlist.getOrNull(currentIndex)
        val fallbackSource = candidateSources
            .asSequence()
            .filter { it.isNotBlank() && it != currentSource }
            .filter { hasCachedDataForSource(it) }
            .firstOrNull()
            ?: return false
        val fallbackIndex = playlist.indexOf(fallbackSource)
        val mediaItem = createFallbackMediaItem(fallbackSource, fallbackIndex)
        Log.w(TAG, "Using cached fallback clip: $fallbackSource")
        instance.stop()
        instance.clearMediaItems()
        instance.addMediaItem(mediaItem)
        instance.prepare()
        instance.playWhenReady = true
        instance.play()
        return true
    }

    private fun hasCachedDataForSource(source: String): Boolean {
        val key = buildVideoCacheKey(Uri.parse(source))
        if (key == "video:unknown") {
            return false
        }
        return try {
            val contentLength = ContentMetadata.getContentLength(
                videoCache.getContentMetadata(key),
            )
            contentLength > 0L && videoCache.isCached(key, 0L, contentLength)
        } catch (_: Throwable) {
            false
        }
    }

    private fun createFallbackMediaItem(source: String, playlistIndex: Int): MediaItem {
        val mediaId = "fallback-${mediaIdSerial++}"
        if (playlistIndex >= 0) {
            mediaIdToPlaylistIndex[mediaId] = playlistIndex
        }
        return MediaItem.Builder()
            .setUri(Uri.parse(source))
            .setMediaId(mediaId)
            .build()
    }

    private fun refillQueue(avoidCurrent: Boolean) {
        playQueue.clear()
        if (playlist.isEmpty()) {
            return
        }

        // Cache-only playback: the rotation only ever includes fully cached
        // clips. The background prefetch keeps caching the rest; they join
        // automatically on the next refill.
        val indices = playlist.indices.filter { hasCachedDataForSource(playlist[it]) }.toMutableList()
        if (indices.isEmpty()) {
            return
        }
        if (currentPlaybackMode == PlaybackMode.ORDERED) {
            if (avoidCurrent && currentIndex >= 0 && indices.size > 1) {
                // Rotate so the queue starts at the first cached index after
                // the current one, wrapping around.
                val startPos = indices.indexOfFirst { it > currentIndex }.let { if (it < 0) 0 else it }
                val rotated = ArrayList<Int>(indices.size)
                rotated.addAll(indices.subList(startPos, indices.size))
                rotated.addAll(indices.subList(0, startPos))
                indices.clear()
                indices.addAll(rotated)
            }
        } else {
            indices.shuffle()
            if (avoidCurrent && currentIndex >= 0 && indices.size > 1 && indices[0] == currentIndex) {
                val swapAt = indices.indexOfFirst { it != currentIndex }
                if (swapAt > 0) {
                    val first = indices[0]
                    indices[0] = indices[swapAt]
                    indices[swapAt] = first
                }
            }
        }
        playQueue.addAll(indices)
    }

    private fun nextIndex(): Int {
        if (playlist.isEmpty()) {
            return -1
        }
        if (playQueue.isEmpty()) {
            refillQueue(avoidCurrent = true)
        }
        return if (playQueue.isEmpty()) -1 else playQueue.removeAt(0)
    }

    private fun createMediaItemForIndex(index: Int): MediaItem? {
        val source = playlist.getOrNull(index) ?: return null
        val mediaId = "tunio-${mediaIdSerial++}-$index"
        mediaIdToPlaylistIndex[mediaId] = index
        return MediaItem.Builder()
            .setUri(Uri.parse(source))
            .setMediaId(mediaId)
            .build()
    }

    private fun addNextMediaItem(): Boolean {
        val index = nextIndex()
        if (index < 0 || index >= playlist.size) {
            return false
        }
        val mediaItem = createMediaItemForIndex(index) ?: return false
        player?.addMediaItem(mediaItem)
        return true
    }

    private fun startPlaybackPipeline() {
        if (playlist.isEmpty()) {
            return
        }

        handoverAwaitingFirstFrame = false
        resetSyncSeek()
        resetPlaybackGuardState()
        startPlaybackGuard()

        player?.apply {
            stop()
            clearMediaItems()
        }
        mediaIdToPlaylistIndex.clear()
        mediaIdSerial = 0
        transitionOverlayView.animate().cancel()
        transitionOverlayView.alpha = 0f

        val firstIndex = nextIndex()
        if (firstIndex < 0 || firstIndex >= playlist.size) {
            return
        }
        currentIndex = firstIndex

        val firstMediaItem = createMediaItemForIndex(firstIndex) ?: return
        player?.apply {
            addMediaItem(firstMediaItem)
            addNextMediaItem()
            prepare()
            playWhenReady = true
            play()
        }
    }

    // Quiet first-frame wait: while the pipeline prepares, the page keeps
    // rendering the scene opaquely (no forced black — by the time setPlaylist
    // arrives the page is already showing the new scene); the video reveals
    // on its first rendered frame.
    private fun beginQuietFirstFrameWait() {
        firstFrameWaitToken += 1
        waitingForFirstFrame = true
        pendingRevealAfterTransform = false
        suppressWaitingBlackout = true
        firstFrameWaitStartedAtMs = SystemClock.elapsedRealtime()
        transitionOverlayView.animate().cancel()
        transitionOverlayView.alpha = 0f
        videoPlayerView.alpha = 0f
        webView.setBackgroundColor(Color.TRANSPARENT)
        syncPageTransparencyForNativeVideo(webView)
    }

    private fun scheduleFirstFrameReadyFallback() {
        val token = firstFrameWaitToken
        val ownerId = currentOwnerId
        playbackGuardHandler.postDelayed(
            {
                if (
                    !waitingForFirstFrame ||
                    token != firstFrameWaitToken ||
                    ownerId != currentOwnerId ||
                    player?.playbackState != Player.STATE_READY
                ) {
                    return@postDelayed
                }

                // This fallback is only for decoders that never emit
                // onRenderedFirstFrame; realign hidden playback to zero and
                // reveal the layer.
                player?.pause()
                player?.let(::realignRevealedClip)
                player?.playWhenReady = true
                player?.play()
                pendingRevealAfterTransform = true
                maybeRevealVideoAfterFirstFrame()
            },
            FIRST_FRAME_READY_FALLBACK_MS,
        )
    }

    private fun maybeRevealVideoAfterFirstFrame() {
        if (!waitingForFirstFrame || !pendingRevealAfterTransform) {
            return
        }
        if (!applyVideoCenterCropTransform()) {
            return
        }
        // The playback clock ticks even while the decoder renders late (video-
        // only streams use the standalone clock), so on slow SoCs the clip can
        // be seconds in by the time its first frame appears. It is snapped
        // back while still hidden and shown on the frame after that seek: a
        // seek after the reveal froze the first frame for a second or two on
        // Amlogic boxes. Only once per wait — a decoder that drifts again is
        // shown as it is.
        val instance = player
        if (
            instance != null &&
            revealRealignToken != firstFrameWaitToken &&
            (syncVideoPositionMs != null || instance.currentPosition > REVEAL_REALIGN_THRESHOLD_MS)
        ) {
            revealRealignToken = firstFrameWaitToken
            val drifted = instance.currentPosition
            if (realignRevealedClip(instance)) {
                Log.d(TAG, "reveal realign: clip drifted to ${drifted}ms while hidden, realigned before showing")
                pendingRevealAfterTransform = false
                scheduleFirstFrameReadyFallback()
                return
            }
        }
        waitingForFirstFrame = false
        pendingRevealAfterTransform = false
        suppressWaitingBlackout = false
        syncClipStartedAtMs = SystemClock.elapsedRealtime()
        transitionOverlayView.animate().cancel()
        transitionOverlayView.alpha = 0f
        videoPlayerView.alpha = 1f
        webView.setBackgroundColor(Color.TRANSPARENT)
        if (scenePlaybackStartedAtMs <= 0L) {
            scenePlaybackStartedAtMs = SystemClock.elapsedRealtime()
        }
        syncPageTransparencyForNativeVideo(webView)
        notifyNativeVideoReady(currentOwnerId)
    }

    // Cache self-heal: evict clips that repeatedly rebuffered mid-play — but
    // never while one is the playing item (removing spans under an active
    // reader would force it onto the network). Evicted clips drop out of the
    // cache-only rotation and get re-downloaded cleanly by precache/trickle.
    private fun processPendingCacheEvictions() {
        if (pendingCacheEvictions.isEmpty()) {
            return
        }
        val instance = player
        val currentSource = instance?.currentMediaItem?.localConfiguration?.uri?.toString()
        val iterator = pendingCacheEvictions.iterator()
        while (iterator.hasNext()) {
            val source = iterator.next()
            if (source == currentSource) {
                continue
            }
            try {
                videoCache.removeResource(buildVideoCacheKey(Uri.parse(source)))
                Log.w(TAG, "evicted repeatedly-rebuffering clip from cache: $source")
            } catch (error: Throwable) {
                Log.d(TAG, "cache eviction failed for $source: ${error.message}")
            }
            midClipRebufferCounts.remove(source)
            iterator.remove()
            // The now-evicted clip may still sit in the player queue as an
            // upcoming item — playing it would stream from the network.
            if (instance != null) {
                var i = instance.mediaItemCount - 1
                while (i > instance.currentMediaItemIndex) {
                    val itemSource = instance.getMediaItemAt(i).localConfiguration?.uri?.toString()
                    if (itemSource == source) {
                        mediaIdToPlaylistIndex.remove(instance.getMediaItemAt(i).mediaId)
                        instance.removeMediaItems(i, i + 1)
                    }
                    i -= 1
                }
            }
        }
    }

    // True inside the final stretch of the scene: the switch is imminent, so
    // clips should end naturally and freeze instead of starting a fresh pass.
    private fun isInSceneEndWindow(): Boolean {
        if (currentSceneDurationMs <= 0L || scenePlaybackStartedAtMs <= 0L) {
            return false
        }
        val elapsedMs = SystemClock.elapsedRealtime() - scenePlaybackStartedAtMs
        return elapsedMs >= currentSceneDurationMs - SCENE_END_HOLD_WINDOW_MS
    }

    // The queue keeps a follow-up item for gapless playback; near the scene
    // end that follow-up must go away so the playing clip can actually END
    // (and hold its last frame) instead of rolling into the next pass.
    private fun trimQueueToCurrentItem() {
        val instance = player ?: return
        val currentItemIndex = instance.currentMediaItemIndex
        val itemCount = instance.mediaItemCount
        if (itemCount <= currentItemIndex + 1) {
            return
        }
        for (i in currentItemIndex + 1 until itemCount) {
            mediaIdToPlaylistIndex.remove(instance.getMediaItemAt(i).mediaId)
        }
        instance.removeMediaItems(currentItemIndex + 1, itemCount)
    }

    private fun ensureQueueDepth() {
        if (playlist.isEmpty() || isInSceneEndWindow()) {
            return
        }
        // Keep a following item queued even for a one-clip playlist. Media3 can
        // then loop gaplessly instead of reaching ENDED and releasing the codec
        // on every second pass.
        val targetQueueDepth = 2
        while ((player?.mediaItemCount ?: 0) < targetQueueDepth) {
            if (!addNextMediaItem()) {
                break
            }
        }
    }

    private fun dropPlayedItems() {
        val instance = player ?: return
        val removeCount = instance.currentMediaItemIndex
        if (removeCount <= 0) {
            return
        }

        for (i in 0 until removeCount) {
            val mediaId = instance.getMediaItemAt(i).mediaId
            mediaIdToPlaylistIndex.remove(mediaId)
        }
        instance.removeMediaItems(0, removeCount)
    }

    private fun hardCutToNext() {
        if (playlist.isEmpty()) {
            return
        }
        val instance = player
        val queuedNextIndex = instance
            ?.takeIf { it.currentMediaItemIndex + 1 < it.mediaItemCount }
            ?.getMediaItemAt(instance.currentMediaItemIndex + 1)
            ?.mediaId
            ?.let(mediaIdToPlaylistIndex::get)
        val index = queuedNextIndex ?: nextIndex()
        if (index < 0 || index >= playlist.size) {
            return
        }

        transitionOverlayView.animate().cancel()
        transitionOverlayView.alpha = 0f
        mediaIdToPlaylistIndex.clear()
        mediaIdSerial = 0
        currentIndex = index
        resetSyncSeek()

        val mediaItem = createMediaItemForIndex(index) ?: return
        player?.apply {
            stop()
            clearMediaItems()
            addMediaItem(mediaItem)
            addNextMediaItem()
            prepare()
            playWhenReady = true
            play()
        }
    }

    private fun startPlaybackGuard() {
        if (playbackGuardRunnable != null) {
            return
        }

        playbackGuardRunnable = object : Runnable {
            override fun run() {
                runPlaybackGuardCycle()
                playbackGuardHandler.postDelayed(this, PLAYBACK_GUARD_CHECK_INTERVAL_MS)
            }
        }.also { runnable ->
            playbackGuardHandler.postDelayed(runnable, PLAYBACK_GUARD_CHECK_INTERVAL_MS)
        }
    }

    private fun stopPlaybackGuard() {
        playbackGuardRunnable?.let { playbackGuardHandler.removeCallbacks(it) }
        playbackGuardRunnable = null
    }

    private fun resetPlaybackGuardState() {
        lastObservedPlaybackPositionMs = -1L
        lastPlaybackProgressRealtimeMs = 0L
        lastRecoveryAttemptRealtimeMs = 0L
    }

    private fun markPlaybackProgressIfAdvanced(forceRefresh: Boolean = false) {
        val instance = player ?: return
        val now = SystemClock.elapsedRealtime()
        val currentPosition = instance.currentPosition.coerceAtLeast(0L)
        val hasAdvanced = lastObservedPlaybackPositionMs < 0L ||
            currentPosition >= (lastObservedPlaybackPositionMs + PLAYBACK_PROGRESS_EPSILON_MS)

        if (forceRefresh || hasAdvanced) {
            lastObservedPlaybackPositionMs = currentPosition
            lastPlaybackProgressRealtimeMs = now
        }
    }

    private fun runPlaybackGuardCycle() {
        correctSyncVideo()
        val instance = player ?: return
        if (playlist.isEmpty() || videoLayer.visibility != View.VISIBLE) {
            return
        }

        if (waitingForFirstFrame) {
            val waitedMs = SystemClock.elapsedRealtime() - firstFrameWaitStartedAtMs
            if (firstFrameWaitStartedAtMs > 0L && waitedMs >= FIRST_FRAME_STALL_TIMEOUT_MS) {
                Log.w(TAG, "PlaybackGuard: no first frame after ${waitedMs}ms, recovering")
                firstFrameWaitStartedAtMs = SystemClock.elapsedRealtime()
                if (!tryPlayCachedFallback()) {
                    hardCutToNext()
                }
            }
            return
        }

        if (isInSceneEndWindow()) {
            // Let the playing clip end naturally right before the switch.
            trimQueueToCurrentItem()
            if (instance.playbackState == Player.STATE_ENDED) {
                val elapsedMs = SystemClock.elapsedRealtime() - scenePlaybackStartedAtMs
                if (elapsedMs >= currentSceneDurationMs + SCENE_END_HOLD_MAX_MS) {
                    Log.w(TAG, "scene-end hold expired without a switch, resuming rotation")
                    scenePlaybackStartedAtMs = 0L
                    hardCutToNext()
                }
                return
            }
        }

        markPlaybackProgressIfAdvanced()

        val now = SystemClock.elapsedRealtime()
        val playbackState = instance.playbackState
        val stallDurationMs = if (lastPlaybackProgressRealtimeMs <= 0L) 0L else now - lastPlaybackProgressRealtimeMs

        if (!instance.playWhenReady && !syncHolding) {
            Log.w(TAG, "PlaybackGuard recovery: playWhenReady=false")
            instance.playWhenReady = true
            instance.play()
            markPlaybackProgressIfAdvanced(forceRefresh = true)
            return
        }

        if (playbackState == Player.STATE_IDLE) {
            recoverPlayback("state=IDLE")
            return
        }

        val potentiallyStalledState = playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING
        if (potentiallyStalledState && stallDurationMs >= PLAYBACK_GUARD_STALL_TIMEOUT_MS) {
            recoverPlayback("no progress for ${stallDurationMs}ms, state=$playbackState")
        }
    }

    private fun recoverPlayback(reason: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecoveryAttemptRealtimeMs < PLAYBACK_GUARD_RECOVERY_COOLDOWN_MS) {
            return
        }
        lastRecoveryAttemptRealtimeMs = now

        val instance = player ?: return
        Log.w(TAG, "PlaybackGuard recovery: $reason")

        if (instance.mediaItemCount == 0) {
            startPlaybackPipeline()
            return
        }

        when (instance.playbackState) {
            Player.STATE_ENDED -> {
                hardCutToNext()
                return
            }
            Player.STATE_IDLE -> {
                instance.prepare()
                instance.playWhenReady = true
                instance.play()
                markPlaybackProgressIfAdvanced(forceRefresh = true)
            }
            Player.STATE_READY,
            Player.STATE_BUFFERING,
            -> {
                // play() cannot heal a stuck decoder in READY/BUFFERING. Rebuild
                // the pipeline (or use another fully cached clip from this same
                // scene) so a frozen frame cannot persist forever.
                if (!tryPlayCachedFallback()) {
                    hardCutToNext()
                }
            }
            else -> Unit
        }
    }

    // Tells the SPA the current playlist rendered a frame — the player gates
    // scene switches on this event during prewarm.
    private fun notifyNativeVideoReady(ownerId: String?) {
        if (ownerId.isNullOrEmpty()) {
            return
        }
        val safeOwnerId = ownerId.replace("\\", "").replace("'", "").replace("\"", "")
        webView.evaluateJavascript(
            """
            (function() {
              try {
                var detail = { ownerId: '$safeOwnerId' };
                var event;
                try {
                  event = new CustomEvent('tunio-native-video-ready', { detail: detail });
                } catch (e) {
                  event = document.createEvent('CustomEvent');
                  event.initCustomEvent('tunio-native-video-ready', false, false, detail);
                }
                window.dispatchEvent(event);
              } catch (e) {}
            })();
            """.trimIndent(),
            null,
        )
    }

    // Stores the placement without touching the layer: while nothing is cached
    // the video layer must stay hidden, so showing it is a separate step
    // (applyStoredPlacement) taken only when playback actually starts.
    private fun storePlacement(rect: JSONObject?) {
        currentPlacement = VideoPlacement(
            x = rect?.optDouble("x", 0.0)?.toFloat() ?: 0f,
            y = rect?.optDouble("y", 0.0)?.toFloat() ?: 0f,
            width = rect?.optDouble("width", 100.0)?.toFloat() ?: 100f,
            height = rect?.optDouble("height", 100.0)?.toFloat() ?: 100f,
        )
    }

    private fun applyStoredPlacement() {
        val placement = currentPlacement ?: return
        applyPlacement(placement, currentDimAlpha)
    }

    private fun applyPlacement(placement: VideoPlacement, dimAlpha: Float) {
        rootLayout.post {
            val rootW = rootLayout.width.coerceAtLeast(1)
            val rootH = rootLayout.height.coerceAtLeast(1)
            if (isPlacementFullBleed(placement)) {
                // Full-bleed video needs no page geometry: lay the layer out
                // immediately. Waiting for the WebView JS roundtrip here used
                // to gate the first-frame reveal for seconds during scene
                // switches (the page's JS thread is saturated right then), so
                // the clip played hidden and appeared mid-clip.
                applyResolvedPlacement(placement, dimAlpha, null, rootW, rootH)
                return@post
            }
            resolveSceneViewportRect { viewport ->
                applyResolvedPlacement(placement, dimAlpha, viewport, rootW, rootH)
            }
        }
    }

    private fun applyResolvedPlacement(
        placement: VideoPlacement,
        dimAlpha: Float,
        viewport: RectF?,
        rootW: Int,
        rootH: Int,
    ) {
        val useViewport = viewport != null
        val containerLeft = if (useViewport) viewport!!.left else 0f
        val containerTop = if (useViewport) viewport!!.top else 0f
        val containerW = if (useViewport) viewport!!.width().coerceAtLeast(1f) else rootW.toFloat()
        val containerH = if (useViewport) viewport!!.height().coerceAtLeast(1f) else rootH.toFloat()

        val left = (containerLeft + (containerW * (placement.x / 100f))).roundToInt().coerceAtLeast(0)
        val top = (containerTop + (containerH * (placement.y / 100f))).roundToInt().coerceAtLeast(0)
        val w = (containerW * (placement.width / 100f)).roundToInt().coerceAtLeast(1)
        val h = (containerH * (placement.height / 100f)).roundToInt().coerceAtLeast(1)

        val params = if (isVideoOnStage()) {
            val (stageLeft, stageTop, stageW, stageH) = rootRectOnStage(left, top, w, h, rootW, rootH).toList()
            FrameLayout.LayoutParams(stageW, stageH).apply {
                leftMargin = stageLeft
                topMargin = stageTop
            }
        } else {
            FrameLayout.LayoutParams(w, h).apply {
                leftMargin = left
                topMargin = top
            }
        }

        videoLayer.layoutParams = params
        videoLayer.visibility = View.VISIBLE
        layoutRotatedVideo()
        if (applyVideoCenterCropTransform()) {
            maybeRevealVideoAfterFirstFrame()
        }
        dimOverlayView.alpha = dimAlpha.coerceIn(0f, 1f)
    }

    private fun isPlacementFullBleed(placement: VideoPlacement): Boolean {
        fun close(a: Float, b: Float): Boolean = kotlin.math.abs(a - b) <= 0.01f
        return close(placement.x, 0f) &&
            close(placement.y, 0f) &&
            close(placement.width, 100f) &&
            close(placement.height, 100f)
    }

    private fun resolveSceneViewportRect(onResolved: (RectF?) -> Unit) {
        val script = """
            (function() {
              try {
                var root = document.getElementById('tunio-screen-player-root');
                var viewport = document.getElementById('tunio-scene-viewport');
                if (!root || !viewport) return '';
                var rootRect = root.getBoundingClientRect();
                var viewportRect = viewport.getBoundingClientRect();
                var dpr = Number(window.devicePixelRatio || 1);
                if (!isFinite(dpr) || dpr <= 0) dpr = 1;
                return [
                  viewportRect.left - rootRect.left,
                  viewportRect.top - rootRect.top,
                  viewportRect.width,
                  viewportRect.height,
                  dpr
                ].join(',');
              } catch (e) {
                return '';
              }
            })();
        """.trimIndent()

        webView.evaluateJavascript(script) { rawResult ->
            val parsed = parseSceneViewportRect(rawResult)
            if (parsed != null) {
                cachedSceneViewportRect = parsed
                onResolved(parsed)
            } else {
                onResolved(cachedSceneViewportRect)
            }
        }
    }

    private fun parseSceneViewportRect(rawResult: String?): RectF? {
        val cleaned = rawResult?.trim().orEmpty()
        if (cleaned.isEmpty() || cleaned == "null" || cleaned == "\"\"") {
            return null
        }

        val unquoted = if (cleaned.length >= 2 && cleaned.first() == '"' && cleaned.last() == '"') {
            cleaned.substring(1, cleaned.length - 1)
        } else {
            cleaned
        }

        val normalized = unquoted
            .replace("\\\\", "\\")
            .replace("\\\"", "\"")
        val parts = normalized.split(',')
        if (parts.size < 4) {
            return null
        }

        val left = parts[0].toFloatOrNull() ?: return null
        val top = parts[1].toFloatOrNull() ?: return null
        val width = parts[2].toFloatOrNull() ?: return null
        val height = parts[3].toFloatOrNull() ?: return null
        val dpr = if (parts.size >= 5) {
            parts[4].toFloatOrNull()?.takeIf { it > 0f } ?: 1f
        } else {
            1f
        }
        if (width <= 0f || height <= 0f) {
            return null
        }

        val scaledLeft = left * dpr
        val scaledTop = top * dpr
        val scaledWidth = width * dpr
        val scaledHeight = height * dpr
        return RectF(scaledLeft, scaledTop, scaledLeft + scaledWidth, scaledTop + scaledHeight)
    }

    private fun applyVideoCenterCropTransform(): Boolean {
        val viewW = videoPlayerView.width
        val viewH = videoPlayerView.height

        if (viewW <= 0 || viewH <= 0) {
            return false
        }

        return true
    }

    private inner class NativeVideoJsBridge {
        @JavascriptInterface
        fun isAvailable(): Boolean = true

        @JavascriptInterface
        fun getSyncVersion(): Int = 2

        // The SPA probes this before offloading features to the native layer;
        // older APKs lack the method, so the web falls back to DOM rendering.
        @JavascriptInterface
        fun getCapabilities(): String = """{"nativeVideo":true,"nativeMarquee":true}"""

        @JavascriptInterface
        fun postMessage(payload: String?) {
            if (payload.isNullOrBlank()) {
                return
            }
            runOnUiThread {
                handleNativeVideoMessage(payload)
            }
        }
    }

    private inner class NativeImageCacheJsBridge {
        @JavascriptInterface
        fun postMessage(payload: String?) {
            if (payload.isNullOrBlank()) {
                return
            }
            handleNativeImageCacheMessage(payload)
        }
    }
}
