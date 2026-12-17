package com.fundacionjd10.jd10cam

import android.app.ActivityOptions
import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * Relaunches the app ~1.5 s after an uncaught Java/Kotlin exception so the stream comes back
 * under the same NDI name. Starting an activity from the background requires the
 * "Display over other apps" permission, which the app asks for once (see MainActivity).
 */
class Jd10CamApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            Log.e("JD10Cam", "Crash, scheduling restart", error)
            try {
                scheduleRestart()
            } catch (t: Throwable) {
                Log.e("JD10Cam", "Could not schedule restart", t)
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun scheduleRestart() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val options = if (Build.VERSION.SDK_INT >= 34) {
            ActivityOptions.makeBasic()
                .setPendingIntentCreatorBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                ).toBundle()
        } else null
        val pi = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT, options
        )
        getSystemService(AlarmManager::class.java)
            .set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 1500, pi)
    }
}
