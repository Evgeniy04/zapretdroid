package io.github.evgeniy04.zapretdroid.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.evgeniy04.zapretdroid.AppLog
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Prefs

/** Restores the bypass after reboot or app update if the user had it on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON", "com.htc.intent.action.QUICKBOOT_POWERON" -> {
                if (Prefs(context).enabled) {
                    AppLog.i("boot", "автозапуск")
                    if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) {
                        Controller.holdAfterBoot(fromSystem = intent.action == Intent.ACTION_BOOT_COMPLETED)
                    }
                    Controller.startGuard()
                }
            }
        }
    }
}
