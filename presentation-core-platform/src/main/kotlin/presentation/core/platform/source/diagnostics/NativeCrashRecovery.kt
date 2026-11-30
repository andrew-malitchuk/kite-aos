package presentation.core.platform.source.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import org.koin.core.annotation.Single

/**
 * Brings the kiosk back after the previous process died from a **native** crash.
 *
 * [CrashRelaunchHandler] only sees Java/Kotlin exceptions. A native crash — a SIGSEGV in the GPU
 * driver called from the WebView's in-process GPU thread, in the WebView itself or in GeckoView —
 * kills the process without running any Java code, so no relaunch is scheduled and the panel shows
 * whatever task is behind the kiosk until somebody touches it.
 *
 * The process usually comes back on its own a few seconds later because the sticky foreground
 * services (MQTT, motion) are restarted by the system. On that start this class reads the exit
 * reason of the previous process via [ActivityManager.getHistoricalProcessExitReasons] (API 30+)
 * and, for a recent [ApplicationExitInfo.REASON_CRASH_NATIVE], schedules the same relaunch alarm
 * as the Java path — with the same user setting and the same rate limiter.
 *
 * @param context Application context.
 * @param store Report log, rate limiter and the marker of the last inspected exit.
 * @param relaunchHandler Owner of the relaunch alarm.
 * @see CrashRelaunchHandler
 */
@Single
public class NativeCrashRecovery(
    private val context: Context,
    private val store: CrashDiagnosticsStore,
    private val relaunchHandler: CrashRelaunchHandler,
) {

    /**
     * Inspects how the previous main process ended and schedules a relaunch after a native crash.
     *
     * Intended to be called once from `Application.onCreate` of the main process. Each exit is
     * handled at most once; exits older than [CrashDiagnosticsStore.CRASH_WINDOW_MS] are ignored, so
     * an old crash never reopens the kiosk later.
     */
    public fun checkPreviousExit() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            handleLastExit()
        } catch (e: Exception) {
            // Startup must never fail because of this check.
            Log.w(TAG, "Could not inspect the previous process exit", e)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun handleLastExit() {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val lastExit = activityManager
            .getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXIT_INFOS)
            .firstOrNull { it.processName == context.packageName }
            ?: return

        if (lastExit.timestamp <= store.lastHandledExitTimestamp) return
        store.lastHandledExitTimestamp = lastExit.timestamp

        if (lastExit.reason != ApplicationExitInfo.REASON_CRASH_NATIVE) return
        if (System.currentTimeMillis() - lastExit.timestamp > CrashDiagnosticsStore.CRASH_WINDOW_MS) {
            Log.i(TAG, "Native crash at ${lastExit.timestamp} is too old; not relaunching")
            return
        }

        val allowRelaunch = store.recordNativeCrashAndAllowRelaunch(lastExit.toString(), lastExit.timestamp)
        when {
            !store.isRelaunchEnabled -> Log.i(TAG, "Native crash detected; crash relaunch disabled by user")
            !allowRelaunch -> Log.w(TAG, "Native crash detected; rate limit reached, not relaunching")
            else -> {
                Log.i(TAG, "Native crash of the previous process detected; scheduling relaunch")
                relaunchHandler.scheduleRelaunch(onlyIfNotRunning = true)
            }
        }
    }

    private companion object {
        private const val TAG = "NativeCrashRecovery"

        /** Exit records to read; the main process is normally among the newest few. */
        private const val MAX_EXIT_INFOS = 10
    }
}
