package com.mdmesh.agent.itinv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.mdmesh.agent.R
import com.mdmesh.agent.remote.RemoteScreen
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.itinv.ItinvApps
import com.mdmesh.core.itinv.ItinvUnlock
import com.mdmesh.core.sync.CheckInWorker
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.ProtocolJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.text.DateFormat
import java.util.Date

/**
 * IT Inventory addition: the IT settings on the device itself (unlocking: [ItinvUnlock]). IT hides, locks or allows apps
 * here, for good (apps no policy decides) or for a while (any app); each change is applied at once, works offline, and
 * goes to the inventory with who was behind the unlock.
 */
class ItSettingsActivity : ComponentActivity() {
    private lateinit var root: LinearLayout
    private var shownOpen: Boolean? = null
    private var expanded: String? = null
    private var timer: TextView? = null
    private var number: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = resources.getDimensionPixelSize(R.dimen.mdm_space_16)
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad * 2) }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; isFillViewport = true; addView(root, MATCH_PARENT, WRAP_CONTENT) })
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
        number?.text = grouped(ItinvUnlock.number(this))
    }

    private fun draw() {
        root.removeAllViews(); timer = null; number = null
        val open = ItinvUnlock.isOpen(this)
        shownOpen = open
        root.addView(text(getString(R.string.it_title), R.style.TextAppearance_MdmAgent_TitleMedium))
        if (!ItinvUnlock.available(this) && !open) { root.addView(text(getString(R.string.it_off))); return }
        if (open) drawApps() else drawLocked()
        tick()
    }

    private fun drawLocked() {
        root.addView(text(getString(R.string.it_locked_help)))
        val device = ItinvUnlock.device(this)
        if (device > 0) root.addView(text(getString(R.string.it_device, device)).apply { gravity = Gravity.CENTER })
        number = text("", R.style.TextAppearance_MdmAgent_TitleMedium).apply { textSize = 30f; gravity = Gravity.CENTER; setPadding(0, 24, 0, 24) }
        root.addView(number)
        val input = EditText(this, null, 0, R.style.Widget_MdmAgent_EditText).apply {
            hint = getString(R.string.it_code_hint)
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(10))
        }
        root.addView(input, MATCH_PARENT, WRAP_CONTENT)
        val say = text("")
        root.addView(button(getString(R.string.it_unlock)) {
            when (ItinvUnlock.enter(this, input.text.toString())) {
                ItinvUnlock.Outcome.OPEN -> { CheckInWorker.scheduleAfterCurrent(applicationContext); draw() }
                ItinvUnlock.Outcome.WRONG -> { input.text.clear(); say.text = getString(R.string.it_wrong) }
                ItinvUnlock.Outcome.WAIT -> { input.text.clear(); say.text = getString(R.string.it_wait, (ItinvUnlock.waitSeconds(this) + 59) / 60) }
                ItinvUnlock.Outcome.OFF -> draw()
            }
        })
        root.addView(say)
    }

    private fun drawApps() {
        timer = text("")
        root.addView(timer)
        root.addView(button(getString(R.string.it_lock_now), R.style.Widget_MdmAgent_Button_Outlined) { ItinvUnlock.lock(); draw() })
        root.addView(button(getString(R.string.it_wifi), R.style.Widget_MdmAgent_Button_Outlined) {
            runCatching { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
        })
        root.addView(text(getString(R.string.it_apps), R.style.TextAppearance_MdmAgent_TitleMedium))
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list, MATCH_PARENT, WRAP_CONTENT)
        lifecycleScope.launch {
            val apps = withContext(Dispatchers.IO) { ItinvApps.list(applicationContext) }
            list.removeAllViews()
            apps.forEach { list.addView(row(it), MATCH_PARENT, WRAP_CONTENT) }
        }
    }

    private fun row(a: ItinvApps.AppState): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 8, 0, 8) }
        val state = when {
            a.tempUntil > 0 -> getString(R.string.it_state_temp, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(a.tempUntil)))
            a.hidden -> getString(R.string.it_state_hidden)
            a.locked -> getString(R.string.it_state_locked)
            else -> getString(R.string.it_state_allowed)
        } + if (a.byPolicy) getString(R.string.it_by_policy) else ""
        box.addView(
            text("${a.label}\n$state").apply {
                isClickable = true; isFocusable = true
                minHeight = resources.getDimensionPixelSize(R.dimen.mdm_touch_target)
                gravity = Gravity.CENTER_VERTICAL
                setOnClickListener { expanded = if (expanded == a.pkg) null else a.pkg; redrawApps() }
            },
            MATCH_PARENT, WRAP_CONTENT,
        )
        if (expanded != a.pkg) return box
        val outlined = R.style.Widget_MdmAgent_Button_Outlined
        fun act(label: Int, block: () -> Unit) = box.addView(button(getString(label), outlined) { change(block) })
        if (a.tempUntil > 0) act(R.string.it_do_temp_end) { ItinvApps.setTemp(applicationContext, a.pkg, 0L, ItinvUnlock.ref()) }
        if (a.tempUntil == 0L && (a.hidden || a.locked)) {
            act(R.string.it_do_hour) { ItinvApps.setTemp(applicationContext, a.pkg, System.currentTimeMillis() + HOUR_MS, ItinvUnlock.ref()) }
        }
        if (!a.byPolicy && ItinvApps.itDoc(this)?.change == "all") {
            if (!a.locked) act(R.string.it_do_lock) { ItinvApps.setLocal(applicationContext, a.pkg, "lock", ItinvUnlock.ref()) }
            if (!a.hidden) act(R.string.it_do_hide) { ItinvApps.setLocal(applicationContext, a.pkg, "hide", ItinvUnlock.ref()) }
            if (a.hidden || a.locked) act(R.string.it_do_allow) { ItinvApps.setLocal(applicationContext, a.pkg, "allow", ItinvUnlock.ref()) }
        }
        return box
    }

    private fun change(block: () -> Unit) {
        if (!ItinvUnlock.isOpen(this)) { draw(); return }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { runCatching(block) }
            CheckInWorker.scheduleAfterCurrent(applicationContext)
            redrawApps()
        }
    }

    private fun redrawApps() { if (ItinvUnlock.isOpen(this)) draw() }

    private fun text(s: String, style: Int = R.style.TextAppearance_MdmAgent_BodyMedium) = TextView(this).apply {
        text = s
        if (android.os.Build.VERSION.SDK_INT >= 23) setTextAppearance(style)
        setPadding(0, 8, 0, 8)
    }

    private fun button(label: String, style: Int = R.style.Widget_MdmAgent_Button, onClick: () -> Unit) = Button(this, null, 0, style).apply {
        text = label
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = resources.getDimensionPixelSize(R.dimen.mdm_space_8) }
        setOnClickListener { onClick() }
    }

    private fun grouped(n: String) = n.chunked(4).joinToString(" ")

    private companion object { const val HOUR_MS = 60 * 60_000L }
}

