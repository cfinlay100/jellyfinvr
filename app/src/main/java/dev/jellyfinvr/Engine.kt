package dev.jellyfinvr

import android.net.Uri
import android.view.Surface

interface Engine {
    fun play(uri: Uri, surface: Surface)
    fun toggle()
    fun seekBy(seconds: Int)
    fun cycleAudio()
    fun cycleSubtitle()
    fun pause()
    fun close()
}
