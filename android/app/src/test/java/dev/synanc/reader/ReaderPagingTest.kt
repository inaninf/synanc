package dev.synanc.reader

import android.content.Context
import android.net.nsd.NsdServiceInfo
import android.view.KeyEvent
import android.view.View
import android.view.View.MeasureSpec
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.ScrollView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-port-mdpi")
class ReaderPagingTest {
    private fun View.layoutPage() {
        measure(MeasureSpec.makeMeasureSpec(360, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(320, MeasureSpec.EXACTLY))
        layout(0, 0, 360, 320)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun pairingAddressIncludesThePortWithLargeText() {
        RuntimeEnvironment.setFontScale(1.5f)
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val address = activity.findViewById<EditText>(R.id.address)
            address.setText("192.168.100.234:43876")
            activity.findViewById<ScrollView>(R.id.scroll).layoutPage()
            val available = address.width - address.compoundPaddingLeft - address.compoundPaddingRight
            assertTrue(address.paint.measureText(address.text.toString()) <= available)
        }
    }

    @Test fun pageKeysJumpOnceWithinTheVisibleAreaWithoutMovingInputFocus() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val address = activity.findViewById<EditText>(R.id.address)
            val scroll = activity.findViewById<ScrollView>(R.id.scroll)
            address.requestFocus()
            scroll.setPadding(0, 16, 0, 104)
            scroll.layoutPage()
            scroll.scrollTo(0, 0)
            fun key(action: Int, code: Int, repeat: Int = 0) {
                assertTrue(activity.dispatchKeyEvent(KeyEvent(0, 0, action, code, repeat)))
            }
            key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN)
            val page = scroll.scrollY
            assertTrue("Page height $page", page in 150..199)
            key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, repeat = 1)
            key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_PAGE_DOWN)
            assertEquals(page, scroll.scrollY)
            assertTrue(address.hasFocus())
            key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_UP)
            key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_PAGE_UP)
            assertEquals(0, scroll.scrollY)
        }
    }

    @Test fun volumePagingIsOptionalAndSurvivesLeavingSetup() {
        val app = RuntimeEnvironment.getApplication()
        ShadowEnvironment.addExternalDir("reader")
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val option = activity.findViewById<CheckBox>(R.id.volume_paging)
            val scroll = activity.findViewById<ScrollView>(R.id.scroll)
            assertTrue(option.isShown)
            assertFalse(option.isChecked)
            scroll.layoutPage()
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN))
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN))
            assertEquals(0, scroll.scrollY)
            option.performClick()
        }
        app.getSharedPreferences("reader", Context.MODE_PRIVATE).edit()
            .putString("pairing", "a".repeat(64)).putString("address", "laptop.local:8787").commit()
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val option = activity.findViewById<CheckBox>(R.id.volume_paging)
            assertFalse(option.isShown)
            activity.findViewById<View>(R.id.settings).performClick()
            assertTrue(option.isShown && option.isChecked)
            val scroll = activity.findViewById<ScrollView>(R.id.scroll)
            scroll.layoutPage()
            fun press(code: Int) {
                assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
                assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)))
            }
            press(KeyEvent.KEYCODE_VOLUME_DOWN)
            assertTrue(scroll.scrollY > 0)
            press(KeyEvent.KEYCODE_VOLUME_UP)
            assertEquals(0, scroll.scrollY)
            // A second press at the edge should not change the volume.
            press(KeyEvent.KEYCODE_VOLUME_UP)
            option.performClick()
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN))
            assertEquals(0, scroll.scrollY)
        }
    }

    @Test fun pagingTheNearbyListDoesNotSelectALaptopOrScrollTheForm() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val scroll = activity.findViewById<ScrollView>(R.id.scroll)
            scroll.layoutPage()
            val nearby = NearbyLaptops(activity, ShadowNetwork.newInstance(7),
                forPairing = true, volumePaging = true) { fail("Unexpected selection") }
            nearby.show()
            try {
                repeat(16) { i -> nearby.onServiceFound(NsdServiceInfo().apply { serviceName = "Laptop $i" }) }
                val dialog = ShadowAlertDialog.getLatestAlertDialog()
                val list = dialog.findViewById<ListView>(R.id.laptops)
                list.layoutPage()
                assertTrue(list.canScrollVertically(1))
                dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN))
                assertTrue(list.firstVisiblePosition > 0)
                dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP))
                assertEquals(0, list.firstVisiblePosition)
                assertEquals(0, scroll.scrollY)
            } finally {
                nearby.dismiss()
            }
        }
    }
}
