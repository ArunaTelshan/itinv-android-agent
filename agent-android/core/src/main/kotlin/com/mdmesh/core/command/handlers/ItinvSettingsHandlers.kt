package com.mdmesh.core.command.handlers

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.command.CommandResults
import com.mdmesh.policy.wifi.DpmHandle
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable

/*
 * IT Inventory additions: device settings IT sets remotely (Endpoint Manager -> asset -> Android tab).
 *
 *   itinv.wifi.set     {ssid, security: WPA|WPA3|WEP|NONE, password?, hidden?}   add or replace a saved Wi-Fi network
 *   itinv.wifi.remove  {ssid}                                                    forget a saved Wi-Fi network
 *   itinv.dns.set      {mode: automatic|host, host?}                             Private DNS (DNS over TLS), whole device
 *   itinv.name.set     {name}                                                    the name other devices see (Bluetooth)
 *
 * A Wi-Fi password is never echoed in a result. Advertised as device.itinvWifi / itinvDns / itinvName.
 */

private fun <T> CommandEnvelope.decode(s: KSerializer<T>): T? =
    payload?.let { runCatching { ProtocolJson.json.decodeFromJsonElement(s, it) }.getOrNull() }

private fun quoted(ssid: String) = "\"" + ssid + "\""

/** Add (or replace) a saved Wi-Fi network. A device owner may still use WifiManager.addNetwork on Android 10+. */
@Suppress("DEPRECATION")
class ItinvWifiSetHandler(private val wifi: () -> WifiManager?) : CommandHandler {
    override val type: String = TYPE

    @Serializable
    private data class Payload(val ssid: String = "", val security: String = "WPA", val password: String? = null, val hidden: Boolean = false)

    @SuppressLint("MissingPermission")
    override suspend fun handle(command: CommandEnvelope): CommandResult = runCatching {
        val p = command.decode(Payload.serializer()) ?: return CommandResults.failed(command, "bad payload")
        val ssid = p.ssid.trim()
        if (ssid.isEmpty() || ssid.length > MAX_SSID) return CommandResults.failed(command, "a network name (1-32 characters) is needed")
        val pass = p.password.orEmpty()
        val sec = p.security.uppercase()
        if (sec != "NONE" && pass.isEmpty()) return CommandResults.failed(command, "a password is needed for a $sec network")
        val wm = wifi() ?: return CommandResults.failed(command, "no Wi-Fi on this device")
        if (ItinvWifi.save(wm, ssid, sec, pass, p.hidden) == -1) return CommandResults.failed(command, "Android refused the network")
        CommandResults.done(command, "saved Wi-Fi network $ssid")
    }.getOrElse { CommandResults.failed(command, it.message ?: "Wi-Fi network not saved") }

    companion object {
        const val TYPE = "itinv.wifi.set"
        private const val MAX_SSID = 32
    }
}

/** Saving and joining Wi-Fi networks as the device owner (also while people may not change Wi-Fi). */
@Suppress("DEPRECATION")
object ItinvWifi {
    /** Save (or replace) a network. Returns its id, or -1 when Android refused it. */
    @SuppressLint("MissingPermission")
    fun save(wm: WifiManager, ssid: String, sec: String, pass: String, hidden: Boolean): Int {
        val cfg = WifiConfiguration().apply {
            SSID = quoted(ssid)
            hiddenSSID = hidden
            when (sec) {
                "NONE" -> allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                "WEP" -> {
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                    wepKeys[0] = if (pass.matches(Regex("^[0-9A-Fa-f]{10}$|^[0-9A-Fa-f]{26}$"))) pass else quoted(pass)
                    wepTxKeyIndex = 0
                }
                "WPA3" -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setSecurityParams(WifiConfiguration.SECURITY_TYPE_SAE)
                    else allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
                    preSharedKey = quoted(pass)
                }
                else -> {
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
                    preSharedKey = quoted(pass)
                }
            }
        }
        // replace an earlier copy of the same network
        runCatching { wm.configuredNetworks?.filter { it.SSID == quoted(ssid) }?.forEach { wm.removeNetwork(it.networkId) } }
        val id = wm.addNetwork(cfg)
        if (id == -1) return -1
        wm.enableNetwork(id, false)
        wm.saveConfiguration()
        return id
    }

    /** Save a network and join it now; the others stay saved and usable. */
    @SuppressLint("MissingPermission")
    fun join(wm: WifiManager, ssid: String, sec: String, pass: String, hidden: Boolean): Boolean {
        if (!wm.isWifiEnabled) wm.isWifiEnabled = true
        val id = save(wm, ssid, sec, pass, hidden)
        if (id == -1) return false
        wm.enableNetwork(id, true)
        // older Android switches the others off for that: on again
        runCatching { wm.configuredNetworks?.filter { it.networkId != id }?.forEach { wm.enableNetwork(it.networkId, false) } }
        wm.reconnect()
        return true
    }

    /** Networks in range, strongest first (empty when Android does not say). */
    @SuppressLint("MissingPermission")
    fun nearby(wm: WifiManager): List<String> = runCatching {
        wm.scanResults.orEmpty().sortedByDescending { it.level }.map { it.SSID.orEmpty() }.filter { it.isNotBlank() }.distinct().take(8)
    }.getOrDefault(emptyList())
}

