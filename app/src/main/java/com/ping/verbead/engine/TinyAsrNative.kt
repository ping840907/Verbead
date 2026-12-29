package com.ping.verbead.engine

/**
 * JNI bridge to the native TinyASR library (`libtinyasr_jni.so`, built from dkaraush/tinyasr).
 */
internal object TinyAsrNative {
    @Volatile
    private var loaded = false

    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            System.loadLibrary("tinyasr_jni")
            loaded = true
        }
    }

    external fun version(): Int
    external fun getLastError(): String
    external fun loadFile(asrPath: String, vadPath: String, threads: Int): Long
    external fun freeModels(handle: Long)
    external fun listLanguages(handle: Long): Array<String>

    external fun sessionNew(modelsHandle: Long, lang: String, beam: Int, lowCpu: Boolean): Long
    external fun sessionSetContext(sessionHandle: Long, title: String?, description: String?, caption: String?, score: Float)
    external fun sessionPush(sessionHandle: Long, pcm: FloatArray): String?
    external fun sessionFinish(sessionHandle: Long): String?
    external fun sessionFree(sessionHandle: Long)

    external fun fileNew(modelsHandle: Long, lang: String, beam: Int): Long
    external fun fileSetContext(fileHandle: Long, title: String?, description: String?, caption: String?, score: Float)
    external fun filePush(fileHandle: Long, pcm: FloatArray)
    external fun fileFinish(fileHandle: Long)
    external fun fileNext(fileHandle: Long): String?
    external fun fileFree(fileHandle: Long)
}