/** itinv.unlock.key {key}: the device's unlock key (sent encrypted at rest, inside a signed check-in). */
class ItinvUnlockKeyHandler(private val context: Context) : CommandHandler {
    override val type: String = "itinv.unlock.key"

    /** [techs]: JSON {technician id: key made for this device}. */
    @Serializable private data class Payload(val key: String = "", val id: Long = 0, val techs: String = "{}")

    override suspend fun handle(command: CommandEnvelope): CommandResult = runCatching {
        val p = command.payload?.let { ProtocolJson.json.decodeFromJsonElement(Payload.serializer(), it) } ?: Payload()
        val hex = Regex("^[0-9a-f]{64}$")
        if (!p.key.matches(hex)) return CommandResults.failed(command, "bad key")
        val j = org.json.JSONObject(p.techs.ifEmpty { "{}" })
        val techs = j.keys().asSequence().mapNotNull { k -> k.toLongOrNull()?.let { id -> id to j.optString(k) } }
            .filter { (_, k) -> k.matches(hex) }.take(200).toMap()
        ItinvUnlock.setKeys(context, p.key, p.id, techs)
        CommandResults.done(command)
    }.getOrElse { CommandResults.failed(command, "key not stored") }
}

/** itinv.unlock.open {id}: IT unlocks the IT settings from the inventory. */
class ItinvUnlockOpenHandler(private val context: Context) : CommandHandler {
    override val type: String = "itinv.unlock.open"

    @Serializable private data class Payload(val id: Long = 0)

    override suspend fun handle(command: CommandEnvelope): CommandResult = runCatching {
        val id = command.payload?.let { ProtocolJson.json.decodeFromJsonElement(Payload.serializer(), it) }?.id ?: 0L
        if (id <= 0 || !ItinvUnlock.openRemote(context, id)) return CommandResults.failed(command, "IT settings are not switched on for this device")
        RemoteScreen.wake(context)
        context.startActivity(Intent(context, ItSettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        CommandResults.done(command, "IT settings unlocked")
    }.getOrElse { CommandResults.failed(command, it.message ?: "not unlocked") }
}

/** The end of a temporary permission: the app rules apply again. */
class ItinvAppsAlarm : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try { ItinvApps.reapply(context.applicationContext) } finally { pending.finish() }
        }.start()
    }
}
