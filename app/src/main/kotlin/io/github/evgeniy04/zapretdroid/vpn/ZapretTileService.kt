package io.github.evgeniy04.zapretdroid.vpn

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.ui.MainActivity

/** Quick Settings tile: one-tap on/off. */
class ZapretTileService : TileService() {
    private val listener: () -> Unit = { refresh() }

    override fun onStartListening() {
        Controller.addListener(listener)
        refresh()
    }

    override fun onStopListening() {
        Controller.removeListener(listener)
    }

    override fun onClick() {
        if (Controller.prefs.enabled && Controller.state != Controller.State.REVOKED) {
            Controller.disable("выключено плиткой")
        } else {
            // The Controller decides whether it is safe to start (it never calls
            // VpnService.prepare() while another VPN is up, as that would disconnect it).
            Controller.enable()
            if (Controller.state == Controller.State.NEED_CONSENT) {
                val i = Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_REQUEST_CONSENT, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (Build.VERSION.SDK_INT >= 34) {
                    startActivityAndCollapse(PendingIntent.getActivity(this, 3, i, PendingIntent.FLAG_IMMUTABLE))
                } else {
                    @Suppress("DEPRECATION")
                    startActivityAndCollapse(i)
                }
            }
        }
        refresh()
    }

    private fun refresh() {
        val t = qsTile ?: return
        val on = Controller.prefs.enabled
        t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "Обход"
        if (Build.VERSION.SDK_INT >= 29) {
            t.subtitle = when (Controller.state) {
                Controller.State.RUNNING -> "работает"
                Controller.State.PAUSED_OTHER_VPN -> "пауза"
                Controller.State.REVOKED -> "отключено системой"
                Controller.State.NEED_CONSENT -> "нужно разрешение"
                Controller.State.ERROR -> "ошибка"
                Controller.State.NO_TUNNEL -> when {
                    io.github.evgeniy04.zapretdroid.engine.TgProxy.isRunning -> "Telegram"
                    !Controller.prefs.mtprotoEnabled -> "нет компонентов"
                    io.github.evgeniy04.zapretdroid.engine.TgProxy.error != null -> "ошибка"
                    else -> "запуск"
                }
                else -> if (on) "запуск" else "выкл"
            }
        }
        t.updateTile()
    }
}
