package io.github.evgeniy04.zapretdroid.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import io.github.evgeniy04.zapretdroid.AppLog
import io.github.evgeniy04.zapretdroid.Controller

/** Shows the in-memory event log. Nothing here is ever written to disk or sent anywhere. */
class LogActivity : Activity() {
    private lateinit var tv: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Журнал"
        val col = Ui.screen(this)
        col.addView(Ui.text(this, "Журнал хранится только в памяти и очищается при перезапуске. Адреса и домены скрыты.", 12f))
        col.addView(Ui.button(this, "Скопировать") {
            getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(ClipData.newPlainText("log", text()))
            Toast.makeText(this, "Скопировано", Toast.LENGTH_SHORT).show()
        })
        col.addView(Ui.button(this, "Очистить") { AppLog.clear(); tv.text = text() })
        tv = Ui.text(this, "", 12f).apply { typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true) }
        col.addView(tv)
        tv.text = text()
    }

    private fun text(): String {
        val by = Controller.engine?.byedpi?.lastLines().orEmpty()
        return AppLog.dump().ifEmpty { "(пусто)" } +
            if (by.isNotEmpty()) "\n\n--- byedpi ---\n" + by.joinToString("\n") else ""
    }
}
