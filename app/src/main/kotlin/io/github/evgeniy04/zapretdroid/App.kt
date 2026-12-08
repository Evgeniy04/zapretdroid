package io.github.evgeniy04.zapretdroid

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import io.github.evgeniy04.zapretdroid.core.Log

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Log.sink = { level, tag, msg -> AppLog.add(level, tag, msg) }
        Log.debug = false
        // Cool-downs and time-outs must keep counting while the device sleeps.
        io.github.evgeniy04.zapretdroid.core.net.Net.clock = { android.os.SystemClock.elapsedRealtime() }
        AppLog.debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val nm = getSystemService(NotificationManager::class.java)!!
        nm.createNotificationChannel(
            NotificationChannel(CH_STATUS, "Состояние обхода", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                description = "Постоянное уведомление о работе"
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERT, "Требуется действие", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Например, нужно подтвердить включение VPN"
            }
        )
        Controller.init(this)
    }

    companion object {
        const val CH_STATUS = "status"
        const val CH_ALERT = "alert"
    }
}
