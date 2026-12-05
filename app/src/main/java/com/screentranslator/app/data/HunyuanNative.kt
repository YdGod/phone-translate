package com.screentranslator.app.data

internal object HunyuanNative {
    val available: Boolean by lazy { runCatching { System.loadLibrary("screen_hunyuan") }.isSuccess }

    external fun open(path: String, threads: Int): Long
    external fun translate(handle: Long, prompt: ByteArray): ByteArray
    external fun close(handle: Long)
}
