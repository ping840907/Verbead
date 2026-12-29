package com.ping.verbead.engine

import android.content.Context

/** A single live-recognition stream/session produced by a [LiveAsrEngine]. */
interface LiveAsrStream {
    fun acceptWaveform(samples: FloatArray)
    fun isReady(): Boolean
    fun decode()
    fun getResult(): String
    fun isEndpoint(): Boolean
    fun reset()
    fun inputFinished()
    fun release()
}

/** A streaming ("live") recognizer: text appears while the user speaks. */
interface LiveAsrEngine {
    val model: AsrModel
    fun isLoaded(): Boolean
    suspend fun load(): EngineLoadResult
    fun release()
    fun createLiveStream(): LiveAsrStream?
}

/** Builds the streaming engine that the model's loader needs. */
object LiveEngines {
    fun create(context: Context, model: AsrModel): LiveAsrEngine =
        when (model.loader) {
            AsrLoader.TINYASR -> TinyAsrLiveEngine(context, model)
            else -> StreamingAsrEngine(context, model)
        }
}
