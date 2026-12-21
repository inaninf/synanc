package dev.synanc.reader

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import java.io.InterruptedIOException
import java.net.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("reader", MODE_PRIVATE) }
    private lateinit var address: EditText
    private lateinit var browse: Button
    private var nearby: NearbyLaptops? = null
    private lateinit var pairing: EditText
    private lateinit var folder: EditText
    private lateinit var volume: Spinner
    private var volumes = emptyList<StorageVolume>()
    private lateinit var verify: CheckBox
    private lateinit var sync: Button
    private lateinit var status: TextView
    private var cancelRequested: AtomicBoolean? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.reader)
        findViewById<View>(R.id.scroll).setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        address = findViewById(R.id.address)
        browse = findViewById(R.id.browse)
        browse.setOnClickListener { browseLaptops() }
        pairing = findViewById(R.id.pairing)
        volume = findViewById(R.id.volume)
        folder = findViewById(R.id.folder)
        verify = findViewById(R.id.verify)
        sync = findViewById(R.id.sync)
        status = findViewById(R.id.status)
        address.setText(prefs.getString("address", ""))
        pairing.setText(prefs.getString("pairing", ""))
        folder.setText(prefs.getString("folder", "Books"))
        status.text = prefs.getString("lastResult", "")
        sync.setOnClickListener {
            window.insetsController?.hide(WindowInsets.Type.ime())
            when {
                cancelRequested != null -> cancelSync()
                !Environment.isExternalStorageManager() -> requestFileAccess()
                else -> startSync()
            }
        }
        if (savedInstanceState == null) {
            val saved = prefs.getString("volume", null)
            showVolumes(saved, autoSelect = saved == null)
        } else {
            showVolumes(savedInstanceState.getString("volume"))
        }
    }

    override fun onResume() {
        super.onResume()
        if (cancelRequested == null) {
            val allowed = Environment.isExternalStorageManager()
            sync.setText(if (allowed) R.string.sync else R.string.permission)
            if (!allowed) status.text = ""
            status.hint = if (allowed) null else getString(R.string.permission_reason)
        }
        showVolumes(selectedDirectory()?.toString())
    }

    private fun showVolumes(requested: String?, autoSelect: Boolean = false) {
        val mounted = getSystemService(StorageManager::class.java).storageVolumes.filter {
            it.state == Environment.MEDIA_MOUNTED && it.directory != null
        }
        if (volume.adapter != null && mounted == volumes) return
        volumes = mounted
        val choices = listOf(getString(R.string.select_volume)) + volumes.map { it.getDescription(this) }
        volume.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, choices).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        val index = volumes.indexOfFirst { it.directory.toString() == requested }
        volume.setSelection(if (autoSelect && volumes.size == 1) 1 else index + 1)
        if (requested != null && index < 0) {
            status.setText(R.string.missing_volume)
        }
    }

    private fun selectedDirectory() = volumes.getOrNull(volume.selectedItemPosition - 1)?.directory

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("volume", selectedDirectory()?.toString())
    }

    override fun onPause() {
        nearby?.dismiss()
        nearby = null
        super.onPause()
    }

    override fun onStop() {
        cancelSync()
        super.onStop()
    }

    private fun requestFileAccess() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")))
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    private fun cancelSync() {
        val flag = cancelRequested ?: return
        flag.set(true)
        sync.setText(R.string.stopping)
        sync.isEnabled = false
    }

    private fun setEditingEnabled(enabled: Boolean) {
        for (field in listOf(address, browse, pairing, volume, folder, verify)) field.isEnabled = enabled
    }

    private fun wifi(): Network? {
        val manager = getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork ?: return null
        return network.takeIf {
            manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    private fun browseLaptops() {
        window.insetsController?.hide(WindowInsets.Type.ime())
        val network = wifi() ?: return status.setText(R.string.wifi_required)
        status.text = ""
        nearby = NearbyLaptops(this, network) { selected ->
            address.setText(selected)
            address.setSelection(selected.length)
            if (pairing.text.isEmpty()) pairing.requestFocus()
        }.also { it.show() }
    }

    private fun startSync() {
        try {
            val selected = selectedDirectory() ?: error("Select a mounted storage volume")
            val folderName = folder.text.toString()
            val parts = components(folderName)
            val network = wifi() ?: return status.setText(R.string.wifi_required)
            val host = address.text.toString().trim()
            val code = pairing.text.toString().trim()
            val remote = Remote(host, code) { network.openConnection(it, Proxy.NO_PROXY) }
            val verifyAll = verify.isChecked
            val cancelled = AtomicBoolean()
            prefs.edit().putString("address", host).putString("pairing", code).putString("folder", folderName)
                .putString("volume", selected.toString()).apply()
            cancelRequested = cancelled
            setEditingEnabled(false)
            sync.setText(R.string.cancel)
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            status.setText(R.string.loading)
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
                    for (part in parts) root = ensureDirectory(root, part)
                    var lastUpdate = 0L
                    val counts = Index(applicationContext).use { index ->
                        val destination = index.bind(root, manifest.library)
                        destination.synchronize(manifest, verifyAll, remote::blob, checkRunning) { progress ->
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastUpdate >= 1000) {
                                lastUpdate = now
                                val message = if (progress.totalMoves > 0) {
                                    getString(R.string.moving, progress.position, progress.totalMoves, progress.path)
                                } else {
                                    getString(R.string.progress, progress.position, manifest.files.size, progress.path)
                                }
                                runOnUiThread { status.text = message }
                            }
                        }
                    }
                    val seconds = (SystemClock.elapsedRealtime() - start) / 1000.0
                    getString(R.string.result, counts.downloaded, counts.adopted, counts.moved,
                        counts.removed, seconds)
                } catch (e: Exception) {
                    e.message ?: e.javaClass.simpleName
                }
                prefs.edit().putString("lastResult", result).apply()
                runOnUiThread {
                    cancelRequested = null
                    if (!isDestroyed) {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        setEditingEnabled(true)
                        sync.isEnabled = true
                        sync.setText(R.string.sync)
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
