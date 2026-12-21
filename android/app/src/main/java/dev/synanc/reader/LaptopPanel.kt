package dev.synanc.reader

import android.app.Activity
import android.content.SharedPreferences
import android.net.Network
import android.os.Environment
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import java.io.IOException
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.Executor
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

internal class LaptopPanel(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val worker: Executor,
    private val wifi: () -> Network?,
    private val showSettings: (Boolean) -> Unit,
) {
    private enum class Mode { ShortCode, LongCode, Paired }

    private val address = activity.findViewById<EditText>(R.id.address)
    private val browse = activity.findViewById<Button>(R.id.browse)
    private val code = activity.findViewById<EditText>(R.id.pairing)
    private val pair = activity.findViewById<Button>(R.id.pair)
    private val change = activity.findViewById<Button>(R.id.change_method)
    private val cancel = activity.findViewById<Button>(R.id.cancel_pairing)
    private val status = activity.findViewById<TextView>(R.id.status)
    private var nearby: NearbyLaptops? = null
    private var pending: Attempt? = null
    private var mode = Mode.ShortCode

    val paired get() = mode == Mode.Paired
    val host get() = address.text.toString().trim()

    init {
        browse.setOnClickListener { browseLaptops() }
        pair.setOnClickListener { startPairing() }
        change.setOnClickListener {
            show(if (mode == Mode.ShortCode) Mode.LongCode else Mode.ShortCode)
        }
        cancel.setOnClickListener {
            stop()
            show(if (prefs.contains("pairing")) Mode.Paired else mode)
        }
        show(if (prefs.contains("pairing")) Mode.Paired else Mode.ShortCode)
    }

    private fun show(next: Mode) {
        mode = next
        val short = next == Mode.ShortCode
        address.setText(if (paired) prefs.getString("address", "") else "")
        status.text = ""
        code.text.clear()
        code.inputType = if (short) {
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        code.filters = arrayOf(InputFilter.LengthFilter(if (short) 8 else 64))
        activity.findViewById<TextView>(R.id.setup_help).apply {
            visibility = if (paired) View.GONE else View.VISIBLE
            setText(if (short) R.string.setup_short else R.string.setup_long)
        }
        activity.findViewById<TextView>(R.id.address_label)
            .setText(if (short) R.string.pair_address else R.string.address)
        activity.findViewById<TextView>(R.id.code_label)
            .setText(if (short) R.string.short_code else R.string.long_code)
        activity.findViewById<View>(R.id.pairing_fields).visibility = if (paired) View.GONE else View.VISIBLE
        change.setText(when (next) {
            Mode.ShortCode -> R.string.use_long
            Mode.LongCode -> R.string.use_short
            Mode.Paired -> R.string.pair_again
        })
        setEditingEnabled(true)
        showSettings(paired)
    }

    fun setEditingEnabled(enabled: Boolean) {
        for (field in listOf(address, browse, code, pair, change)) field.isEnabled = enabled
        val canCancel = !paired && (prefs.contains("pairing") || pending != null)
        cancel.visibility = if (canCancel) View.VISIBLE else View.GONE
        pair.setText(if (pending == null) R.string.pair else R.string.pairing_busy)
    }

    fun stop() {
        nearby?.dismiss()
        nearby = null
        val attempt = pending ?: return
        pending = null
        attempt.cancel()
        setEditingEnabled(true)
    }

    private fun browseLaptops() {
        activity.window.insetsController?.hide(WindowInsets.Type.ime())
        val network = wifi() ?: return status.setText(R.string.wifi_required)
        status.text = ""
        nearby = NearbyLaptops(activity, network, mode == Mode.ShortCode) { selected ->
            address.setText(selected)
            address.setSelection(selected.length)
            if (!paired) code.requestFocus()
        }.also { it.show() }
    }

    private fun startPairing() {
        activity.window.insetsController?.hide(WindowInsets.Type.ime())
        val network = wifi() ?: return status.setText(R.string.wifi_required)
        val input = code.text.toString().trim()
        val short = mode == Mode.ShortCode
        if (short && (input.length != 8 || input.any { it !in '0'..'9' })) {
            return status.setText(R.string.enter_digits)
        }
        val attempt = Attempt(network, host, input, short)
        pending = attempt
        setEditingEnabled(false)
        status.text = ""
        worker.execute {
            val result = try {
                Result.success(attempt.verify())
            } catch (e: Exception) {
                Result.failure(e)
            }
            activity.runOnUiThread {
                if (pending !== attempt) return@runOnUiThread
                pending = null
                val laptop = result.getOrNull()
                if (laptop == null) {
                    setEditingEnabled(true)
                    status.text = result.exceptionOrNull()?.message ?: activity.getString(R.string.pair_failed)
                    code.selectAll()
                } else {
                    prefs.edit().putString("address", laptop.address).putString("pairing", laptop.credential).apply()
                    show(Mode.Paired)
                    val allowed = Environment.isExternalStorageManager()
                    status.setText(if (allowed) R.string.paired else R.string.paired_permission)
                }
            }
        }
    }

    private class Attempt(
        val network: Network,
        val host: String,
        val input: String,
        val short: Boolean,
    ) {
        @Volatile private var cancelled = false
        @Volatile private var socket: Socket? = null
        @Volatile private var verification: HttpsURLConnection? = null

        fun cancel() {
            cancelled = true
            socket?.close()
            verification?.let { connection ->
                // Disconnect can block, and the sync worker is waiting for this very response.
                thread(name = "synanc-cancel") { connection.disconnect() }
            }
        }

        fun verify(): PairedLaptop {
            val laptop = if (short) {
                network.socketFactory.createSocket().use { connection ->
                    socket = connection
                    check(!cancelled)
                    PairingSocket(connection).receive(host, input, network::getAllByName)
                }
            } else PairedLaptop(host, input)
            // Check the pin and token before replacing any working pairing. No reader files change here.
            Remote(laptop.address, laptop.credential) {
                val connection = network.openConnection(it, Proxy.NO_PROXY) as HttpsURLConnection
                verification = connection
                if (cancelled) throw IOException("Pairing cancelled")
                connection
            }.manifest()
            return laptop
        }
    }
}
