package dev.synanc.reader

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import java.io.InterruptedIOException
import java.net.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("reader", MODE_PRIVATE) }
    private lateinit var form: LinearLayout
    private lateinit var address: EditText
    private lateinit var pairing: EditText
    private lateinit var folder: EditText
    private lateinit var volume: Spinner
    private var volumes = emptyList<StorageVolume>()
    private lateinit var verify: CheckBox
    private lateinit var sync: Button
    private lateinit var permission: Button
    private lateinit var status: TextView
    private var running: AtomicBoolean? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scroll = ScrollView(this)
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        scroll.addView(form)
        setContentView(scroll)
        address = field("Laptop address", prefs.getString("address", "").orEmpty(), "192.168.1.10:8787")
        pairing = field("Pairing code", prefs.getString("pairing", "").orEmpty(), "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
        }
        val storageLabel = label("Storage volume")
        volume = Spinner(this).apply {
            id = View.generateViewId()
            storageLabel.labelFor = id
            form.addView(this)
        }
        folder = field("Book folder on that volume", prefs.getString("folder", "Books").orEmpty(), "Books")
        permission = Button(this).apply {
            text = "Allow file access"
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")))
                } catch (_: ActivityNotFoundException) {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
            form.addView(this)
        }
        verify = CheckBox(this).apply {
            text = "Recheck previously synced files"
            form.addView(this)
        }
        sync = Button(this).apply {
            text = "Sync"
            setOnClickListener { if (running != null) running?.set(true) else startSync() }
            form.addView(this)
        }
        status = label(prefs.getString("lastResult", "").orEmpty())
        if (savedInstanceState == null) {
            val saved = prefs.getString("volume", null)
            showVolumes(saved, autoSelect = saved == null)
        } else {
            showVolumes(savedInstanceState.getString("volume"))
        }
    }

    override fun onResume() {
        super.onResume()
        permission.visibility = if (Environment.isExternalStorageManager()) View.GONE else View.VISIBLE
        showVolumes(selectedDirectory()?.toString())
    }

    private fun showVolumes(requested: String?, autoSelect: Boolean = false) {
        val mounted = getSystemService(StorageManager::class.java).storageVolumes.filter {
            it.state == Environment.MEDIA_MOUNTED && it.directory != null
        }
        if (volume.adapter != null && mounted == volumes) return
        volumes = mounted
        volume.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Select a storage volume") + volumes.map { it.getDescription(this) })
        val index = volumes.indexOfFirst { it.directory.toString() == requested }
        volume.setSelection(if (autoSelect && volumes.size == 1) 1 else index + 1)
        if (requested != null && index < 0) {
            status.text = "Storage volume unavailable. Select a volume before syncing."
        }
    }

    private fun selectedDirectory() = volumes.getOrNull(volume.selectedItemPosition - 1)?.directory

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("volume", selectedDirectory()?.toString())
    }

    override fun onStop() {
        running?.set(true)
        super.onStop()
    }

    private fun label(value: String) = TextView(this).apply {
        text = value
        form.addView(this)
    }

    private fun field(caption: String, value: String, placeholder: String): EditText {
        val label = label(caption)
        return EditText(this).apply {
            id = View.generateViewId()
            label.labelFor = id
            setSingleLine()
            setText(value)
            hint = placeholder
            form.addView(this)
        }
    }

    private fun startSync() {
        try {
            require(Environment.isExternalStorageManager()) { "Grant file access first" }
            val selected = selectedDirectory() ?: error("Select a mounted storage volume")
            val folderName = folder.text.toString()
            val parts = components(folderName)
            val manager = getSystemService(ConnectivityManager::class.java)
            val network = manager.activeNetwork ?: error("Connect to Wi-Fi first")
            require(manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                "Connect to Wi-Fi first"
            }
            val host = address.text.toString().trim()
            val code = pairing.text.toString().trim()
            val remote = Remote(host, code) { network.openConnection(it, Proxy.NO_PROXY) }
            val verifyAll = verify.isChecked
            val cancelled = AtomicBoolean()
            prefs.edit().putString("address", host).putString("pairing", code).putString("folder", folderName)
                .putString("volume", selected.toString()).apply()
            running = cancelled
            sync.text = "Cancel"
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            status.text = "Reading laptop manifest"
            worker.execute {
                val start = SystemClock.elapsedRealtime()
                val checkRunning = {
                    if (cancelled.get()) throw InterruptedIOException("Sync stopped. Tap Sync to resume.")
                }
                val result = try {
                    checkRunning()
                    val manifest = remote.manifest()
                    checkRunning()
                    var root = selected.toPath().toRealPath()
                    for (part in parts) root = directory(root, part)
                    var lastUpdate = 0L
                    val counts = Index(applicationContext).use { index ->
                        val (stage, records) = index.bind(root, manifest.library)
                        synchronize(root, stage, records, manifest, verifyAll, remote::blob, checkRunning) { path ->
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastUpdate >= 350) {
                                lastUpdate = now
                                runOnUiThread { status.text = path }
                            }
                        }
                    }
                    val seconds = (SystemClock.elapsedRealtime() - start) / 1000.0
                    "Downloaded ${counts.downloaded}, adopted ${counts.adopted}, removed ${counts.removed}" +
                        " in %.1f s".format(seconds)
                } catch (e: Exception) {
                    e.message ?: e.javaClass.simpleName
                }
                prefs.edit().putString("lastResult", result).apply()
                runOnUiThread {
                    running = null
                    if (!isDestroyed) {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        sync.text = "Sync"
                        status.text = result
                    }
                }
            }
        } catch (e: Exception) {
            status.text = e.message ?: e.javaClass.simpleName
        }
    }

    companion object {
        private val worker = Executors.newSingleThreadExecutor()
    }
}
