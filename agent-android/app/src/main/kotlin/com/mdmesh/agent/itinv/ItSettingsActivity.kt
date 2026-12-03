package com.mdmesh.agent.itinv

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.mdmesh.agent.R
import com.mdmesh.core.command.handlers.ItinvWifi
import com.mdmesh.core.itinv.ItinvApps
import com.mdmesh.core.itinv.ItinvLift
import com.mdmesh.core.itinv.ItinvUnlock
import com.mdmesh.core.store.SharedPrefsConfigStateStore
import com.mdmesh.core.sync.CheckInWorker
import com.mdmesh.core.telemetry.EventLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/**
 * IT Inventory addition: the IT settings on the device itself (unlocking: [ItinvUnlock]). Three tabs: the apps with a
 * padlock each (open one for a while, or lock / hide / allow it for good), joining a Wi-Fi network, and what policies
 * block. Every change applies at once, works offline, and goes to the inventory with who was behind the unlock.
 */
class ItSettingsActivity : ComponentActivity() {
    private enum class Tab { APPS, WIFI, BLOCKED }
    private enum class Filter { ALL, LOCKED, HIDDEN, OPEN }

    private lateinit var root: LinearLayout
    private var shownOpen: Boolean? = null
    private var tab = Tab.APPS
    private var filter = Filter.ALL
    private var query = ""
    private var timer: TextView? = null
    private var number: TextView? = null
    private var apps: List<ItinvApps.AppState> = emptyList()
    private val icons = HashMap<String, Drawable?>()
    private var adapter: AppAdapter? = null
    private var empty: TextView? = null
    private val chips = HashMap<Filter, TextView>()

