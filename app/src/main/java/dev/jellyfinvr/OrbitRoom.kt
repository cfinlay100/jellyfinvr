package dev.jellyfinvr

import kotlin.math.sqrt
import kotlin.random.Random

/** Observation deck with a banded planet through the port window and a moon to starboard. */
internal object OrbitRoom {
    fun parts(layout: ScreenLayout, brightness: Int): List<CinemaPart> = buildList {
        val b = CinemaRoom.bounds(layout)
        val w = b.halfWidth
        val top = b.ceiling
        val bottom = b.floor
        val near = b.back
        val far = b.front
        val level = brightness.coerceIn(0, 100) / 100f
        val metal = Rgb(.055f, .09f, .14f) * (.06f + level)
        val strip = Rgb(.04f, .63f, .94f) * (.035f + .68f * level)
        val sky = Rgb(.001f, .002f, .008f)
        fun box(id: String, a: P3, z: P3, color: Rgb) {
            add(CinemaPart("orbit $id", a, z, color))
        }
        box("deck", P3(-w,bottom-.1f,near), P3(w,bottom,far), metal * .52f)
        box("roof", P3(-w,top,near), P3(w,top+.1f,far), metal * .3f)
        box("stage", P3(-w,bottom,far), P3(w,top,far+.1f), sky)
        box("aft", P3(-w,bottom,near-.1f), P3(w,top,near), metal * .42f)
        for (s in listOf(-1, 1)) {
            fun side(name: String, depth: Float, y: Float, z: Float, height: Float, length: Float, color: Rgb) {
                val x = s * (w - depth)
                box("$s $name", P3(x-.006f,y,z), P3(x+.006f,y+height,z+length), color)
            }
            val span = far - near
            side("glass", 0f, bottom, near, top-bottom, span, sky)
            val stars = Random(437 + s)
            repeat(31) { i ->
                val size = .009f + .016f * stars.nextFloat()
                side("star $i", .02f, -.7f + stars.nextFloat() * (top+.5f),
                    near + stars.nextFloat() * (span-.04f), size, size,
                    Rgb(.65f,.81f,1f) * ((.1f + .7f*level) * stars.nextFloat()))
            }
            val radius = if (s < 0) 1.04f else .44f
            val centre = if (s < 0) .43f else .82f
            val hue = if (s < 0) Rgb(.09f,.42f,.85f) else Rgb(.92f,.57f,.26f)
            val bands = 24
            repeat(bands) { i ->
                val t = (i + .5f) * 2 / bands - 1f
                val half = radius * sqrt(1f - t*t)
                val light = (.13f + .72f * level) * (.12f + .32f*(1+t) + .06f*(i%3))
                side("horizon $i", .04f, centre-radius+i*2*radius/bands, .64f-half,
                    2*radius/bands, 2*half, hue * light)
            }
            side("sill", .07f, bottom, near, -.75f-bottom, span, metal)
            for ((i,y) in listOf(-.79f, top-.18f).withIndex()) {
                side("rail $i", .09f, y, near, .14f, span, metal)
                side("light $i", .11f, y+.05f, near, .025f, span, strip)
            }
            for ((i,z) in listOf(near, -.98f, far-.16f).withIndex()) {
                side("rib $i", .14f, bottom, z, top-bottom, .16f, metal)
            }
            val x = s * (w-.32f)
            for ((i,y) in listOf(bottom+.02f,top-.04f).withIndex()) {
                box("guide $s $i", P3(x-.025f,y,near), P3(x+.025f,y+.018f,far), strip)
            }
        }
    }
}
