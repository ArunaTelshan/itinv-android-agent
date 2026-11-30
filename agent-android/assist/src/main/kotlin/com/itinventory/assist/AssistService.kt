package com.itinventory.assist

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

/**
 * IT Inventory Remote Support: performs the technician's input during a remote assistance session.
 *
 * The IT Inventory Agent (same signing key) forwards each input from the technician's browser as a broadcast
 * [ACTION] with extra "json", guarded by the signature permission com.itinventory.permission.REMOTE_INPUT, so no other
 * app can drive it. Coordinates are 0..1 of the screen.
 *
 *   {"t":"tap","x":..,"y":..}            {"t":"long","x":..,"y":..}
 *   {"t":"swipe","x":..,"y":..,"x2":..,"y2":..,"ms":..}
 *   {"t":"key","k":"back|home|recents|notifications|quick|power|lock"}
 *   {"t":"text","s":"..."}               {"t":"enter"}
 */
class AssistService : AccessibilityService() {

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val json = intent.getStringExtra("json") ?: return
            // never log the input itself: typed text can be a password
            runCatching { val j = JSONObject(json); j.optString("t") to handle(j) }
                .onSuccess { Log.i(TAG, "input ${it.first} -> ${it.second}") }
                .onFailure { Log.w(TAG, "input failed", it) }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val filter = IntentFilter(ACTION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, PERMISSION, null, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter, PERMISSION, null)
        }
        Log.i(TAG, "remote support ready")
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(receiver) }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* nothing: it only acts on IT's input */ }
    override fun onInterrupt() { /* nothing to stop */ }

    private fun screen(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION") getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(dm)
        return dm.widthPixels to dm.heightPixels
    }

    private fun handle(j: JSONObject): Boolean {
        val (w, h) = screen()
        fun px(k: String) = (j.optDouble(k, 0.0).coerceIn(0.0, 1.0) * w).toFloat()
        fun py(k: String) = (j.optDouble(k, 0.0).coerceIn(0.0, 1.0) * h).toFloat()
        return when (j.optString("t")) {
            "tap" -> gesture(px("x"), py("y"), px("x"), py("y"), TAP_MS)
            "long" -> gesture(px("x"), py("y"), px("x"), py("y"), LONG_MS)
            "swipe" -> gesture(px("x"), py("y"), px("x2"), py("y2"), j.optLong("ms", SWIPE_MS).coerceIn(50, 3000))
            "key" -> performGlobalAction(
                when (j.optString("k")) {
                    "back" -> GLOBAL_ACTION_BACK
                    "home" -> GLOBAL_ACTION_HOME
                    "recents" -> GLOBAL_ACTION_RECENTS
                    "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                    "quick" -> GLOBAL_ACTION_QUICK_SETTINGS
                    "power" -> GLOBAL_ACTION_POWER_DIALOG
                    "lock" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_LOCK_SCREEN else return false
                    else -> return false
                },
            )
            "text" -> typeText(j.optString("s"))
            "enter" -> enter()
            else -> false
        }
    }

    private fun gesture(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long): Boolean {
        val path = Path().apply { moveTo(x1, y1); if (x1 != x2 || y1 != y2) lineTo(x2, y2) }
        return dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build(), null, null)
    }

    /** Add text to the field that has the keyboard focus. */
    private fun typeText(s: String): Boolean {
        if (s.isEmpty()) return false
        val node = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val now = node.text?.toString().orEmpty().let { if (node.isShowingHintText) "" else it }
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, now + s) }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun enter(): Boolean {
        val node = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    companion object {
        const val ACTION = "com.itinventory.assist.INPUT"
        const val PERMISSION = "com.itinventory.permission.REMOTE_INPUT"
        private const val TAG = "ItinvAssist"
        private const val TAP_MS = 60L
        private const val LONG_MS = 800L
        private const val SWIPE_MS = 300L
    }
}
