package dev.t1m3.qplayer.app.bridge

/** Control surface for the desktop fixed-delay vocal separation stage. */
interface VocalBridge {
    val supported: Boolean
    fun state(): Int
    fun delayMs(): Int
    fun setOn(on: Boolean)
    fun setMix(percent: Int)
}
