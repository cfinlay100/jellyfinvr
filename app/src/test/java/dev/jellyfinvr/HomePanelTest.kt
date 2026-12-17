package dev.jellyfinvr

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import java.io.File
import org.robolectric.annotation.GraphicsMode
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h720dp-mdpi")
class HomePanelTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val store = AccountStore(activity.noBackupFilesDir) { key }

    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (i in 0 until childCount) yieldAll(getChildAt(i).descendants())
        }
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 6_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(20)
        } while (System.nanoTime() < deadline)
        fail("View did not reach expected state")
    }

    @Test fun expiredSavedSessionReturnsToSignIn() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401))
            val account = Account("http://127.0.0.1:${server.port}", "a".repeat(32), "tester", "expired", "device")
            store.write(listOf(account))
            val panel = HomePanel(activity, { _, _, _ -> fail("Unexpected playback") }, {}, {}, store)
            try {
                activity.setContentView(panel.view)
                waitFor { panel.view.descendants().filterIsInstance<TextView>().any {
                    it.text.startsWith("Session expired")
                } }
                val address = panel.view.descendants().filterIsInstance<EditText>().first()
                assertEquals(account.server, address.text.toString())
                waitFor { !activity.noBackupFilesDir.resolve("profiles.bin").exists() }
            } finally {
                panel.close()
            }
        }
    }

    @Test fun cleartextLoginCannotSendCredentials() {
        val panel = HomePanel(activity, { _, _, _ -> fail() }, {}, {}, store)
        try {
            activity.setContentView(panel.view)
            waitFor { panel.view.descendants().any { it is EditText } }
            val address = panel.view.descendants().filterIsInstance<EditText>().first()
            address.setText("http://example.org")
            panel.view.descendants().filterIsInstance<TextView>().first { it.text == "Sign in" }.performClick()
            assertTrue(panel.view.descendants().filterIsInstance<TextView>().any {
                it.text.toString().contains("https://")
            })
        } finally {
            panel.close()
        }
    }

    @Test fun stickDrivesTheSignInScreen() {
        var demos = 0
        val panel = HomePanel(activity, { _, _, _ -> fail() }, {}, { demos++ }, store)
        try {
            activity.setContentView(panel.view)
            waitFor { panel.view.descendants().filterIsInstance<EditText>().any { it.width > 0 } }
            fun focused() = panel.view.descendants().firstOrNull { it.foreground != null }
            fun press(key: Int) {
                assertTrue(panel.navigate(key))
                shadowOf(Looper.getMainLooper()).idle()
            }
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals("Play 30-second test clip", (focused() as TextView).text.toString())
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(1, demos)
            val fields = panel.view.descendants().filterIsInstance<EditText>().toList()
            repeat(6) {
                if (focused() !is EditText) press(KeyEvent.KEYCODE_DPAD_RIGHT)
            }
            assertTrue("right reaches the form", focused() in fields)
            repeat(3) { if (focused() !== fields[0]) press(KeyEvent.KEYCODE_DPAD_UP) }
            assertSame(fields[0], focused())
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertTrue("centre starts typing", fields[0].isFocused)
            assertFalse(panel.navigate(KeyEvent.KEYCODE_DPAD_LEFT))
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertFalse(fields[0].isFocused)
            assertTrue(focused() !== fields[0])
        } finally {
            panel.close()
        }
    }

    @Test fun encryptedProfilesAndRemoval() {
        val accounts = listOf(Account("https://example.org", "id", "tester", "private-token", "device"))
        store.write(accounts)
        assertEquals(accounts, store.read())
        val file = activity.noBackupFilesDir.resolve("profiles.bin")
        assertFalse(file.readText().contains("private-token"))
        val data = file.readBytes()
        data[14] = (data[14].toInt() xor 1).toByte()
        file.writeBytes(data)
        assertThrows(Exception::class.java) { store.read() }
        store.write(emptyList())
        assertTrue(store.read().isEmpty())
    }

    private fun snapshot(view: View, name: String) {
        val width = 1200
        val height = 720
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
        val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(image))
        val output = File("build/reports/panels/$name.png")
        requireNotNull(output.parentFile).mkdirs()
        output.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun loginAndBrowse() {
        MockWebServer().use { server ->
            val id = "a".repeat(32)
            server.enqueue(MockResponse().setBody("""{"AccessToken":"token","User":{"Name":"tester","Id":"$id"}}"""))
            // Four home shelves, the movies page, then details and trailers.
            repeat(7) {
                server.enqueue(MockResponse().setBody("""{"Items":[{"Name":"Signal","Type":"Movie","Id":"$id","UserData":{"PlaybackPositionTicks":50000000}}]}"""))
            }
            var chosen: Title? = null
            var demo = false
            val panel = HomePanel(activity, { _, title, _ -> chosen = title }, {}, { demo = true }, store)
            activity.setContentView(panel.view)
            fun find(text: String) = panel.view.descendants().filterIsInstance<TextView>()
                .firstOrNull { it.text.toString().startsWith(text) }
            try {
                waitFor { find("Play 30-second") != null }
                snapshot(panel.view, "connect")
                assertFalse(find("Open playback lab")!!.isShown)
                find("Developer options")!!.performClick()
                assertTrue(find("Open playback lab")!!.isShown)
                find("Hide developer options")!!.performClick()
                assertFalse(find("Open playback lab")!!.isShown)
                find("Open-source licences")!!.performClick()
                waitFor { find("Finema open-source notices") != null }
                assertTrue(find("Finema open-source notices")!!.text.contains("GNU LESSER GENERAL PUBLIC LICENSE"))
                snapshot(panel.view, "licences")
                panel.goBack()
                waitFor { find("Play 30-second") != null }
                find("Play 30-second")!!.performClick()
                assertTrue(demo)
                val fields = panel.view.descendants().filterIsInstance<EditText>().toList()
                fields[0].setText(server.url("/").toString().replace("localhost", "127.0.0.1"))
                fields[1].setText("tester")
                fields[2].setText("hidden")
                find("Sign in")!!.performClick()
                assertTrue(fields[2].text.isEmpty())
                waitFor { find("Movies") != null }
                find("Movies")!!.performClick()
                waitFor { find("Signal") != null }
                snapshot(panel.view, "library")
                var target: View = find("Signal")!!
                while (!target.isClickable) target = target.parent as View
                target.performClick()
                waitFor { find("Resume") != null }
                snapshot(panel.view, "details")
                find("Resume")!!.performClick()
                assertEquals(5000L, chosen!!.resumeMs)
                waitFor { store.read().isNotEmpty() }
            } finally {
                panel.close()
            }
        }
    }
}
