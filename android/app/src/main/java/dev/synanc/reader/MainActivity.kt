package dev.synanc.reader

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Rect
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
import android.text.format.Formatter
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import java.net.Proxy
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("reader", MODE_PRIVATE) }
    private lateinit var laptop: LaptopPanel
    private lateinit var folder: EditText
    private lateinit var volume: Spinner
    private var volumes = emptyList<StorageVolume>()
    private lateinit var verify: CheckBox
    private lateinit var showTimings: CheckBox
    private lateinit var sync: Button
    private lateinit var status: TextView
    private var activeSync: Remote? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.reader)
        findViewById<View>(R.id.scroll).setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        volume = findViewById(R.id.volume)
        folder = findViewById(R.id.folder)
        verify = findViewById(R.id.verify)
        showTimings = findViewById(R.id.timings)
        sync = findViewById(R.id.sync)
        status = findViewById(R.id.status)
        laptop = LaptopPanel(this, prefs, worker, ::wifi, ::showSyncSettings)
        folder.setText(prefs.getString("folder", "Books"))
        if (laptop.paired) status.text = prefs.getString("lastResult", "")
        sync.setOnClickListener {
            window.insetsController?.hide(WindowInsets.Type.ime())
            when {
                activeSync != null -> cancelSync()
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
        if (activeSync == null && laptop.paired) {
            showSyncSettings(true)
        }
        showVolumes(selectedDirectory()?.toString())
    }

    private fun showVersions() {
        val reader = getString(
            R.string.reader_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, SYNC_PROTOCOL,
        )
        val server = prefs.getString("lastServerVersion", null)
        findViewById<TextView>(R.id.versions).text =
            if (server == null) reader else reader + "\n" + getString(R.string.last_server, server)
    }

    private fun showSyncSettings(visible: Boolean) {
        showVersions()
        findViewById<View>(R.id.book_settings).visibility = if (visible) View.VISIBLE else View.GONE
        status.hint = null
        if (visible) {
            val allowed = Environment.isExternalStorageManager()
            sync.setText(if (allowed) R.string.sync else R.string.permission)
            if (!allowed) status.text = ""
            status.hint = if (allowed) null else getString(R.string.permission_reason)
        }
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
        if (laptop.paired && requested != null && index < 0) {
            status.setText(R.string.missing_volume)
        }
    }

    private fun selectedDirectory() = volumes.getOrNull(volume.selectedItemPosition - 1)?.directory

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("volume", selectedDirectory()?.toString())
    }

    override fun onPause() {
        laptop.stop()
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
        val remote = activeSync ?: return
        remote.cancel()
        sync.setText(R.string.stopping)
        sync.isEnabled = false
    }

    private fun showProgress(remote: Remote, message: String, item: Progress) {
        if (isDestroyed || remote.cancelled || activeSync !== remote) return
        status.text = message
        findViewById<ProgressBar>(R.id.meter).progress = item.overallPercent
        findViewById<TextView>(R.id.overall).text = getString(R.string.overall, item.overallPercent)
        val file = findViewById<TextView>(R.id.current_file)
        file.text = item.path
        if (file.visibility == View.VISIBLE) return
        findViewById<View>(R.id.run_progress).visibility = View.VISIBLE
        file.visibility = View.VISIBLE
        file.post {
            if (activeSync === remote) file.requestRectangleOnScreen(Rect(0, 0, file.width, file.height))
        }
    }

    private fun setEditingEnabled(enabled: Boolean) {
        laptop.setEditingEnabled(enabled)
        for (field in listOf(volume, folder, verify, showTimings)) field.isEnabled = enabled
    }

    private fun wifi(): Network? {
        val manager = getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork ?: return null
        return network.takeIf {
            manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    private fun formatTimings(timings: SyncTimings): String {
        val verified = Formatter.formatShortFileSize(this, timings.verifiedBytes)
        val downloaded = Formatter.formatShortFileSize(this, timings.downloadedBytes)
        return listOf(
            getString(R.string.time_manifest, timings.millis(Step.MANIFEST)),
            getString(R.string.time_verify, timings.millis(Step.VERIFY), verified),
            getString(R.string.time_download, timings.millis(Step.DOWNLOAD), downloaded),
            getString(R.string.time_files, timings.millis(Step.FILES)),
            getString(R.string.time_index, timings.millis(Step.INDEX)),
        ).joinToString("\n")
    }

    private fun startSync() {
        try {
            val selected = selectedDirectory() ?: error("Select a mounted storage volume")
            val folderName = folder.text.toString()
            components(folderName)
            val network = wifi() ?: return status.setText(R.string.wifi_required)
            val host = laptop.host
            val code = requireNotNull(prefs.getString("pairing", null))
            val remote = Remote(host, code) { network.openConnection(it, Proxy.NO_PROXY) }
            val verifyAll = verify.isChecked
            val includeTimings = showTimings.isChecked
            val timings = SyncTimings()
            prefs.edit().putString("folder", folderName)
                .putString("volume", selected.toString()).apply()
            activeSync = remote
            setEditingEnabled(false)
            sync.setText(R.string.cancel)
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            status.setText(R.string.loading)
            worker.execute {
                val start = SystemClock.elapsedRealtime()
                val result = try {
                    val manifest = remote.manifest(timings)
                    remote.checkRunning()
                    prefs.edit().putString("address", host)
                        .putString("lastServerVersion", manifest.serverVersion).apply()
                    val storage = selected.toPath().toRealPath()
                    val progress = ReaderProgress(this, timings, start, report = remote::report) { message, item ->
                        runOnUiThread { showProgress(remote, message, item) }
                    }
                    val counts = Index(applicationContext).use { index ->
                        val destination = index.bind(storage, folderName, manifest.library, timings)
                        destination.synchronize(manifest, verifyAll, remote::blob, {
                            remote.checkRunning()
                            progress.refresh()
                        }, progress::begin)
                    }
                    val elapsed = SystemClock.elapsedRealtime() - start
                    remote.report(SyncReport("complete", elapsed))
                    getString(R.string.result, counts.downloaded, counts.adopted, counts.moved,
                        counts.removed, elapsed / 1000.0)
                } catch (e: Exception) {
                    val phase = if (remote.cancelled) "stopped" else "failed"
                    remote.report(SyncReport(phase, SystemClock.elapsedRealtime() - start))
                    if (remote.cancelled) getString(R.string.stopped) else e.message ?: e.javaClass.simpleName
                }
                prefs.edit().putString("lastResult", result).apply()
                runOnUiThread {
                    activeSync = null
                    if (!isDestroyed) {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        setEditingEnabled(true)
                        sync.isEnabled = true
                        sync.setText(R.string.sync)
                        showVersions()
                        findViewById<View>(R.id.run_progress).visibility = View.GONE
                        findViewById<TextView>(R.id.current_file).apply {
                            visibility = View.GONE
                            text = ""
                        }
                        status.text = if (includeTimings) "$result\n\n${formatTimings(timings)}" else result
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
