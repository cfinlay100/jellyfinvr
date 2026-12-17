package dev.jellyfinvr

import org.robolectric.RuntimeEnvironment
import android.os.Looper
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

/** Plays real (tiny) songs through Media3 and [MusicDataSource] against a scripted server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MusicPlayerTest {
    private val userId = "4d9a8e7f6b5c4a3b2c1d0e9f8a7b6c5d"
    private lateinit var server: MockWebServer
    private lateinit var player: Media3MusicPlayer
    private val sent = CopyOnWriteArrayList<RecordedRequest>()

    private fun id(n: Int) = n.toString(16).padStart(32, '0')

    /** A quarter second of silent 8 kHz mono PCM. */
    private fun wav(): ByteArray {
        val samples = 2000
        return ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + samples * 2); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(8000); putInt(16000)
            putShort(2); putShort(16)
            put("data".toByteArray()); putInt(samples * 2)
        }.array()
    }

    @Before fun start() {
        server = MockWebServer()
        val song = wav()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                sent += request
                return MockResponse().setHeader("Content-Type", "audio/wav").setBody(Buffer().write(song))
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val account = Account("http://127.0.0.1:${server.port}", userId, "tester", "secret-token", "device")
        player = Media3MusicPlayer(RuntimeEnvironment.getApplication(), MusicClient(account))
    }

    @After fun stop() {
        player.release()
        server.shutdown()
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        do {
            // Robolectric's clock only moves when told; let playback time pass with real time.
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10))
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        fail("Timed out waiting for $what; state ${player.state}")
    }

    @Test fun playsFromThePickedSongToTheEndOfTheAlbum() {
        val tracks = (1..3).map { MusicTrack(id(it), "Song $it", "Nova", "Blue Hour", 250) }
        player.play(tracks, 1)
        assertEquals("Song 2", player.state.current?.name)
        waitFor("album end") { player.state.ended }
        assertEquals("Song 3", player.state.current?.name)
        assertFalse(player.state.playing)
        assertNull(player.state.error)
        val paths = sent.map { it.requestUrl!!.encodedPath }.distinct()
        assertEquals(listOf("/Audio/${id(2)}/universal", "/Audio/${id(3)}/universal"), paths)
        assertTrue(sent.all { it.getHeader("Authorization")!!.contains("secret-token") })
        assertTrue(sent.none { it.requestUrl.toString().contains("secret-token") })
    }

    @Test fun volumeStepsAndPlayAfterTheEndStartsTheAlbumAgain() {
        val tracks = (1..2).map { MusicTrack(id(it), "Song $it", "Nova", "Blue Hour", 250) }
        player.play(tracks, 0)
        player.setVolume(130)
        assertEquals(100, player.state.volume)
        player.setVolume(40)
        assertEquals(40, player.state.volume)
        waitFor("album end") { player.state.ended }
        player.toggle()
        assertEquals("Song 1", player.state.current?.name)
        assertTrue(player.state.playing)
        player.release()
        assertEquals(-1, player.state.index)
    }
}
