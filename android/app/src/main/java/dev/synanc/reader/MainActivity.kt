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
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.ScrollView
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
    private lateinit var scroll: ScrollView
    private lateinit var settings: Button
    private lateinit var sync: Button
    private lateinit var cancel: Button
    private lateinit var status: TextView
    private lateinit var timingsText: TextView
    private var editing = false
    private var detailsOpen = false
    private var activeSync: Remote? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.reader)
        scroll = findViewById(R.id.scroll)
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        volume = findViewById(R.id.volume)
        folder = findViewById(R.id.folder)
        verify = findViewById(R.id.verify)
        findViewById<CheckBox>(R.id.volume_paging).apply {
            isChecked = prefs.getBoolean(VOLUME_PAGING, false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(VOLUME_PAGING, checked).apply()
            }
        }
        settings = findViewById(R.id.settings)
        sync = findViewById(R.id.sync)
        cancel = findViewById(R.id.cancel_sync)
        status = findViewById(R.id.status)
        timingsText = findViewById(R.id.timings)
        laptop = LaptopPanel(this, prefs, worker, ::wifi) {
            if (laptop.paired) restoreLastResult()
            showSettings(laptop.paired)
        }
        folder.setText(prefs.getString("folder", "Books"))
        if (laptop.paired) {
            restoreLastResult()
            editing = savedInstanceState?.getBoolean("editing") == true
            savedInstanceState?.getString("address")?.let { findViewById<EditText>(R.id.address).setText(it) }
        }
        settings.setOnClickListener { showSettings(!editing) }
        findViewById<Button>(R.id.show_details).setOnClickListener { toggleDetails() }
        cancel.setOnClickListener { cancelSync() }
        sync.setOnClickListener {
            if (activeSync != null) return@setOnClickListener
            window.insetsController?.hide(WindowInsets.Type.ime())
            when (syncAction()) {
                SyncAction.GrantAccess -> requestFileAccess()
                SyncAction.ChooseStorage -> showSettings(true)
                SyncAction.Sync -> startSync()
            }
        }
        if (savedInstanceState == null) {
            val saved = prefs.getString("volume", null)
            showVolumes(saved, autoSelect = saved == null)
        } else {
            showVolumes(savedInstanceState.getString("volume"))
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        showVolumes(selectedVolume()?.directory?.toString())
        if (activeSync == null) render()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handled = scroll.handlePageKey(event, prefs.getBoolean(VOLUME_PAGING, false)) {
            scroll.scrollBy(0, it)
        }
        return handled || super.dispatchKeyEvent(event)
    }

    private fun restoreLastResult() {
        val result = prefs.getString("lastResult", null)
        status.text = result
        if (result == null) timingsText.text = ""
    }

    private fun showVersions() {
        val reader = getString(
            R.string.reader_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, SYNC_PROTOCOL,
        )
        val server = prefs.getString("lastServerVersion", null)
        findViewById<TextView>(R.id.versions).text =
            if (server == null) reader else reader + "\n" + getString(R.string.last_server, server)
    }

    private fun showSettings(open: Boolean) {
        window.insetsController?.hide(WindowInsets.Type.ime())
        editing = open
        detailsOpen = false
        render()
        scroll.scrollTo(0, 0)
    }

    private fun toggleDetails() {
        detailsOpen = !detailsOpen
        render()
        if (!detailsOpen) return
        val details = findViewById<View>(R.id.details)
        // The hidden panel has no bounds until the next layout.
        details.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                details.viewTreeObserver.removeOnPreDrawListener(this)
                if (details.isShown) {
                    details.requestRectangleOnScreen(Rect(0, 0, details.width, details.height), true)
                }
                return true
            }
        })
    }

    private fun render() {
        val running = activeSync != null
        val ready = laptop.paired && !running
        val setup = !running && (!laptop.paired || editing)
        fun show(id: Int, visible: Boolean) {
            findViewById<View>(id).visibility = if (visible) View.VISIBLE else View.GONE
        }
        show(R.id.settings, ready)
        show(R.id.laptop_panel, setup)
        show(R.id.summary, ready && !editing)
        show(R.id.book_settings, ready && editing)
        show(R.id.volume_paging, setup)
        show(R.id.verify, ready)
        show(R.id.sync, ready)
        show(R.id.run_progress, running)
        show(R.id.cancel_sync, running)
        show(R.id.show_details, ready)
        show(R.id.details, !running && (!laptop.paired || detailsOpen))
        show(R.id.timings, ready && timingsText.text.isNotEmpty())
        status.minLines = if (running) 3 else 1
        status.textSize = if (running) 20f else 18f
        status.hint = null
        if (running) return
        showVersions()
        if (ready) renderReady()
    }

    private enum class SyncAction(val label: Int) {
        GrantAccess(R.string.permission), ChooseStorage(R.string.choose_storage), Sync(R.string.sync)
    }

    private fun syncAction() = when {
        !Environment.isExternalStorageManager() -> SyncAction.GrantAccess
        !editing && selectedVolume() == null -> SyncAction.ChooseStorage
        else -> SyncAction.Sync
    }

    private fun renderReady() {
        settings.setText(if (editing) R.string.done else R.string.settings)
        findViewById<Button>(R.id.show_details)
            .setText(if (detailsOpen) R.string.hide_details else R.string.show_details)
        if (!editing) {
            val selected = selectedVolume()
            val saved = prefs.getString("volume", null)
            findViewById<TextView>(R.id.laptop_summary).text = laptop.host
            findViewById<TextView>(R.id.destination_summary).text = when {
                selected != null -> getString(R.string.folder_summary, selected.getDescription(this), folder.text)
                saved != null && volumes.none { it.directory.toString() == saved } ->
                    getString(R.string.missing_volume)
                else -> getString(R.string.select_volume)
            }
        }
        val action = syncAction()
        sync.setText(action.label)
        if (action == SyncAction.GrantAccess) {
            status.text = ""
            status.setHint(R.string.permission_reason)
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
    }

    private fun selectedVolume() = volumes.getOrNull(volume.selectedItemPosition - 1)

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("volume", selectedVolume()?.directory?.toString())
        if (laptop.paired) {
            outState.putBoolean("editing", editing)
            outState.putString("address", laptop.host)
        }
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
        cancel.setText(R.string.stopping)
        cancel.isEnabled = false
    }

    private fun showProgress(remote: Remote, message: String, item: Progress) {
        if (isDestroyed || remote.cancelled || activeSync !== remote) return
        status.text = message
        findViewById<ProgressBar>(R.id.meter).progress = item.overallPercent
        findViewById<TextView>(R.id.overall).text = getString(R.string.overall, item.overallPercent)
        val file = findViewById<TextView>(R.id.current_file)
        file.text = item.path
        file.visibility = View.VISIBLE
    }

    private fun beginProgress(remote: Remote) {
        activeSync = remote
        editing = false
        detailsOpen = false
        timingsText.text = ""
        cancel.isEnabled = true
        cancel.setText(R.string.cancel)
        findViewById<ProgressBar>(R.id.meter).progress = 0
        findViewById<TextView>(R.id.overall).setText(R.string.preparing)
        findViewById<View>(R.id.current_file).visibility = View.INVISIBLE
        status.setText(R.string.loading)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        render()
        scroll.scrollTo(0, 0)
    }

    private fun finishProgress(result: String, timings: SyncTimings) {
        activeSync = null
        if (isDestroyed) return
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        findViewById<TextView>(R.id.current_file).apply {
            visibility = View.GONE
            text = ""
        }
        status.text = result
        timingsText.text = formatTimings(timings)
        render()
        scroll.scrollTo(0, 0)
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
            val selected = selectedVolume()?.directory ?: error("Select a mounted storage volume")
            val folderName = folder.text.toString()
            components(folderName)
            val network = wifi() ?: return status.setText(R.string.wifi_required)
            val host = laptop.host
            val code = requireNotNull(prefs.getString("pairing", null))
            val remote = Remote(host, code) { network.openConnection(it, Proxy.NO_PROXY) }
            val verifyAll = verify.isChecked
            val timings = SyncTimings()
            prefs.edit().putString("folder", folderName)
                .putString("volume", selected.toString()).apply()
            beginProgress(remote)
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
                runOnUiThread { finishProgress(result, timings) }
            }
        } catch (e: Exception) {
            status.text = e.message ?: e.javaClass.simpleName
        }
    }

    companion object {
        private val worker = Executors.newSingleThreadExecutor()
    }
}
