package com.ping.verbead.engine

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

class Qwen3AsrEngine(private val context: Context) : FinalEngine {

    companion object {
        private const val TAG        = "Qwen3AsrEngine"
        private const val PREF_NAME  = "asr_engine"
    }

    @Volatile private var recognizer: OfflineRecognizer? = null
    @Volatile private var released = false
    private val nativeLock = Any()
    private val loadMutex = Mutex()
    @Volatile override var loadedHotwords: String = ""
        private set

    /** Provider that successfully initialized the recognizer, e.g. "nnapi" or "cpu". */
    var activeProvider: String = "unknown"
        private set

    override fun isLoaded() = recognizer != null

    /**
     * Load (or reload) the recognizer.
     * [hotwords] is a newline-separated list of words/phrases to boost during decoding.
     * If the engine is already loaded with the same hotwords, this is a no-op.
     */
    override suspend fun load(hotwords: String): EngineLoadResult = loadMutex.withLock {
        if (isLoaded() && loadedHotwords == hotwords) return@withLock EngineLoadResult(true, provider = activeProvider)
        withContext(Dispatchers.IO) {
            val convFrontend = ModelConfig.qwen3AsrConvFrontendPath(context)
            val encoder      = ModelConfig.qwen3AsrEncoderPath(context)
            val decoder      = ModelConfig.qwen3AsrDecoderPath(context)
            val tokenizer    = ModelConfig.qwen3AsrTokenizerDir(context)

            for (path in listOf(convFrontend, encoder, decoder)) {
                if (!File(path).exists())
                    return@withContext EngineLoadResult(false, error = "File not found: $path")
            }
            if (!File(tokenizer).isDirectory)
                return@withContext EngineLoadResult(false, error = "Tokenizer dir not found: $tokenizer")

            release()
            released = false

            var lastError: Throwable? = null
            for (provider in ModelConfig.ASR_PROVIDER_PRIORITY) {
                try {
                    val created = OfflineRecognizer(
                        config = OfflineRecognizerConfig(
                            featConfig  = FeatureConfig(
                                sampleRate = ModelConfig.ASR_SAMPLE_RATE,
                                featureDim = 80,
                            ),
                            modelConfig = OfflineModelConfig(
                                qwen3Asr   = OfflineQwen3AsrModelConfig(
                                    convFrontend = convFrontend,
                                    encoder      = encoder,
                                    decoder      = decoder,
                                    tokenizer    = tokenizer,
                                    hotwords     = hotwords,
                                ),
                                numThreads = ModelConfig.QWEN3_ASR_THREADS,
                                provider   = provider,
                            ),
                        )
                    )
                    val committed = synchronized(nativeLock) {
                        if (released) {
                            runCatching { created.release() }
                            false
                        } else {
                            recognizer = created
                            loadedHotwords = hotwords
                            activeProvider = provider
                            true
                        }
                    }
                    if (!committed) {
                        Log.i(TAG, "Load discarded because engine was released during init")
                        return@withContext EngineLoadResult(false, error = "Released during load")
                    }
                    Log.i(TAG, "Loaded — provider=$provider  threads=${ModelConfig.QWEN3_ASR_THREADS}  hotwords=${hotwords.lines().size} words")
                    return@withContext EngineLoadResult(true, provider = provider)
                } catch (ex: Throwable) {
                    Log.w(TAG, "Provider '$provider' failed: ${ex.message}", ex)
                    lastError = ex
                }
            }
            EngineLoadResult(false, error = lastError?.message ?: "All providers failed")
        }
    }

    override fun release() {
        synchronized(nativeLock) {
            released = true
            recognizer?.release()
            recognizer = null
            loadedHotwords = ""
            activeProvider = "unknown"
        }
    }

    override suspend fun transcribe(samples: FloatArray): String = withContext(Dispatchers.IO) {
        val r = recognizer ?: return@withContext ""
        if (samples.isEmpty()) return@withContext ""
        val t0 = System.currentTimeMillis()
        try {
            val stream = r.createStream()
            try {
                stream.acceptWaveform(samples, ModelConfig.ASR_SAMPLE_RATE)
                r.decode(stream)
                val text = r.getResult(stream).text
                Log.i(TAG, "Transcribed ${samples.size / 16000f}s → ${System.currentTimeMillis()-t0}ms: \"$text\"")
                text
            } finally {
                runCatching { stream.release() }
            }
        } catch (ex: Exception) {
            Log.e(TAG, "transcribe error: ${ex.message}", ex)
            throw ex
        }
    }
}
