package ai.tunio.radioplayer

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.flutter.plugin.common.MethodChannel

object VisualizerController {
    private const val TAG = "VisualizerController"

    var channel: MethodChannel? = null
    var currentActivity: VisualizerActivity? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lastEventAt = HashMap<String, Long>()

    fun open(host: Activity, url: String, lowPerformanceMode: Boolean, rotation: Int) {
        val intent = Intent(host, VisualizerActivity::class.java).apply {
            putExtra(VisualizerActivity.EXTRA_URL, url)
            putExtra(VisualizerActivity.EXTRA_LOW_PERFORMANCE_MODE, lowPerformanceMode)
            putExtra(VisualizerActivity.EXTRA_ROTATION, rotation)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        host.startActivity(intent)
    }

    fun update(script: String) {
        val activity = currentActivity
        if (activity == null) {
            Log.w(TAG, "Unable to send script, activity is null")
            return
        }
        activity.runOnUiThread {
            activity.runJavaScript(script)
        }
    }

    fun setRotation(degrees: Int) {
        val activity = currentActivity ?: return
        activity.runOnUiThread {
            activity.setScreenRotation(degrees)
        }
    }

    fun isOpen(): Boolean {
        val activity = currentActivity ?: return false
        return !activity.isFinishing && !activity.isDestroyed
    }

    fun close(cause: String?) {
        val activity = currentActivity ?: return
        activity.runOnUiThread {
            if (!activity.isFinishing) {
                activity.closeWithCause(cause ?: "other")
            }
        }
    }

    fun notifyReady() {
        channel?.invokeMethod("visualizerReady", null)
    }

    fun notifyClosed() {
        channel?.invokeMethod("visualizerClosed", null)
    }

    fun notifyError(message: String) {
        channel?.invokeMethod("visualizerError", message)
    }

    /**
     * A screen lifecycle event for Spot's diagnostics. [throttleKey] keeps a
     * noisy source (a failing clip every few seconds) to one event per
     * [throttleMs]; the Dart side throttles again per reason.
     */
    fun notifyEvent(
        reason: String,
        extra: Map<String, Any?> = emptyMap(),
        throttleKey: String? = null,
        throttleMs: Long = 0L,
    ) {
        if (throttleKey != null && throttleMs > 0) {
            val now = SystemClock.elapsedRealtime()
            synchronized(lastEventAt) {
                val last = lastEventAt[throttleKey]
                if (last != null && now - last < throttleMs) return
                lastEventAt[throttleKey] = now
            }
        }
        SpotDiagnostics.i(TAG, "screen event $reason $extra")
        val payload = HashMap<String, Any?>(extra)
        payload["reason"] = reason
        val send = Runnable {
            try {
                channel?.invokeMethod("visualizerEvent", payload)
            } catch (error: Throwable) {
                Log.w(TAG, "visualizerEvent $reason not delivered: ${error.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) send.run() else mainHandler.post(send)
    }
}
