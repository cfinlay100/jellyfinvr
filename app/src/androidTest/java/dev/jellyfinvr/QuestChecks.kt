package dev.jellyfinvr

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import java.io.File

/** Runs only in the separately installed instrumentation package. Only use generated media and disposable fixture accounts. */
class QuestChecks : Instrumentation() {
    private lateinit var spec: String

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        spec = arguments.getString("cases") ?: "demo:media3:void"
        start()
    }

    private fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun Any.read(name: String) = field(name).get(this)
    private fun Any.write(name: String, value: Any) = field(name).set(this, value)
    private fun Any.invokePrivate(name: String, vararg args: Any) =
        javaClass.declaredMethods.single { it.name == name && it.parameterCount == args.size }
            .apply { isAccessible = true }.invoke(this, *args)
    private fun <T> ui(block: () -> T): T {
        lateinit var result: ResultBox<T>
        runOnMainSync { result = ResultBox(runCatching(block)) }
        return result.value.getOrThrow()
    }
    private class ResultBox<T>(val value: Result<T>)
    private fun report(text: String) = sendStatus(1, Bundle().apply { putString("check", text) })

    override fun onStart() {
        val result = runCatching {
            val fixture = if (spec.startsWith("server-")) {
                val api = JellyfinClient("http://127.0.0.1:39471", java.util.UUID.randomUUID().toString())
                val password = File(targetContext.filesDir, "device-test/login").readText().trim()
                val account = api.login("tester", password)
                account to api.list(account, "movies").associateBy { it.name }
            } else null
            val activity = startActivitySync(Intent(targetContext, QuestActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as QuestActivity
            ui { activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            val until = SystemClock.elapsedRealtime() + 15000
            while (!ui { activity.read("sceneReady") == true && activity.read("wasFocused") == true &&
                    activity.read("deck") != null }) {
                check(SystemClock.elapsedRealtime() < until) { "Waiting for focused VR scene" }
                Thread.sleep(200)
            }
            val controller = ui { activity.invokePrivate("getPlayback") as PlaybackController }
            val (clip, engine, room) = spec.split(':')
            require(clip.matches(Regex("[a-z0-9_-]+")) && engine in listOf("media3","mpv"))
            val name = if (clip == "demo") clip else "device-test/$clip"
            require(fixture != null || name == "demo" || File(targetContext.filesDir, "$name.mkv").length() > 0)
            ui {
                activity.write("surroundings", Surroundings.valueOf(room.uppercase()))
                activity.invokePrivate("showPlayer", true)
                controller.write("volume", 0)
                if (fixture == null) {
                    controller.lab(false)
                    controller.write("clip", name)
                    controller.invokePrivate("start", engine == "mpv")
                } else {
                    val title = when (clip) {
                        "server-aac", "server-remux" -> "Prism"
                        "server-convert" -> "Relic"
                        "server-auto" -> "Audio (2025)"
                        else -> "Signal"
                    }
                    controller.write("mpvPreferred", engine == "mpv")
                    if (clip != "server-auto") controller.decide = null
                    controller.openTitle(fixture.first, fixture.second.getValue(title), false)
                    when (clip) {
                        "server-remux" -> controller.invokePrivate("copyPath", ServerPath.REMUX)
                        "server-aac" -> controller.invokePrivate("copyPath", ServerPath.AUDIO_ONLY)
                        "server-convert" -> controller.invokePrivate("copyPath", ServerPath.COMPATIBILITY)
                        "server-sub" -> controller.invokePrivate("externalTracks")
                    }
                }
            }
            if (clip == "server-sub") {
                Thread.sleep(1000)
                ui {
                    check((controller.read("sidecars") as List<*>).isNotEmpty())
                    controller.invokePrivate("externalTracks")
                }
            }
            Thread.sleep(if (clip.startsWith("rate")) 6600 else 3500)
            fun sample(): String = ui {
                val tracks = controller.read("tracks") as TrackList
                val hz = controller.displayHz()
                val position = controller.read("lastPositionMs")
                val audio = tracks.audio.filter { it.selected }.map { it.codec }
                val subs = tracks.subtitles.filter { it.selected }.map { it.codec }
                val shown = (activity.read("environment") as SurroundingsPlan).shown
                val stream = controller.read("stream")
                val copy = (stream as? CompatibilityStream)?.transcoding
                val mode = (stream as? CompatibilityStream)?.path?.name ?: stream?.javaClass?.simpleName
                val cues = (activity.read("pendingSubtitle") as List<*>).size
                "$spec mode=$mode copy=$copy cues=$cues tracks=${tracks.audio.size} failed=${controller.read("failureShown")} actual=$shown ms=$position Hz=$hz audio=$audio sub=$subs playing=${controller.running}"
            }
            report(sample())
            ui {
                val player = controller.read("engine") as? Engine
                val tracks = controller.read("tracks") as TrackList
                tracks.subtitles.firstOrNull { it.supported }?.let { player?.selectTrack(TrackKind.SUBTITLE, it.id) }
                if (clip == "server-chapters") {
                    controller.invokePrivate("toggleChapters")
                    val rows = controller.read("chapterList") as android.view.ViewGroup
                    check(rows.childCount == 2 && controller.read("shownChapter") == 0)
                    check(controller.dismissPopup())
                    controller.invokePrivate("toggleChapters")
                    check(rows.getChildAt(1).performClick())
                } else player?.seekTo(if (clip == "server-sub") 1400 else 6500)
            }
            Thread.sleep(if (clip.startsWith("rate") || clip == "server-sub") 1650 else 3000)
            report(sample())
            val passed = ui {
                val expected = when (clip) {
                    "server-remux" -> ServerPath.REMUX
                    "server-aac", "server-auto" -> ServerPath.AUDIO_ONLY
                    "server-convert" -> ServerPath.COMPATIBILITY
                    else -> null
                }
                val stream = controller.read("stream")
                val position = controller.read("lastPositionMs") as Long
                val target = when (clip) {
                    "server-chapters" -> 120000L
                    "server-sub" -> 1400L
                    else -> 6500L
                }
                val tracks = controller.read("tracks") as TrackList
                val modeMatches = when {
                    expected != null -> (stream as? CompatibilityStream)?.path == expected
                    fixture != null -> stream is OriginalStream
                    else -> stream == null
                }
                modeMatches && controller.running && controller.read("failureShown") == false &&
                    position in (target + 100)..(target + 4500) && controller.displayHz() != null &&
                    (activity.read("environment") as SurroundingsPlan).shown.name == room.uppercase() &&
                    (tracks.audio.isEmpty() || tracks.audio.any { it.selected }) &&
                    (clip != "server-sub" || tracks.subtitles.any { it.selected && it.external })
            }
            ui { controller.back() }
            Thread.sleep(500)
            ui { activity.finish() }
            check(passed) { "Playback or seek did not complete" }
        }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("result", result.exceptionOrNull()?.let { error ->
                val line = error.stackTrace.firstOrNull { it.className.startsWith("dev.jellyfinvr") }
                "${error.javaClass.simpleName} at $line"
            } ?: "completed")
        })
    }
}
