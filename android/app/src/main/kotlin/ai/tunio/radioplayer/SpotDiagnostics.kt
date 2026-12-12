package ai.tunio.radioplayer

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.webkit.WebView
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Native half of Spot's diagnostics: a small rotating file log next to the
 * Dart one (files/logs/native.log), the uncaught-exception marker read on the
 * next start, device facts for the backend and a logcat capture for log
 * uploads. Everything here is best effort and never throws to the caller.
 */
object SpotDiagnostics {
    private const val TAG = "SpotDiagnostics"
    private const val LOG_DIR = "logs"
    private const val NATIVE_LOG = "native.log"
    private const val NATIVE_CRASH = "crash_native.txt"
    private const val MAX_NATIVE_LOG_BYTES = 1024L * 1024L
    private const val LOGCAT_LINES = 2000
    private const val LOGCAT_TIMEOUT_MS = 8000L

    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "spot-native-log").apply { isDaemon = true }
    }
    private val timestampFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var crashHandlerInstalled = false

    /** How this process was started, as seen by MainActivity's first intent. */
    @Volatile
    var launchSource: String? = null

    @Volatile
    private var webViewProbe: Map<String, Any?>? = null

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
        installCrashHandler()
    }

    fun d(tag: String, message: String) = write("DEBUG", tag, message, null)

    fun i(tag: String, message: String) = write("INFO", tag, message, null)

    fun w(tag: String, message: String, error: Throwable? = null) = write("WARNING", tag, message, error)

    fun e(tag: String, message: String, error: Throwable? = null) = write("ERROR", tag, message, error)

    private fun write(level: String, tag: String, message: String, error: Throwable?) {
        when (level) {
            "DEBUG" -> Log.d(tag, message, error)
            "INFO" -> Log.i(tag, message, error)
            "WARNING" -> Log.w(tag, message, error)
            else -> Log.e(tag, message, error)
        }
        val context = appContext ?: return
        val line = buildString {
            append(timestampFormat.format(Date()))
            append(' ')
            append(level.padEnd(7))
            append(" [")
            append(tag)
            append("] ")
            append(message)
            if (error != null) {
                append('\n')
                append(stackTraceOf(error))
            }
            append('\n')
        }
        try {
            writer.execute { appendToNativeLog(context, line) }
        } catch (_: Throwable) {
        }
    }

    private fun appendToNativeLog(context: Context, line: String) {
        try {
            val dir = logDir(context)
            val file = File(dir, NATIVE_LOG)
            if (file.length() > MAX_NATIVE_LOG_BYTES) {
                val previous = File(dir, "$NATIVE_LOG.1")
                previous.delete()
                file.renameTo(previous)
            }
            FileOutputStream(file, true).use { it.write(line.toByteArray(Charsets.UTF_8)) }
        } catch (_: Throwable) {
        }
    }

    fun logDir(context: Context): File {
        val dir = File(context.filesDir, LOG_DIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun stackTraceOf(error: Throwable): String {
        val out = StringWriter()
        error.printStackTrace(PrintWriter(out))
        return out.toString()
    }

    private fun installCrashHandler() {
        if (crashHandlerInstalled) return
        synchronized(this) {
            if (crashHandlerInstalled) return
            crashHandlerInstalled = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                try {
                    val context = appContext
                    if (context != null) {
                        val text = buildString {
                            append(timestampFormat.format(Date()))
                            append(" uncaught exception in thread \"")
                            append(thread.name)
                            append("\"\n")
                            append(stackTraceOf(error))
                        }
                        val file = File(logDir(context), NATIVE_CRASH)
                        // Synchronous on purpose: the process dies right after.
                        FileOutputStream(file, true).use { it.write(text.toByteArray(Charsets.UTF_8)) }
                        appendToNativeLog(context, "${timestampFormat.format(Date())} ERROR   [crash] $text")
                    }
                } catch (_: Throwable) {
                }
                previous?.uncaughtException(thread, error)
            }
        }
    }

    /**
     * Creating a WebView fails when the provider is missing or being updated;
     * a screen then can never open. Probed once per process, on the main
     * thread, after the UI has settled.
     */
    fun scheduleWebViewProbe(context: Context, delayMs: Long = 8000L) {
        if (webViewProbe != null) return
        val appCtx = context.applicationContext
        Handler(Looper.getMainLooper()).postDelayed({
            if (webViewProbe != null) return@postDelayed
            webViewProbe = try {
                val started = SystemClock.elapsedRealtime()
                val view = WebView(appCtx)
                val userAgent = try {
                    view.settings.userAgentString
                } catch (_: Throwable) {
                    null
                }
                view.destroy()
                mapOf(
                    "webview_can_create" to true,
                    "webview_create_ms" to (SystemClock.elapsedRealtime() - started),
                    "webview_user_agent" to userAgent,
                )
            } catch (error: Throwable) {
                w(TAG, "WebView cannot be created", error)
                mapOf(
                    "webview_can_create" to false,
                    "webview_error" to "${error.javaClass.simpleName}: ${error.message}",
                )
            }
        }, delayMs)
    }

    private fun packageVersion(pm: PackageManager, name: String): Map<String, Any?>? {
        return try {
            @Suppress("DEPRECATION")
            val info = pm.getPackageInfo(name, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            mapOf(
                "package" to name,
                "version" to info.versionName,
                "version_code" to code,
                "enabled" to (info.applicationInfo?.enabled ?: true),
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun webViewProvider(pm: PackageManager): Map<String, Any?>? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val info = WebView.getCurrentWebViewPackage()
                if (info != null) {
                    return packageVersion(pm, info.packageName) ?: mapOf(
                        "package" to info.packageName,
                        "version" to info.versionName,
                    )
                }
            } catch (_: Throwable) {
            }
        }
        for (candidate in listOf("com.google.android.webview", "com.android.webview", "com.android.chrome")) {
            val found = packageVersion(pm, candidate)
            if (found != null) return found + ("guessed" to true)
        }
        return null
    }

    /** Device facts for the hello frame and the device_info event. Off the main thread. */
    fun collectDeviceFacts(context: Context): Map<String, Any?> {
        val facts = linkedMapOf<String, Any?>()
        val pm = context.packageManager
        facts["os"] = "android"
        facts["os_version"] = Build.VERSION.RELEASE
        facts["sdk_int"] = Build.VERSION.SDK_INT
        facts["security_patch"] = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Build.VERSION.SECURITY_PATCH else null
        facts["manufacturer"] = Build.MANUFACTURER
        facts["brand"] = Build.BRAND
        facts["model"] = Build.MODEL
        facts["device"] = Build.DEVICE
        facts["product"] = Build.PRODUCT
        facts["board"] = Build.BOARD
        facts["hardware"] = Build.HARDWARE
        facts["abis"] = Build.SUPPORTED_ABIS?.toList()
        facts["build_id"] = Build.DISPLAY
        guard(facts, "webview") { webViewProvider(pm) }
        webViewProbe?.let { facts.putAll(it) }
        guard(facts, "chrome") { packageVersion(pm, "com.android.chrome") }
        guard(facts, "storage") {
            val stat = StatFs(context.filesDir.absolutePath)
            mapOf("free_bytes" to stat.availableBytes, "total_bytes" to stat.totalBytes)
        }
        guard(facts, "memory") {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            mapOf(
                "total_bytes" to info.totalMem,
                "available_bytes" to info.availMem,
                "low_memory" to info.lowMemory,
                "low_ram_device" to am.isLowRamDevice,
                "memory_class_mb" to am.memoryClass,
            )
        }
        guard(facts, "default_home") {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
            val homePackage = resolved?.activityInfo?.packageName
            mapOf("is_spot" to (homePackage == context.packageName), "package" to homePackage)
        }
        guard(facts, "boot_autostart") {
            val prefs = context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            val state = pm.getComponentEnabledSetting(ComponentName(context, BootReceiver::class.java))
            mapOf(
                "enabled_setting" to prefs.getBoolean("flutter.auto_start_enabled", true),
                "receiver_enabled" to (state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
                    state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER),
            )
        }
        guard(facts, "battery_optimization_ignored") {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                true
            } else {
                val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                power.isIgnoringBatteryOptimizations(context.packageName)
            }
        }
        guard(facts, "display") {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            val display = wm.defaultDisplay
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            val resolver = context.contentResolver
            mapOf(
                "width_px" to metrics.widthPixels,
                "height_px" to metrics.heightPixels,
                "density_dpi" to metrics.densityDpi,
                "density" to metrics.density,
                "rotation" to display.rotation * 90,
                "refresh_rate" to display.refreshRate,
                "auto_rotate" to (Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, -1)),
                "user_rotation" to (Settings.System.getInt(resolver, Settings.System.USER_ROTATION, -1) * 90),
            )
        }
        guard(facts, "overlay_permission") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(context) else true
        }
        return facts
    }

    /** Why and how this process started, plus how the previous ones ended. */
    fun startInfo(context: Context): Map<String, Any?> {
        val info = linkedMapOf<String, Any?>(
            "uptime_s" to SystemClock.elapsedRealtime() / 1000,
            "launch_source" to launchSource,
            "pid" to Process.myPid(),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            guard(info, "previous_exits") {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                am.getHistoricalProcessExitReasons(context.packageName, 0, 16)
                    .filter { it.processName == context.packageName }
                    .take(3)
                    .map { exit ->
                    mapOf(
                        "reason" to exitReasonName(exit.reason),
                        "description" to exit.description,
                        "status" to exit.status,
                        "importance" to exit.importance,
                        "process" to exit.processName,
                        "timestamp" to exit.timestamp,
                        "pss_kb" to exit.pss,
                    )
                }
            }
        }
        return info
    }

    private fun exitReasonName(reason: Int): String = when (reason) {
        1 -> "exit_self"
        2 -> "signaled"
        3 -> "low_memory"
        4 -> "crash"
        5 -> "crash_native"
        6 -> "anr"
        7 -> "initialization_failure"
        8 -> "permission_change"
        9 -> "excessive_resource_usage"
        10 -> "user_requested"
        11 -> "user_stopped"
        12 -> "dependency_died"
        13 -> "other"
        14 -> "freezer"
        15 -> "package_state_change"
        16 -> "package_updated"
        else -> "unknown_$reason"
    }

    /** The tail of this process's logcat. Runs a child process; off the main thread only. */
    fun captureLogcat(): String {
        return try {
            val process = ProcessBuilder(
                "logcat", "-d", "-v", "threadtime", "-t", LOGCAT_LINES.toString(),
                "--pid=${Process.myPid()}",
            ).redirectErrorStream(true).start()
            val output = StringBuilder()
            val reader = Thread {
                try {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { output.append(it).append('\n') }
                    }
                } catch (_: Throwable) {
                }
            }
            reader.start()
            reader.join(LOGCAT_TIMEOUT_MS)
            process.destroy()
            reader.join(1000)
            synchronized(output) { output.toString() }
        } catch (error: Throwable) {
            "logcat unavailable: ${error.javaClass.simpleName}: ${error.message}\n"
        }
    }

    private inline fun guard(target: MutableMap<String, Any?>, key: String, block: () -> Any?) {
        try {
            target[key] = block()
        } catch (error: Throwable) {
            target["${key}_error"] = "${error.javaClass.simpleName}: ${error.message}"
        }
    }
}
