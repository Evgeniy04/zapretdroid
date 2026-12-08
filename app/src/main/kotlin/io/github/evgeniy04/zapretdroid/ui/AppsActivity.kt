package io.github.evgeniy04.zapretdroid.ui

import io.github.evgeniy04.zapretdroid.safely
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Prefs

/** Per-app routing: which apps go through the tunnel. */
class AppsActivity : Activity() {
    private data class AppItem(val pkg: String, val label: String)

    private lateinit var prefs: Prefs
    private var all: List<AppItem> = emptyList()
    private var shown: List<AppItem> = emptyList()
    private val selected = HashSet<String>()
    private lateinit var adapter: BaseAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        selected += prefs.appPackages

        val pal = Ui.window(this)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bg)
            fitsSystemWindows = true
        }
        outer.addView(Ui.header(this, "Приложения"))
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = Ui.dp(this@AppsActivity, 20)
            setPadding(p, Ui.dp(this@AppsActivity, 4), p, Ui.dp(this@AppsActivity, 12))
        }
        outer.addView(root, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val group = RadioGroup(this)
        val modes = listOf("all" to "Все приложения", "exclude" to "Все, кроме отмеченных", "only" to "Только отмеченные")
        modes.forEachIndexed { i, (m, label) ->
            group.addView(RadioButton(this).apply {
                id = 100 + i; text = label; textSize = 16f; setTextColor(pal.text); isChecked = prefs.appMode == m
            })
        }
        root.addView(group)
        root.addView(Ui.hint(this, "Совет: банковские приложения, которые ругаются на VPN, можно исключить из обхода."))
        val search = Ui.edit(this, "", "Поиск")
        root.addView(search)
        val list = ListView(this)
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(Ui.button(this, "Сохранить") {
            val idx = group.checkedRadioButtonId - 100
            prefs.appMode = modes.getOrNull(idx)?.first ?: "all"
            prefs.appPackages = selected.toSet()
            Controller.reloadConfig()
            Toast.makeText(this, "Сохранено", Toast.LENGTH_SHORT).show()
            finish()
        })
        setContentView(outer)

        adapter = object : BaseAdapter() {
            override fun getCount() = shown.size
            override fun getItem(position: Int) = shown[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val cb = (convertView as? CheckBox) ?: CheckBox(this@AppsActivity).apply {
                    val p = Ui.dp(this@AppsActivity, 6); setPadding(p, p, p, p)
                    setTextColor(pal.text)
                }
                val item = shown[position]
                cb.setOnCheckedChangeListener(null)
                cb.text = "${item.label}\n${item.pkg}"
                cb.isChecked = item.pkg in selected
                cb.setOnCheckedChangeListener { _, c -> if (c) selected += item.pkg else selected -= item.pkg }
                return cb
            }
        }
        list.adapter = adapter
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { filter(s?.toString() ?: "") }
        })

        val main = Handler(Looper.getMainLooper())
        Thread({ safely("bg") {
            val pm = packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val items = pm.queryIntentActivities(intent, 0)
                .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                .filter { it.first != packageName }
                .distinctBy { it.first }
                .map { AppItem(it.first, it.second) }
                .sortedWith(compareByDescending<AppItem> { it.pkg in selected }.thenBy { it.label.lowercase() })
            main.post { all = items; filter(search.text.toString()) }
        } }, "apps-load").apply { isDaemon = true; start() }
    }

    private fun filter(q: String) {
        val s = q.trim().lowercase()
        shown = if (s.isEmpty()) all else all.filter { it.label.lowercase().contains(s) || it.pkg.contains(s) }
        adapter.notifyDataSetChanged()
    }
}
