package dev.synanc.reader

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import android.os.Environment
import java.io.File
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

private const val NOTES = "Fiction/Shelf 0/Book 0.sdr/notes.txt"

// Each invocation starts a new process. Only the probe's private preferences,
// SQLite index and disposable external files carry over to the next sync.
class SyncProbe : Instrumentation() {
    private lateinit var args: Bundle

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        args = arguments
        start()
    }

    override fun onStart() {
        val report = Bundle()
        try {
            runSync(report)
        } catch (error: Exception) {
            val frame = error.stackTrace.firstOrNull { it.className.startsWith("dev.synanc.") }
            report.putString("failure", "${error.javaClass.simpleName} at $frame")
        }
        finish(if (report.containsKey("failure")) Activity.RESULT_CANCELED else Activity.RESULT_OK, report)
    }

    private fun argument(key: String) = requireNotNull(args.getString(key))

    private fun runSync(report: Bundle) {
        val context = targetContext
        val storage = argument("storage")
        fun mounted(dir: File) = Environment.getExternalStorageState(dir) == Environment.MEDIA_MOUNTED
        val directory = when (storage) {
            "primary" -> context.getExternalFilesDir(null)?.takeIf(::mounted)
            "removable" -> context.getExternalFilesDirs(null).filterNotNull().firstOrNull {
                mounted(it) && Environment.isExternalStorageRemovable(it)
            }
            else -> error("Unknown storage")
        }
        if (directory == null) {
            report.putString("failure", "No mounted $storage storage")
            return
        }
        val volume = directory.toPath().toRealPath()
        val folder = "Synthetic"
        val root = volume.resolve(folder)
        val prefs = context.getSharedPreferences("probe", Context.MODE_PRIVATE)
        val phase = argument("phase")
        if (phase == "adopt") {
            Files.createDirectory(root)
            val laptop = Socket(Proxy.NO_PROXY).use {
                PairingSocket(it).receive(argument("address"), argument("digits"), InetAddress::getAllByName)
            }
            check(prefs.edit().putString("address", laptop.address).putString("pairing", laptop.credential)
                .putString("root", root.toString()).commit())
            seed(root, argument("books").toInt())
        }
        check(prefs.getString("root", null) == root.toString() && attributes(root)?.isDirectory == true)
        val remote = Remote(requireNotNull(prefs.getString("address", null)),
            requireNotNull(prefs.getString("pairing", null))) { it.openConnection(Proxy.NO_PROXY) }
        val timings = SyncTimings()
        val manifest = remote.manifest(timings)
        Index(context).use { index ->
            val destination = index.bind(volume, folder, manifest.library, timings)
            val counts = sync(destination, manifest, remote, timings, phase == "stop")
            report.putInt("downloaded", counts.downloaded)
            report.putInt("adopted", counts.adopted)
            report.putInt("removed", counts.removed)
            report.putInt("moved", counts.moved)
            report.putLong("verified", timings.verifiedBytes)
            report.putLong("received", timings.downloadedBytes)
            for (step in Step.entries) report.putLong(step.name, timings.millis(step))
            // Keep the independent audit out of the sync timings.
            report.putString("tree", verifyTree(destination))
        }
    }

    private fun seed(root: Path, books: Int) {
        require(books in 1..5000)
        repeat(books) { i ->
            val file = root.resolve("Fiction/Shelf ${i % 10}/Book $i.epub")
            Files.createDirectories(file.parent)
            Files.write(file, "book $i".padEnd(1024, '.').toByteArray())
        }
        val notes = root.resolve(NOTES)
        Files.createDirectories(notes.parent)
        Files.write(notes, "reader note".toByteArray())
    }

    private fun sync(
        destination: Destination,
        manifest: Manifest,
        remote: Remote,
        timings: SyncTimings,
        stop: Boolean,
    ): Counts {
        fun checkRunning() {
            if (stop && timings.downloadedBytes > 0) remote.cancel()
            remote.checkRunning()
        }
        try {
            val counts = destination.synchronize(manifest, false, remote::blob, ::checkRunning, {})
            check(!stop)
            return counts
        } catch (e: InterruptedIOException) {
            if (!stop || !remote.cancelled) throw e
            return Counts()
        }
    }

    private fun verifyTree(destination: Destination): String {
        check(destination.records.pending == null && destination.records.plannedCreations().isEmpty())
        check(Files.list(destination.stage).use { !it.findAny().isPresent })
        val files = sortedMapOf<String, String>()
        Files.walk(destination.root).use { paths ->
            paths.forEach { path ->
                val attrs = requireNotNull(attributes(path))
                if (attrs.isDirectory) return@forEach
                check(attrs.isRegularFile && attrs.size() <= 1024 * 1024)
                val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))
                files[destination.root.relativize(path).toString()] = hex(digest)
            }
        }
        check(files - NOTES == destination.records.entries())
        val digest = MessageDigest.getInstance("SHA-256")
        for ((name, hash) in files) digest.update("$hash $name\n".toByteArray())
        return hex(digest.digest())
    }
}