@Suppress("DEPRECATION")
class ItinvWifiRemoveHandler(private val wifi: () -> WifiManager?) : CommandHandler {
    override val type: String = TYPE

    @Serializable
    private data class Payload(val ssid: String = "")

    @SuppressLint("MissingPermission")
    override suspend fun handle(command: CommandEnvelope): CommandResult = runCatching {
        val ssid = command.decode(Payload.serializer())?.ssid?.trim().orEmpty()
        if (ssid.isEmpty()) return CommandResults.failed(command, "a network name is needed")
        val wm = wifi() ?: return CommandResults.failed(command, "no Wi-Fi on this device")
        val found = wm.configuredNetworks?.filter { it.SSID == quoted(ssid) }.orEmpty()
        if (found.isEmpty()) return CommandResults.done(command, "no saved network $ssid")
        val removed = found.count { wm.removeNetwork(it.networkId) }
        @Suppress("DEPRECATION") wm.saveConfiguration()
        if (removed == 0) CommandResults.failed(command, "Android did not let the agent forget $ssid")
        else CommandResults.done(command, "forgot Wi-Fi network $ssid")
    }.getOrElse { CommandResults.failed(command, it.message ?: "Wi-Fi network not removed") }

    companion object { const val TYPE = "itinv.wifi.remove" }
}

/** Private DNS for the whole device (Android 10+; device owner only). Android offers no "off" to a device owner. */
class ItinvDnsSetHandler(private val handle: DpmHandle) : CommandHandler {
    override val type: String = TYPE

    @Serializable
    private data class Payload(val mode: String = "automatic", val host: String? = null)

    override suspend fun handle(command: CommandEnvelope): CommandResult = runCatching {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return CommandResults.unsupported(command)
        val p = command.decode(Payload.serializer()) ?: return CommandResults.failed(command, "bad payload")
        val result = when (p.mode) {
            "automatic" -> handle.dpm.setGlobalPrivateDnsModeOpportunistic(handle.admin)
            "host" -> {
                val host = p.host?.trim().orEmpty()
                if (!host.matches(Regex("^[A-Za-z0-9]([A-Za-z0-9-]{0,62}\\.)+[A-Za-z]{2,63}$"))) {
                    return CommandResults.failed(command, "not a host name: $host")
                }
                handle.dpm.setGlobalPrivateDnsModeSpecifiedHost(handle.admin, host)
            }
            else -> return CommandResults.failed(command, "unknown mode ${p.mode}")
        }
        when (result) {
            0 -> CommandResults.done(command, "Private DNS: " + (if (p.mode == "host") p.host else "automatic"))
            1 -> CommandResults.failed(command, "the DNS host does not answer DNS over TLS")
            else -> CommandResults.failed(command, "Android refused the Private DNS setting ($result)")
        }
    }.getOrElse { CommandResults.failed(command, it.message ?: "Private DNS not set") }

    companion object { const val TYPE = "itinv.dns.set" }
}

/** The name other devices see when pairing or scanning (Bluetooth). Android lets no app rename "About phone". */
class ItinvNameSetHandler(
    private val bluetooth: () -> BluetoothAdapter?,
    /** grants the agent its Bluetooth permission first (device owner) */
    private val grant: () -> Unit = {},
) : CommandHandler {
    override val type: String = TYPE

    @Serializable
    private data class Payload(val name: String = "")

    @SuppressLint("MissingPermission")
    override suspend fun handle(command: CommandEnvelope): CommandResult = runCatching {
        val name = command.decode(Payload.serializer())?.name?.trim().orEmpty()
        if (name.isEmpty() || name.length > MAX_NAME) return CommandResults.failed(command, "a name of 1-$MAX_NAME characters is needed")
        runCatching { grant() }
        val bt = bluetooth() ?: return CommandResults.unsupported(command)
        // The name can only be set while Bluetooth is on: switch it on for a moment (a device owner may), then back off.
        val wasOff = !bt.isEnabled
        if (wasOff) {
            @Suppress("DEPRECATION") bt.enable()
            var waited = 0
            while (!bt.isEnabled && waited < BT_WAIT_MS) { kotlinx.coroutines.delay(BT_STEP_MS); waited += BT_STEP_MS.toInt() }
            if (!bt.isEnabled) return CommandResults.failed(command, "Bluetooth could not be switched on to set the name")
        }
        val ok = bt.setName(name)
        if (ok && wasOff) {
            var waited = 0
            while (bt.name != name && waited < BT_WAIT_MS) { kotlinx.coroutines.delay(BT_STEP_MS); waited += BT_STEP_MS.toInt() }
        }
        if (wasOff) @Suppress("DEPRECATION") bt.disable()
        if (!ok) return CommandResults.failed(command, "Android refused the name")
        CommandResults.done(command, "Bluetooth name set to $name")
    }.getOrElse { CommandResults.failed(command, it.message ?: "name not set") }

    companion object {
        const val TYPE = "itinv.name.set"
        private const val MAX_NAME = 60
        private const val BT_WAIT_MS = 6000
        private const val BT_STEP_MS = 250L
    }
}
