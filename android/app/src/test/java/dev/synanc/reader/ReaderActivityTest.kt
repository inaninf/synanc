package dev.synanc.reader

import android.app.AppOpsManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Environment
import android.os.Looper
import android.os.Process
import android.os.storage.StorageManager
import android.provider.Settings
import android.view.View
import android.view.View.MeasureSpec
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.shadows.StorageVolumeBuilder
import java.net.Proxy
import java.net.URL
import java.net.URLConnection
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ReaderActivityTest.LaptopNetwork::class])
class ReaderActivityTest {
    private val context = RuntimeEnvironment.getApplication()
    private val prefs = context.getSharedPreferences("reader", Context.MODE_PRIVATE)
    private val library = "0".repeat(32)
    private val emptyManifest = """{"version":1,"library":"$library","ignored":[],"files":[]}"""
    private val original = "127.0.0.1:18787"
    private val replacement = "127.0.0.1:18788"
    private lateinit var storage: Path
    private lateinit var laptop: LaptopNetwork

    @Implements(Network::class)
    class LaptopNetwork : ShadowNetwork() {
        lateinit var response: (URL) -> URLConnection

        @Implementation
        fun openConnection(url: URL, proxy: Proxy): URLConnection {
            check(proxy == Proxy.NO_PROXY) { "Unexpected proxy" }
            return response(url)
        }
    }

