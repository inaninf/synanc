package dev.synanc.reader

import android.app.Activity
import android.app.AlertDialog
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView

internal class NearbyLaptops(
    private val activity: Activity,
    private val network: Network,
    private val forPairing: Boolean,
    private val volumePaging: Boolean,
    private val choose: (String) -> Unit,
) : NsdManager.DiscoveryListener {
    private val manager = activity.getSystemService(NsdManager::class.java)
    private lateinit var status: TextView
    private lateinit var list: ListView
    private val names = ArrayAdapter<String>(activity, android.R.layout.simple_list_item_1)
    private val services = linkedMapOf<String, NsdServiceInfo>()
    private val dialog = AlertDialog.Builder(activity)
        .setTitle(R.string.nearby)
        .setView(R.layout.nearby)
        .setNegativeButton(android.R.string.cancel, null)
        .create()
    private var browsing = false
    private var retriedStop = false
    private var resolving = false
    private val timeout = Runnable {
        if (resolving) fail()
        else if (services.isEmpty()) status.setText(R.string.none_found)
    }

    fun show() {
        dialog.setOnDismissListener { stop() }
        dialog.show()
        status = dialog.requireViewById(R.id.search_status)
        list = dialog.requireViewById(R.id.laptops)
        list.adapter = names
        dialog.setOnKeyListener { _, _, event ->
            list.handlePageKey(event, volumePaging, list::scrollListBy)
        }
        list.setOnItemClickListener { _, _, position, _ ->
            if (browsing) services[names.getItem(position)]?.let { resolve(it) }
        }
        try {
            val type = "_synanc._tcp"
            if (Build.VERSION.SDK_INT >= 33) {
                manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, network, activity.mainExecutor, this)
            } else {
                manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, this)
            }
            browsing = true
            status.postDelayed(timeout, 10_000)
        } catch (_: RuntimeException) {
            fail()
        }
    }

    fun dismiss() {
        stop()
        dialog.dismiss()
    }

    private fun stop() {
        status.removeCallbacks(timeout)
        if (browsing) {
            browsing = false
            stopDiscovery()
        }
        if (resolving && Build.VERSION.SDK_INT >= 34) {
            try {
                manager.stopServiceResolution(resolver)
            } catch (_: IllegalArgumentException) {
                // Android already finished the lookup and released its listener.
            }
        }
        resolving = false
    }

    private fun stopDiscovery() {
        try {
            manager.stopServiceDiscovery(this)
        } catch (_: IllegalArgumentException) {
            // An asynchronous failure can unregister the listener first.
        }
    }

    private fun fail() {
        stop()
        list.isEnabled = false
        status.setText(R.string.browse_failed)
    }

    override fun onDiscoveryStarted(type: String) {}
    override fun onDiscoveryStopped(type: String) {}
    override fun onStopDiscoveryFailed(type: String, error: Int) = activity.runOnUiThread {
        if (!retriedStop) {
            retriedStop = true
            stopDiscovery()
        }
    }

    override fun onStartDiscoveryFailed(type: String, error: Int) = activity.runOnUiThread {
        if (browsing) fail()
    }

    override fun onServiceFound(info: NsdServiceInfo) = activity.runOnUiThread {
        val name = info.serviceName ?: return@runOnUiThread
        if (!browsing || !serviceName.matches(name) || services.size >= 16) return@runOnUiThread
        if (services.put(name, info) == null) names.add(name)
        status.setText(R.string.select_laptop)
    }

    override fun onServiceLost(info: NsdServiceInfo) = activity.runOnUiThread {
        if (!browsing || services.remove(info.serviceName) == null) return@runOnUiThread
        names.remove(info.serviceName)
        if (services.isEmpty()) status.setText(R.string.none_found)
    }

    // Resolve only the user's selection. Older Android versions allow one outstanding lookup.
    @Suppress("DEPRECATION")
    private fun resolve(info: NsdServiceInfo) {
        stop()
        status.setText(R.string.resolving)
        list.isEnabled = false
        try {
            manager.resolveService(info, resolver)
            resolving = true
            status.postDelayed(timeout, 10_000)
        } catch (_: RuntimeException) {
            fail()
        }
    }

    // Discovery stops asynchronously. Its listener may still be registered during the lookup.
    private val resolver = object : NsdManager.ResolveListener {
        override fun onResolveFailed(info: NsdServiceInfo, error: Int) = activity.runOnUiThread {
            if (resolving) fail()
        }

        @Suppress("DEPRECATION")
        override fun onServiceResolved(info: NsdServiceInfo) = activity.runOnUiThread {
            if (!resolving || !dialog.isShowing) return@runOnUiThread
            resolving = false
            val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
            val port = if (forPairing) {
                pairingPort(info.attributes["pair"]) ?: return@runOnUiThread fail()
            } else info.port
            val address = nearbyAddress(info.attributes["host"], addresses, port)
                ?: return@runOnUiThread fail()
            dismiss()
            choose(address)
        }
    }
}