    private val pad by lazy { resources.getDimensionPixelSize(R.dimen.mdm_space_16) }
    private val gap by lazy { resources.getDimensionPixelSize(R.dimen.mdm_space_8) }
    private val touch by lazy { resources.getDimensionPixelSize(R.dimen.mdm_touch_target) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setBackgroundColor(color(R.color.mdm_app)) }
        setContentView(root)
        lifecycleScope.launch {
            while (isActive) {
                val open = ItinvUnlock.isOpen(this@ItSettingsActivity)
                if (open != shownOpen) draw() else tick()
                delay(1000)
            }
        }
    }

    private fun tick() {
        val left = ItinvUnlock.secondsLeft()
        timer?.text = getString(R.string.it_unlocked_for, left / 60, left % 60)
        number?.text = ItinvUnlock.number(this).chunked(4).joinToString(" ")
    }

    private fun draw() {
        root.removeAllViews(); timer = null; number = null; adapter = null; empty = null; chips.clear()
        val open = ItinvUnlock.isOpen(this)
        shownOpen = open
        if (open) drawOpen() else drawLocked()
        tick()
    }

    // ── Locked: the number for IT, and the code ──────────────────────────────

    private fun drawLocked() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 2, pad, pad * 2) }
        root.addView(ScrollView(this).apply { isFillViewport = true; addView(box, MATCH_PARENT, WRAP_CONTENT) }, MATCH_PARENT, MATCH_PARENT)
        box.addView(ImageView(this).apply { setImageResource(R.drawable.ic_itinv_lock); setColorFilter(color(R.color.mdm_ink)) }, LinearLayout.LayoutParams(touch, touch).apply { gravity = Gravity.CENTER_HORIZONTAL })
        box.addView(title(getString(R.string.it_title)).apply { gravity = Gravity.CENTER })
        if (!ItinvUnlock.available(this)) { box.addView(text(getString(R.string.it_off)).apply { gravity = Gravity.CENTER }); return }
        val card = card()
        box.addView(card, MATCH_PARENT, WRAP_CONTENT)
        card.addView(text(getString(R.string.it_locked_help)).apply { gravity = Gravity.CENTER })
        val device = ItinvUnlock.device(this)
        if (device > 0) card.addView(text(getString(R.string.it_device, device)).apply { gravity = Gravity.CENTER })
        number = title("").apply { textSize = 34f; gravity = Gravity.CENTER; typeface = Typeface.MONOSPACE; setPadding(0, gap, 0, gap) }
        card.addView(number)
        val input = field(R.string.it_code_hint, InputType.TYPE_CLASS_NUMBER, 10).apply { gravity = Gravity.CENTER; textSize = 22f }
        card.addView(input, MATCH_PARENT, WRAP_CONTENT)
        val say = text("").apply { gravity = Gravity.CENTER; setTextColor(color(R.color.mdm_alert_ink)) }
        card.addView(button(getString(R.string.it_unlock)) {
            when (ItinvUnlock.enter(this, input.text.toString())) {
                ItinvUnlock.Outcome.OPEN -> { CheckInWorker.scheduleAfterCurrent(applicationContext); draw() }
                ItinvUnlock.Outcome.WRONG -> { input.text.clear(); say.text = getString(R.string.it_wrong) }
                ItinvUnlock.Outcome.WAIT -> {
                    input.text.clear()
                    say.text = getString(R.string.it_wait, (ItinvUnlock.waitSeconds(this) + 59) / 60)
                    CheckInWorker.scheduleAfterCurrent(applicationContext)     // IT is told
                }
                ItinvUnlock.Outcome.OFF -> draw()
            }
        })
        card.addView(say)
    }

    // ── Unlocked ─────────────────────────────────────────────────────────────

    private fun drawOpen() {
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(pad, gap, gap, gap); setBackgroundColor(color(R.color.mdm_surface)) }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(title(getString(R.string.it_title)))
        timer = text("").apply { setPadding(0, 0, 0, 0) }
        titles.addView(timer)
        head.addView(titles, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        head.addView(button(getString(R.string.it_lock_now), R.style.Widget_MdmAgent_Button_Outlined) { ItinvUnlock.lock(); draw() }.apply { layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT) })
        root.addView(head, MATCH_PARENT, WRAP_CONTENT)

        val tabs = LinearLayout(this).apply { setBackgroundColor(color(R.color.mdm_surface)) }
        for ((t, label) in listOf(Tab.APPS to R.string.it_tab_apps, Tab.WIFI to R.string.it_tab_wifi, Tab.BLOCKED to R.string.it_tab_blocked)) {
            val on = t == tab
            val v = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; isClickable = true; isFocusable = true; setOnClickListener { tab = t; draw() } }
            v.addView(
                text(getString(label)).apply {
                    gravity = Gravity.CENTER; minHeight = touch
                    setTypeface(typeface, if (on) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(color(if (on) R.color.mdm_ink else R.color.mdm_secondary))
                },
                MATCH_PARENT, WRAP_CONTENT,
            )
            v.addView(View(this).apply { setBackgroundColor(color(if (on) R.color.mdm_ink else R.color.mdm_border)) }, MATCH_PARENT, dp(if (on) 3 else 1))
            v.isSelected = on
            tabs.addView(v, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        root.addView(tabs, MATCH_PARENT, WRAP_CONTENT)

        val body = FrameLayout(this)
        root.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        when (tab) {
            Tab.APPS -> drawApps(body)
            Tab.WIFI -> drawWifi(scroll(body))
            Tab.BLOCKED -> drawBlocked(scroll(body))
        }
    }

    private fun scroll(body: FrameLayout): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad * 2) }
        body.addView(ScrollView(this).apply { addView(box, MATCH_PARENT, WRAP_CONTENT) }, MATCH_PARENT, MATCH_PARENT)
        return box
    }

    // ── Apps ─────────────────────────────────────────────────────────────────

    private fun drawApps(body: FrameLayout) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(box, MATCH_PARENT, MATCH_PARENT)
        val search = field(R.string.it_search, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 60).apply { setText(query) }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) { query = s.toString(); show() }
        })
        box.addView(search, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(pad, pad, pad, 0) })
        val row = LinearLayout(this).apply { setPadding(pad, gap, pad, gap) }
        for ((f, label) in listOf(Filter.ALL to R.string.it_f_all, Filter.LOCKED to R.string.it_f_locked, Filter.HIDDEN to R.string.it_f_hidden, Filter.OPEN to R.string.it_f_open)) {
            val chip = text(getString(label)).apply {
                gravity = Gravity.CENTER; minHeight = touch; minWidth = touch
                setPadding(pad, 0, pad, 0); isClickable = true; isFocusable = true
                setOnClickListener { filter = f; show() }
            }
            chips[f] = chip
            row.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = gap })
        }
        box.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) }, MATCH_PARENT, WRAP_CONTENT)
        empty = text(getString(R.string.it_loading)).apply { gravity = Gravity.CENTER; setPadding(pad, pad * 2, pad, pad) }
        box.addView(empty)
        adapter = AppAdapter()
        box.addView(
            ListView(this).apply { divider = null; adapter = this@ItSettingsActivity.adapter; clipToPadding = false; setPadding(pad, 0, pad, pad * 2); selector = ContextCompat.getDrawable(context, android.R.color.transparent) },
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f),
        )
        show()
        load()
    }

    private fun load() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                val l = ItinvApps.list(applicationContext)
                val pm = packageManager
                l.filter { it.pkg !in icons }.forEach { a ->
                    @Suppress("DEPRECATION")
                    icons[a.pkg] = runCatching { pm.getApplicationInfo(a.pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES).loadIcon(pm) }.getOrNull()
                }
                l
            }
            apps = list
            show()
        }
    }

    private fun isOpenNow(a: ItinvApps.AppState) = a.tempUntil > 0

    private fun show() {
        val q = query.trim().lowercase()
        val rows = apps.filter { a ->
            (q.isEmpty() || a.label.lowercase().contains(q) || a.pkg.contains(q)) && when (filter) {
                Filter.ALL -> true
                Filter.LOCKED -> a.locked
                Filter.HIDDEN -> a.hidden
                Filter.OPEN -> isOpenNow(a)
            }
        }
        chips.forEach { (f, v) ->
            val on = f == filter
            v.isSelected = on
            v.setBackgroundResource(if (on) R.drawable.mdm_pill_on else R.drawable.mdm_pill_off)
            v.setTextColor(color(if (on) R.color.mdm_ok_ink else R.color.mdm_secondary))
            val n = when (f) { Filter.ALL -> apps.size; Filter.LOCKED -> apps.count { it.locked }; Filter.HIDDEN -> apps.count { it.hidden }; Filter.OPEN -> apps.count(::isOpenNow) }
            val label = when (f) { Filter.ALL -> R.string.it_f_all; Filter.LOCKED -> R.string.it_f_locked; Filter.HIDDEN -> R.string.it_f_hidden; Filter.OPEN -> R.string.it_f_open }
            v.text = getString(R.string.it_chip, getString(label), n)
        }
        adapter?.rows = rows
        adapter?.notifyDataSetChanged()
        empty?.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        if (apps.isNotEmpty()) empty?.setText(R.string.it_none)
    }

    private inner class AppAdapter : BaseAdapter() {
        var rows: List<ItinvApps.AppState> = emptyList()
        override fun getCount() = rows.size
        override fun getItem(i: Int) = rows[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun areAllItemsEnabled() = false
        override fun isEnabled(i: Int) = false
        override fun getView(i: Int, old: View?, parent: ViewGroup): View = rowView(rows[i])
    }

    private fun rowView(a: ItinvApps.AppState): View {
        val card = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setBackgroundResource(R.drawable.mdm_card_bg); setPadding(gap + gap / 2, gap, gap / 2, gap); minimumHeight = touch + pad }
        card.addView(ImageView(this).apply { setImageDrawable(icons[a.pkg]); if (a.hidden || a.locked) alpha = 0.55f }, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = gap + gap / 2 })
        val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        words.addView(text(a.label).apply { setPadding(0, 0, 0, 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setTypeface(typeface, Typeface.BOLD); setTextColor(color(R.color.mdm_text)) })
        words.addView(text(state(a)).apply { setPadding(0, 0, 0, 0); textSize = 13f; setTextColor(color(stateColor(a))) })
        card.addView(words, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val closed = a.hidden || a.locked
        val lock = ImageButton(this).apply {
            setImageResource(if (a.hidden) R.drawable.ic_v2_eye_off else if (a.locked) R.drawable.ic_itinv_lock else R.drawable.ic_itinv_unlock)
            setColorFilter(color(if (closed) R.color.mdm_alert_ink else R.color.mdm_ok_ink))
            setBackgroundResource(R.drawable.mdm_icon_button)
            contentDescription = getString(if (closed) R.string.it_a11y_open else R.string.it_a11y_lock, a.label)
            setOnClickListener { v -> toggle(a, v) }
        }
        card.addView(lock, LinearLayout.LayoutParams(touch, touch))
        card.isClickable = true
        card.isFocusable = true
        card.setOnClickListener { menu(a, lock) }
        // the gap between cards
        return FrameLayout(this).apply { setPadding(0, 0, 0, gap); addView(card, MATCH_PARENT, WRAP_CONTENT) }
    }

    private fun state(a: ItinvApps.AppState): String {
        val s = when {
            a.tempUntil > 0 && a.screenOff -> getString(R.string.it_state_screen)
            a.tempUntil > 0 -> getString(R.string.it_state_temp, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(a.tempUntil)))
            a.hidden -> getString(R.string.it_state_hidden)
            a.locked -> getString(R.string.it_state_locked)
            else -> getString(R.string.it_state_allowed)
        }
        val more = listOfNotNull(
            if (a.run) getString(if (a.batteryLimited) R.string.it_state_battery else R.string.it_state_run) else null,
            a.hours.ifEmpty { null }?.let { getString(R.string.it_state_hours, it) }, if (a.byPolicy) getString(R.string.it_by_policy) else null,
        )
        return (listOf(s) + more).joinToString(" · ")
    }

    private fun stateColor(a: ItinvApps.AppState) = when {
        a.tempUntil > 0 || a.batteryLimited -> R.color.mdm_warn_ink
        a.hidden || a.locked -> R.color.mdm_alert_ink
        else -> R.color.mdm_secondary
    }

    private fun canChange(a: ItinvApps.AppState) = !a.byPolicy && ItinvApps.itDoc(this)?.change == "all"

    /** The padlock: lock or allow an app IT may change here; otherwise the ways to open it. */
    private fun toggle(a: ItinvApps.AppState, anchor: View) {
        when {
            a.tempUntil > 0 -> change { ItinvApps.setTemp(applicationContext, a.pkg, 0L, ItinvUnlock.ref()) }
            a.hidden || a.locked -> menu(a, anchor)
            canChange(a) -> change { ItinvApps.setLocal(applicationContext, a.pkg, "lock", ItinvUnlock.ref()) }
            else -> menu(a, anchor)
        }
    }

    private fun menu(a: ItinvApps.AppState, anchor: View) {
        val m = PopupMenu(this, anchor)
        fun add(label: Int, block: () -> Unit) = m.menu.add(label).setOnMenuItemClickListener { block(); true }
        val closed = a.hidden || a.locked
        if (a.tempUntil > 0) add(R.string.it_do_temp_end) { change { ItinvApps.setTemp(applicationContext, a.pkg, 0L, ItinvUnlock.ref()) } }
        if (closed) {
            add(R.string.it_do_screen) { change(then = { launchApp(a.pkg) }) { ItinvApps.openUntilScreenOff(applicationContext, a.pkg, ItinvUnlock.ref()) } }
            for ((label, min) in listOf(R.string.it_do_15 to 15, R.string.it_do_hour to 60, R.string.it_do_8h to 480)) {
                add(label) { change { ItinvApps.setTemp(applicationContext, a.pkg, System.currentTimeMillis() + min * 60_000L, ItinvUnlock.ref()) } }
            }
        } else {
            add(R.string.it_do_launch) { launchApp(a.pkg) }
        }
        if (a.run) {
            add(R.string.it_do_battery) {
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", a.pkg, null)))
                }
            }
        }
        if (canChange(a)) {
            if (!a.locked) add(R.string.it_do_lock) { change { ItinvApps.setLocal(applicationContext, a.pkg, "lock", ItinvUnlock.ref()) } }
            if (!a.hidden) add(R.string.it_do_hide) { change { ItinvApps.setLocal(applicationContext, a.pkg, "hide", ItinvUnlock.ref()) } }
            if (closed) add(R.string.it_do_allow) { change { ItinvApps.setLocal(applicationContext, a.pkg, "allow", ItinvUnlock.ref()) } }
        }
        m.show()
    }

    private fun launchApp(pkg: String) {
        val i = packageManager.getLaunchIntentForPackage(pkg) ?: packageManager.getLeanbackLaunchIntentForPackage(pkg) ?: return
        runCatching { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun change(then: () -> Unit = {}, block: () -> Unit) {
        if (!ItinvUnlock.isOpen(this)) { draw(); return }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { runCatching(block) }
            CheckInWorker.scheduleAfterCurrent(applicationContext)
            then()
            if (!ItinvUnlock.isOpen(this@ItSettingsActivity)) return@launch
            if (tab == Tab.APPS) load() else draw()
        }
    }

    // ── Wi-Fi: join another network, also while people may not change Wi-Fi and in a kiosk ──

    private fun drawWifi(box: LinearLayout) {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val card = card()
        box.addView(card, MATCH_PARENT, WRAP_CONTENT)
        card.addView(title(getString(R.string.it_wifi_join)))
        card.addView(text(getString(R.string.it_wifi_help)))
        if (wm == null) return
        val name = field(R.string.it_wifi_name, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 32)
        val pass = field(R.string.it_wifi_pass, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, 63)
        val wpa3 = CheckBox(this).apply { setText(R.string.it_wifi_wpa3); minHeight = touch }
        val hidden = CheckBox(this).apply { setText(R.string.it_wifi_hidden); minHeight = touch }
        ItinvWifi.nearby(wm).forEach { n -> card.addView(button(n, R.style.Widget_MdmAgent_Button_Text) { name.setText(n); pass.requestFocus() }) }
        listOf(name, pass, wpa3, hidden).forEach { card.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = gap }) }
        val say = text("")
        card.addView(button(getString(R.string.it_wifi_go)) {
            val ssid = name.text.toString().trim()
            val pw = pass.text.toString()
            val sec = if (pw.isEmpty()) "NONE" else if (wpa3.isChecked) "WPA3" else "WPA"
            when {
                !ItinvUnlock.isOpen(this) -> draw()
                ssid.isEmpty() || ssid.length > 32 || (pw.isNotEmpty() && pw.length !in 8..63) -> say.setText(R.string.it_wifi_bad)
                else -> {
                    say.setText(R.string.it_wifi_trying)
                    lifecycleScope.launch {
                        join(wm, ssid, sec, pw, hidden.isChecked)
                        val result = joined(wm, ssid)
                        if (ItinvUnlock.isOpen(this@ItSettingsActivity)) say.text = result
                    }
                }
            }
        })
        card.addView(say)
    }

    private suspend fun join(wm: WifiManager, ssid: String, sec: String, pw: String, hidden: Boolean) = withContext(Dispatchers.IO) {
        val c = applicationContext
        // a policy that keeps Wi-Fi off must not switch it off again at once
        if (SharedPrefsConfigStateStore(c).let { it.delivered ?: it.load() }?.policies?.get("wifiRadio") == false) ItinvLift.set(c, "wifiRadio", true, ItinvUnlock.ref())
        if (runCatching { ItinvWifi.join(wm, ssid, sec, pw, hidden) }.getOrDefault(false)) {
            EventLog(c).record("itinvWifi", JSONObject().put("s", ssid).put("u", ItinvUnlock.ref()).toString())
        }
    }

    /** Whether it is connected now (up to 20 s for the network to answer). */
    private suspend fun joined(wm: WifiManager, ssid: String): String {
        for (i in 0 until 20) {
            delay(1000)
            @Suppress("DEPRECATION")
            val info = runCatching { wm.connectionInfo }.getOrNull()
            @Suppress("DEPRECATION")
            if (info != null && info.networkId != -1 && info.ssid?.trim('"') in listOf(ssid, "<unknown ssid>") && info.ipAddress != 0) {
                CheckInWorker.scheduleAfterCurrent(applicationContext)
                return getString(R.string.it_wifi_ok)
            }
        }
        return getString(R.string.it_wifi_no)
    }

    // ── What policies block, each for an hour ────────────────────────────────

    private fun drawBlocked(box: LinearLayout) {
        val doc = SharedPrefsConfigStateStore(applicationContext).let { it.delivered ?: it.load() }
        val keys = ItinvLift.KEYS.filter { doc?.policies?.get(it) == false }.toMutableList()
        if (ItinvApps.doc(this)?.install.orEmpty().isNotEmpty()) keys += ItinvLift.INSTALL
        val left = ItinvLift.left()
        // apps a policy keeps from being uninstalled (also one already removed while it was let go)
        ItinvApps.doc(this)?.let { (it.keep + it.run).distinct() }.orEmpty().filter { it != packageName }
            .filter { ItinvLift.UNINSTALL + it in left || runCatching { packageManager.getApplicationInfo(it, 0) }.isSuccess }
            .forEach { keys += ItinvLift.UNINSTALL + it }
        if (keys.isEmpty()) { box.addView(text(getString(R.string.it_lift_none)).apply { gravity = Gravity.CENTER }); return }
        box.addView(text(getString(R.string.it_lift_help)))
        val names = mapOf(
            "wifi" to R.string.it_lift_wifi, "wifiRadio" to R.string.it_lift_radio, "bluetooth" to R.string.it_lift_bt,
            "locationServices" to R.string.it_lift_loc, "usbStorage" to R.string.it_lift_usb, "camera" to R.string.it_lift_cam,
            "screenshots" to R.string.it_lift_shot, ItinvLift.INSTALL to R.string.it_lift_install,
        )
        keys.forEach { k ->
            val ms = left[k]
            val label = if (k.startsWith(ItinvLift.UNINSTALL)) getString(R.string.it_lift_uninstall, PolicyText.appLabel(this, k.removePrefix(ItinvLift.UNINSTALL)))
                        else getString(names.getValue(k))
            val card = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setBackgroundResource(R.drawable.mdm_card_bg); setPadding(pad, gap, gap, gap) }
            val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            words.addView(text(label).apply { setPadding(0, 0, 0, 0); setTypeface(typeface, Typeface.BOLD); setTextColor(color(R.color.mdm_text)) })
            words.addView(text(if (ms != null) getString(R.string.it_lift_left, (ms + 59_999) / 60_000) else getString(R.string.it_lift_blocked)).apply {
                setPadding(0, 0, 0, 0); textSize = 13f; setTextColor(color(if (ms != null) R.color.mdm_warn_ink else R.color.mdm_alert_ink))
            })
            card.addView(words, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            card.addView(button(getString(if (ms != null) R.string.it_lift_again else R.string.it_lift_hour), R.style.Widget_MdmAgent_Button_Outlined) {
                change { ItinvLift.set(applicationContext, k, ms == null, ItinvUnlock.ref()) }
            }.apply { layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT); contentDescription = "$label: $text" })
            box.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = gap })
        }
    }

    // ── Pieces ───────────────────────────────────────────────────────────────

    private fun color(id: Int) = ContextCompat.getColor(this, id)
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun card() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundResource(R.drawable.mdm_card_bg); setPadding(pad, pad, pad, pad) }
    private fun title(s: String) = text(s, R.style.TextAppearance_MdmAgent_TitleMedium).apply { setPadding(0, gap / 2, 0, 0) }

    private fun text(s: String, style: Int = R.style.TextAppearance_MdmAgent_BodyMedium) = TextView(this).apply {
        text = s
        if (Build.VERSION.SDK_INT >= 23) setTextAppearance(style)
        setPadding(0, gap, 0, gap)
    }

    private fun button(label: String, style: Int = R.style.Widget_MdmAgent_Button, onClick: () -> Unit) = Button(this, null, 0, style).apply {
        text = label
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = gap }
        setOnClickListener { onClick() }
    }

    private fun field(hint: Int, type: Int, max: Int) = EditText(this, null, 0, R.style.Widget_MdmAgent_EditText).apply {
        setHint(hint)
        inputType = type
        filters = arrayOf(InputFilter.LengthFilter(max))
    }
}