    @Suppress("DEPRECATION")
    @Before fun prepareReader() {
        val folder = ShadowEnvironment.addExternalDir("reader")
        storage = folder.toPath().toRealPath()
        val volume = StorageVolumeBuilder(
            "test", folder, "Reader", Process.myUserHandle(), Environment.MEDIA_MOUNTED,
        ).setIsPrimary(true).build()
        shadowOf(context.getSystemService(StorageManager::class.java)).addStorageVolume(volume)
        val manager = context.getSystemService(ConnectivityManager::class.java)
        // Replace any default network created before this test's Network shadow was installed.
        val info = ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI,
            0, true, android.net.NetworkInfo.State.CONNECTED,
        )
        shadowOf(manager).setActiveNetworkInfo(info)
        val network = requireNotNull(manager.activeNetwork)
        val wifi = ShadowNetworkCapabilities.newInstance()
        shadowOf(wifi).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(manager).setNetworkCapabilities(network, wifi)
        laptop = Shadow.extract(network)
        prefs.edit().putString("address", original).putString("pairing", "a".repeat(64))
            .putString("lastServerVersion", "0.2.0").commit()
    }

    private fun MainActivity.tap(id: Int) {
        val button = findViewById<View>(id)
        assertTrue(button.isShown && button.isEnabled)
        assertTrue(button.performClick())
    }

    private fun MainActivity.complete(id: Int): String {
        tap(id)
        return awaitResult()
    }

    private fun MainActivity.awaitResult(): String {
        // Pairing disables the address field. Sync replaces the form with the progress view.
        val address = findViewById<EditText>(R.id.address)
        val progress = findViewById<View>(R.id.run_progress)
        val status = findViewById<TextView>(R.id.status)
        repeat(1000) {
            shadowOf(Looper.getMainLooper()).idle()
            if (address.isEnabled && !progress.isShown) return status.text.toString()
            Thread.sleep(10)
        }
        error("Reader did not finish: ${status.text}")
    }

    @Test fun firstPairingOpensStorageSettingsAndSurvivesThePermissionRoundTrip() {
        prefs.edit().clear().commit()
        val card = ShadowEnvironment.addExternalDir("card")
        val second = StorageVolumeBuilder(
            "card", card, "SD card", Process.myUserHandle(), Environment.MEDIA_MOUNTED,
        ).build()
        shadowOf(context.getSystemService(StorageManager::class.java)).addStorageVolume(second)
        val ops = shadowOf(context.getSystemService(AppOpsManager::class.java))
        fun fileAccess(mode: Int) {
            ops.setMode("android:manage_external_storage", context.applicationInfo.uid, context.packageName, mode)
        }
        fileAccess(AppOpsManager.MODE_ERRORED)
        laptop.response = { ManifestResponse(it, emptyManifest) }
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val action = activity.findViewById<TextView>(R.id.sync)
            val code = activity.findViewById<EditText>(R.id.pairing)
            assertFalse(action.isShown)
            assertFalse(activity.findViewById<View>(R.id.settings).isShown)
            code.setText("123")
            assertTrue(activity.complete(R.id.pair).startsWith("Enter all eight digits"))
            activity.tap(R.id.change_method)
            assertTrue(code.text.isEmpty())
            activity.findViewById<EditText>(R.id.address).setText(original)
            code.setText("a".repeat(64))
            assertTrue(activity.complete(R.id.pair).startsWith("Paired."))
            assertTrue(activity.findViewById<View>(R.id.book_settings).isShown)
            assertFalse(code.isShown)
            val spinner = activity.findViewById<Spinner>(R.id.volume)
            assertEquals(0, spinner.selectedItemPosition)
            spinner.setSelection(2)
            activity.findViewById<EditText>(R.id.folder).setText("My books")
            assertEquals("Allow file access", action.text)
            activity.tap(R.id.sync)
            assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                shadowOf(activity).nextStartedActivity.action)
            controller.pause().stop()
            fileAccess(AppOpsManager.MODE_ALLOWED)
            controller.restart().start().resume()
            assertEquals("Sync", action.text)
            assertTrue(activity.complete(R.id.sync).startsWith("Downloaded 0,"))
            assertEquals("SD card / My books", activity.findViewById<TextView>(R.id.destination_summary).text)
            assertTrue(card.resolve("My books").isDirectory)
            assertFalse(storage.resolve("My books").toFile().exists())
        }
    }

    @Test fun overviewFollowsEditsAcrossRecreationWithoutReplacingTheSavedLaptop() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val originalScreen = controller.get()
            assertEquals(original, originalScreen.findViewById<TextView>(R.id.laptop_summary).text)
            assertEquals("Reader / Books", originalScreen.findViewById<TextView>(R.id.destination_summary).text)
            assertTrue(originalScreen.findViewById<View>(R.id.verify).isShown)
            assertFalse(originalScreen.findViewById<View>(R.id.address).isShown)
            originalScreen.tap(R.id.settings)
            assertFalse(originalScreen.findViewById<View>(R.id.summary).isShown)
            assertTrue(originalScreen.findViewById<View>(R.id.browse).isShown)
            originalScreen.findViewById<EditText>(R.id.address).setText(replacement)
            originalScreen.findViewById<EditText>(R.id.folder).setText("Library/Novels")
            originalScreen.findViewById<CheckBox>(R.id.verify).isChecked = true

            controller.recreate()
            val activity = controller.get()
            assertTrue(activity.findViewById<View>(R.id.book_settings).isShown)
            activity.tap(R.id.settings)
            assertEquals(replacement, activity.findViewById<TextView>(R.id.laptop_summary).text)
            assertEquals("Reader / Library/Novels", activity.findViewById<TextView>(R.id.destination_summary).text)
            assertTrue(activity.findViewById<CheckBox>(R.id.verify).isChecked)
            assertEquals(original, prefs.getString("address", null))
        }
    }

    @Test fun missingSavedCardRequiresExplicitChoiceEvenWithOneOtherVolume() {
        prefs.edit().putString("volume", "/storage/absent").commit()
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val destination = activity.findViewById<TextView>(R.id.destination_summary)
            val action = activity.findViewById<TextView>(R.id.sync)
            assertTrue(destination.text.contains("unavailable"))
            assertEquals("Choose storage", action.text)
            activity.tap(R.id.sync)
            val spinner = activity.findViewById<Spinner>(R.id.volume)
            assertTrue(spinner.isShown)
            assertEquals(0, spinner.selectedItemPosition)
            assertEquals("/storage/absent", prefs.getString("volume", null))
            spinner.setSelection(1)
            activity.tap(R.id.settings)
            assertEquals("Reader / Books", destination.text)
            assertEquals("Sync", action.text)
        }
    }

    @Test fun clearingASelectionDoesNotReportTheMountedVolumeAsMissing() {
        prefs.edit().putString("volume", storage.toString()).commit()
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.tap(R.id.settings)
            val spinner = activity.findViewById<Spinner>(R.id.volume)
            assertEquals(1, spinner.selectedItemPosition)
            spinner.setSelection(0)
            activity.tap(R.id.settings)
            assertEquals("Select a storage volume", activity.findViewById<TextView>(R.id.destination_summary).text)
            assertEquals("Choose storage", activity.findViewById<TextView>(R.id.sync).text)
        }
    }

    @Test fun returningWhileSyncStopsRechecksTheMountedVolumes() {
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        laptop.response = { url ->
            requested.countDown()
            check(release.await(10, SECONDS))
            ManifestResponse(url, emptyManifest)
        }
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.tap(R.id.sync)
            try {
                assertTrue(requested.await(10, SECONDS))
                controller.pause().stop()
                shadowOf(context.getSystemService(StorageManager::class.java)).resetStorageVolumeList()
                controller.restart().start().resume()
                assertTrue(activity.findViewById<View>(R.id.run_progress).isShown)
            } finally {
                release.countDown()
            }
            assertTrue(activity.awaitResult().startsWith("Sync stopped"))
            assertTrue(activity.findViewById<TextView>(R.id.destination_summary).text.contains("unavailable"))
            assertEquals("Choose storage", activity.findViewById<TextView>(R.id.sync).text)
            assertEquals(storage.toString(), prefs.getString("volume", null))
        }
    }

    @Config(qualifiers = "w632dp-h840dp-port-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun primaryActionsStayLegibleWhenTheReaderDropsTheButtonFill() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            fun checkAction(id: Int) {
                activity.assertFitsPortrait()
                val button = activity.findViewById<TextView>(id)
                assertTrue(button.isShown)
                // The Boox can omit the fill. The label must stay dark on the white page.
                assertTrue(button.text.toString(), Color.luminance(button.currentTextColor) < 0.05f)
                val image = Bitmap.createBitmap(button.width, button.height, Bitmap.Config.ARGB_8888)
                image.eraseColor(Color.WHITE)
                button.draw(Canvas(image))
                // Sample the normal button face beside the centered text.
                assertTrue(Color.luminance(image.getPixel(button.width / 8, button.height / 2)) > 0.7f)
            }
            checkAction(R.id.sync)
            activity.tap(R.id.settings)
            activity.tap(R.id.change_method)
            checkAction(R.id.pair)
        }
    }

    // Reserve 72 dp of portrait height for the system bars and exercise enlarged text.
    private fun MainActivity.assertFitsPortrait() {
        val scroll = findViewById<ScrollView>(R.id.scroll)
        scroll.setPadding(0, 0, 0, 0)
        scroll.measure(MeasureSpec.makeMeasureSpec(632, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(768, MeasureSpec.EXACTLY))
        scroll.layout(0, 0, 632, 768)
        assertFalse(scroll.canScrollVertically(1) || scroll.canScrollVertically(-1))
    }

    @Config(qualifiers = "w632dp-h840dp-port-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun progressShowsPendingFilesAndClearsWhenCancelledOrFinished() {
        RuntimeEnvironment.setFontScale(1.5f)
        val content = "new edition".toByteArray()
        val name = "Fiction/A long series of nested folders/Volume 5/The next book.epub"
        val item = book(name, content)
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        laptop.response = { url ->
            if (url.path == "/v1/manifest") {
                ManifestResponse(url, """{"version":1,"library":"$library","ignored":[],"files":[
                    {"path":"$name","sha256":"${item.sha256}","size":${item.size}}]}""")
            } else {
                check(url.path == "/v1/blobs/${item.sha256}")
                requested.countDown()
                check(release.await(10, SECONDS))
                object : TestConnection(url) {
                    override fun getResponseCode() = 200
                    override fun getInputStream() = content.inputStream()
                }
            }
        }

        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val status = activity.findViewById<TextView>(R.id.status)
            val file = activity.findViewById<TextView>(R.id.current_file)
            val meter = activity.findViewById<ProgressBar>(R.id.meter)
            val details = activity.findViewById<View>(R.id.details)
            val timings = activity.findViewById<TextView>(R.id.timings)
            activity.assertFitsPortrait()
            activity.tap(R.id.show_details)
            assertTrue(details.isShown)
            assertFalse(timings.isShown)
            activity.tap(R.id.sync)
            try {
                assertFalse(details.isShown)
                assertFalse(activity.findViewById<View>(R.id.sync).isShown)
                assertFalse(activity.findViewById<View>(R.id.settings).isShown)
                assertFalse(activity.findViewById<View>(R.id.summary).isShown)
                assertTrue(activity.findViewById<View>(R.id.cancel_sync).isShown)
                assertEquals("Preparing sync", activity.findViewById<TextView>(R.id.overall).text)
                assertEquals(0, meter.progress)
                activity.assertFitsPortrait()
                assertTrue(requested.await(10, SECONDS))
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(status.text.toString().startsWith("Syncing file 1 of 1\nElapsed"))
                assertTrue(file.isShown)
                assertTrue(meter.isShown)
                assertEquals(50, meter.progress)
                assertEquals("50% overall", activity.findViewById<TextView>(R.id.overall).text)
                assertEquals(name, file.text.toString())
                activity.assertFitsPortrait()
                activity.tap(R.id.cancel_sync)
                assertFalse(activity.findViewById<View>(R.id.cancel_sync).isEnabled)
            } finally {
                release.countDown()
            }
            assertEquals("Sync stopped. Tap Sync to resume.", activity.awaitResult())
            assertFalse(file.isShown)
            assertFalse(meter.isShown)
            assertFalse(details.isShown)
            activity.tap(R.id.show_details)
            assertTrue(timings.isShown)
            assertTrue(timings.text.contains("Manifest"))
            assertTrue(activity.complete(R.id.sync).startsWith("Downloaded 1,"))
            assertFalse(file.isShown)
            assertFalse(meter.isShown)
            assertEquals("", file.text.toString())
            assertTrue(activity.findViewById<View>(R.id.summary).isShown)
            activity.assertFitsPortrait()
            assertFalse(details.isShown)
            assertEquals(status.text.toString(), prefs.getString("lastResult", null))
            activity.tap(R.id.show_details)
            assertTrue(timings.text.contains("Download and staging"))
            assertFalse(timings.text.contains(name))
            activity.tap(R.id.show_details)
            assertFalse(timings.isShown)
            assertArrayEquals(content, storage.resolve("Books/$name").toFile().readBytes())
        }
    }

    @Test fun lastTimingsSurviveCancelledPairingAndInvalidInputButNotANewPairing() {
        laptop.response = { ManifestResponse(it, emptyManifest) }
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val result = activity.complete(R.id.sync)
            assertTrue(result, result.startsWith("Downloaded 0,"))
            activity.tap(R.id.show_details)
            val timings = activity.findViewById<TextView>(R.id.timings)
            val originalTimings = timings.text.toString()
            assertTrue(timings.isShown)
            activity.tap(R.id.settings)
            activity.tap(R.id.change_method)
            assertFalse(timings.isShown)
            activity.tap(R.id.cancel_pairing)
            activity.tap(R.id.show_details)
            assertEquals(result, activity.findViewById<TextView>(R.id.status).text)
            assertTrue(timings.isShown)
            assertEquals(originalTimings, timings.text.toString())
            activity.findViewById<EditText>(R.id.folder).setText("../invalid")
            activity.tap(R.id.sync)
            assertTrue(timings.isShown)
            assertEquals(originalTimings, timings.text.toString())

            activity.tap(R.id.change_method)
            activity.tap(R.id.change_method)
            activity.findViewById<EditText>(R.id.address).setText(replacement)
            activity.findViewById<EditText>(R.id.pairing).setText("b".repeat(64))
            assertTrue(activity.complete(R.id.pair).startsWith("Paired."))
            activity.tap(R.id.show_details)
            assertFalse(timings.isShown)
            assertFalse(prefs.contains("lastResult"))
        }
    }

    @Test fun onlyCompatibleManifestsCanReplaceAnExistingPairing() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val address = activity.findViewById<EditText>(R.id.address)
            val versions = activity.findViewById<TextView>(R.id.versions)
            activity.tap(R.id.settings)
            fun pair(
                credential: String, version: Int, release: String? = null, http: Int = 200, files: String = "[]",
            ): String {
                activity.tap(R.id.change_method)
                activity.tap(R.id.change_method)
                address.setText(replacement)
                activity.findViewById<EditText>(R.id.pairing).setText(credential)
                val json = JSONObject("""{"version":$version,"library":"$library","files":$files,"ignored":[]}""")
                json.put("server_version", release)
                laptop.response = {
                    check(it.toString() == "https://$replacement/v1/manifest") { "Unexpected pairing request" }
                    ManifestResponse(it, json.toString(), http, if (http == 200) null else "2")
                }
                return activity.complete(R.id.pair)
            }

            fun checkSavedPairing() {
                assertEquals(original, prefs.getString("address", null))
                assertTrue(prefs.getString("pairing", null) == "a".repeat(64))
                assertEquals("0.2.0", prefs.getString("lastServerVersion", null))
                activity.tap(R.id.cancel_pairing)
                assertEquals(original, address.text.toString())
                assertTrue(versions.text.contains("Last server 0.2.0"))
            }
            for (http in listOf(200, 406, 401)) {
                val message = pair("b".repeat(64), 2, http = http)
                val expected = if (http == 401) "Check the pairing" else "Update synanc on this reader"
                assertTrue(message, message.startsWith(expected))
                checkSavedPairing()
            }
            for ((path, digest) in listOf("name" to "oops", "../escape" to "a".repeat(64))) {
                pair("b".repeat(64), 1, files = """[{"path":"$path","size":0,"sha256":"$digest"}]""")
                checkSavedPairing()
            }
            for (paths in listOf(listOf("A?", "A\uff1f"), listOf(":".repeat(86)))) {
                val files = paths.joinToString(",", "[", "]") {
                    """{"path":"$it","size":0,"sha256":"${"a".repeat(64)}"}"""
                }
                pair("b".repeat(64), 1, files = files)
                checkSavedPairing()
            }

            pair("b".repeat(64), 1, release = "5.1.0")
            assertTrue(activity.findViewById<View>(R.id.book_settings).isShown)
            assertTrue(activity.findViewById<View>(R.id.sync).isShown)
            assertEquals(replacement, prefs.getString("address", null))
            assertTrue(prefs.getString("pairing", null) == "b".repeat(64))
            assertEquals("5.1.0", prefs.getString("lastServerVersion", null))
            assertTrue(versions.text.contains("Last server 5.1.0"))

            pair("c".repeat(64), 1)
            assertTrue(prefs.getString("pairing", null) == "c".repeat(64))
            assertFalse(prefs.contains("lastServerVersion"))
            assertFalse(versions.text.contains("Last server"))
        }
    }

    @Test fun rejectFutureSnapshotBeforeRecoveringThePendingBookThenRetry() =
        rejectBeforeRecovery("""{"version":2,"library":"$library","files":[],"ignored":[]}""", future = true)

    @Test fun malformedIgnoredNamesCannotAuthorizeRemovals() =
        rejectBeforeRecovery("""{"version":1,"library":"$library","files":[],"ignored":["../outside"]}""")

    @Test fun nonStringIgnoredNamesCannotAuthorizeRemovals() =
        rejectBeforeRecovery("""{"version":1,"library":"$library","files":[],"ignored":[false]}""")

    @Test fun duplicateFileListsCannotAuthorizeRemovals() =
        rejectBeforeRecovery("""{"version":1,"library":"$library","files":[],"files":[],"ignored":[]}""")

    @Test fun missingFileListCannotAuthorizeRemovals() =
        rejectBeforeRecovery("""{"version":1,"library":"$library","ignored":[]}""")

    @Test fun missingIgnoredListCannotAuthorizeRemovals() =
        rejectBeforeRecovery("""{"version":1,"library":"$library","files":[]}""")

    @Test fun malformedOptionalFieldsCannotAuthorizeRemovals() {
        val broken = "invalid\nstring"
        rejectBeforeRecovery("""{"version":1,"library":"$library","files":[],"ignored":[],"extra":["$broken"]}""")
    }

    @Test fun fractionalFileSizesCannotAuthorizeRemovals() {
        val digest = book("empty", byteArrayOf()).sha256
        val entry = """{"path":"empty","size":0.25,"sha256":"$digest"}"""
        rejectBeforeRecovery("""{"version":1,"library":"$library","files":[$entry],"ignored":[]}""")
    }

    private fun rejectBeforeRecovery(snapshot: String, future: Boolean = false) {
        val managed = book("before", "old".toByteArray())
        val pending = book("add", "added".toByteArray())
        val books = storage.resolve("Books").toFile()
        Index(context).use { index ->
            val records = index.bind(storage, "Books", library).records
            books.resolve("before").writeText("old")
            books.resolve("notes").writeText("mine")
            books.resolve("empty").writeText("")
            records.record(managed)
            records.planCreations(listOf(pending.path))
            records.pending = PendingAddition(pending)
            books.resolve("add").writeText("added")
        }

        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.tap(R.id.settings)
            activity.findViewById<EditText>(R.id.address).setText(replacement)
            activity.tap(R.id.settings)
            assertEquals(replacement, activity.findViewById<TextView>(R.id.laptop_summary).text)
            laptop.response = {
                check(it.toString() == "https://$replacement/v1/manifest") { "Unexpected sync request" }
                ManifestResponse(it, snapshot)
            }
            val failure = activity.complete(R.id.sync)
            if (future) assertTrue(failure, failure.startsWith("Update synanc on this reader"))
            assertEquals(original, prefs.getString("address", null))
            assertTrue(prefs.getString("pairing", null) == "a".repeat(64))
            assertEquals("0.2.0", prefs.getString("lastServerVersion", null))
            assertEquals("old", books.resolve("before").readText())
            assertEquals("added", books.resolve("add").readText())
            assertEquals("mine", books.resolve("notes").readText())
            Index(context).use { index ->
                val records = index.bind(storage, "Books", library).records
                assertEquals(PendingAddition(pending), records.pending)
                assertEquals(setOf(PlannedCreation(pending.path)), records.plannedCreations())
                assertEquals(mapOf(managed.path to managed.sha256), records.entries())
            }
        }

        laptop.response = {
            check(it.toString() == "https://$original/v1/manifest") { "Lost the previous laptop address" }
            ManifestResponse(it, """{"version":1,"library":"$library","ignored":[],"files":[
                {"path":"add","sha256":"${pending.sha256}","size":5}]}""")
        }
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            controller.get().complete(R.id.sync)
            assertFalse(books.resolve("before").exists())
            assertEquals("added", books.resolve("add").readText())
            assertEquals("mine", books.resolve("notes").readText())
            Index(context).use { index ->
                val records = index.bind(storage, "Books", library).records
                assertNull(records.pending)
                assertTrue(records.plannedCreations().isEmpty())
                assertEquals(mapOf(pending.path to pending.sha256), records.entries())
            }
        }
    }
}
