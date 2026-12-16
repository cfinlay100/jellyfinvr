package dev.jellyfinvr

import org.junit.Assert.*
import org.junit.Test

class ScreenLightTest {
    private val red = Rgb(1f,0f,0f)
    private val green = Rgb(0f,1f,0f)
    private val blue = Rgb(0f,0f,1f)
    private val scene = ScreenLight(red,green,blue)

    @Test fun onlyVisibleEdgesAreSampled() {
        val pixels = IntArray(32*18) { when (it%32) {
            0,1 -> 0xff0000
            30,31 -> 0x0000ff
            else -> 0x00ff00
        } }
        val result = ScreenLight.sample(pixels,Crop(0f,0f))
        assertEquals(red,result.left)
        assertEquals(blue,result.right)
        assertEquals(ScreenLight(green,green,green), ScreenLight.sample(pixels,Crop(.1f,.1f)))
    }

    @Test fun flashesAreBoundedAndDarkScenesFade() {
        var light = ScreenLight.DARK.advance(scene,100)
        assertTrue(light.left.r in .001f.. .018f)
        repeat(60) { light = light.advance(scene,50) }
        assertEquals(.07f,light.top.g,.0001f)
        repeat(60) { light = light.advance(ScreenLight.DARK,50) }
        assertEquals(0f,light.right.b,.0001f)
    }

    @Test fun paintsOnlyWallsAndCeilingAndRestoresHouseLightsWithoutRespawning() {
        val parts = mutableMapOf<String,CinemaPart>()
        val stage = CinemaStage<String>({ parts[it.name] = it; it.name }, { fail() },
            { key,from,to -> assertTrue(from.sameShape(to)); parts[key] = to })
        stage.show(ScreenLayout(),25)
        val base = parts.toMap()
        val light = ScreenLight.DARK.advance(scene,100)
        assertTrue(stage.illuminate(light))
        val once = parts.toMap()
        stage.illuminate(light)
        assertEquals(once,parts)
        assertTrue(parts.getValue("wall left").color.r > base.getValue("wall left").color.r)
        assertTrue(parts.getValue("ceiling").color.g > base.getValue("ceiling").color.g)
        assertEquals(base["front wall"],parts["front wall"])
        stage.show(ScreenLayout(), 60)
        val changed = CinemaRoom.parts(ScreenLayout(), 60).associateBy { it.name }
        assertEquals(light.tint(changed.getValue("ceiling")), parts["ceiling"])
        stage.show(ScreenLayout(), 25)
        stage.illuminate(null)
        assertEquals(base,parts)
    }
}
