package com.ping.verbead.engine

import android.content.Context
import android.util.Log
import com.ping.verbead.UserDictionary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray

/**
 * Shared helpers for TinyASR engines: language resolution and word JSON assembly.
 */
internal object TinyAsrUtil {
    data class WordToken(val text: String, val join: Boolean)

    /**
     * Picks the single language code TinyASR requires for recognition:
     * 1. Exact/base match against the user's primary language (if the model supports it)
     * 2. Explicit `options["language"]` from the manifest
     * 3. First language listed in the model (or reported by the loaded `.tzf`)
     */
    fun resolveLanguage(context: Context, model: AsrModel, modelLangs: Array<String>): String {
        val candidates = if (modelLangs.isNotEmpty()) modelLangs.toList() else model.languages
        val preferred = ModelConfig.asrPrimaryLanguage(context)
        val fromPreferred = matchCode(candidates, preferred)
        if (fromPreferred != null) return fromPreferred
        val fromOption = model.options["language"]?.let { matchCode(candidates, it) }
        if (fromOption != null) return fromOption
        return candidates.firstOrNull() ?: "en"
    }

    internal fun matchCode(candidates: List<String>, wanted: String): String? {
        val w = wanted.trim()
        if (w.isEmpty()) return null
        candidates.firstOrNull { it.equals(w, ignoreCase = true) }?.let { return it }
        val base = w.substringBefore('-').substringBefore('_')
        return candidates.firstOrNull {
            it.substringBefore('-').substringBefore('_').equals(base, ignoreCase = true)
        }
    }

    fun parseWords(array: JSONArray?): List<WordToken> {
        if (array == null || array.length() == 0) return emptyList()
        val out = ArrayList<WordToken>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val text = o.optString("text", "")
            if (text.isNotEmpty()) {
                out.add(WordToken(text, o.optBoolean("join", false)))
            }
        }
        return out
    }

    fun joinWords(words: List<WordToken>): String {
        if (words.isEmpty()) return ""
        val sb = StringBuilder()
        for (w in words) {
            if (sb.isNotEmpty() && !w.join && !w.text.startsWith("\n") && !sb.endsWith("\n")) {
                sb.append(' ')
            }
            sb.append(w.text)
        }
        return sb.toString().trim()
    }

    fun formatHotwordsContext(hotwords: String): String? {
        val lines = hotwords.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        return if (lines.isEmpty()) null else lines.joinToString(", ")
    }
}

/**
 * Offline ("final") recognizer backed by TinyASR (`tinyasr_file_*`, full-context beam search).
 */
class TinyAsrFinalEngine(private val context: Context, val model: AsrModel) : FinalEngine {

    @Volatile private var modelsHandle: Long = 0L
    @Volatile private var released = false
    @Volatile private var modelLangs: Array<String> = emptyArray()
    private val nativeLock = Any()
    private val loadMutex = Mutex()

    @Volatile
    override var loadedHotwords: String = ""
        private set

    override fun isLoaded(): Boolean = modelsHandle != 0L

    override suspend fun load(hotwords: String): EngineLoadResult = loadMutex.withLock {
        loadedHotwords = hotwords
        if (isLoaded()) return@withLock EngineLoadResult(true, provider = "cpu")
        withContext(Dispatchers.IO) {
            try {
                TinyAsrNative.ensureLoaded()
                val dir = ModelConfig.asrModelDir(context, model)
                val files = AsrModelFiles.tinyAsr(dir, model.fileNames)
                    ?: return@withContext EngineLoadResult(false, error = "Model files not found: ${model.dir}")
                released = false
                val handle = TinyAsrNative.loadFile(files.model, files.vad, model.threads)
                if (handle == 0L) {
                    val err = TinyAsrNative.getLastError().ifBlank { "TinyASR load failed" }
                    Log.w(TAG, "Loading ${model.id} failed: $err")
                    return@withContext EngineLoadResult(false, error = err)
                }
                val langs = TinyAsrNative.listLanguages(handle)
                val committed = synchronized(nativeLock) {
                    if (released) {
                        TinyAsrNative.freeModels(handle)
                        false
                    } else {
                        modelsHandle = handle
                        modelLangs = langs
                        true
                    }
                }
                if (!committed) {
                    Log.i(TAG, "Load of ${model.id} discarded because engine was released during init")
                    return@withContext EngineLoadResult(false, error = "Released during load")
                }
                Log.i(TAG, "Loaded TinyASR ${model.id} (v${TinyAsrNative.version()}, langs=${langs.joinToString()}, threads=${model.threads})")
                EngineLoadResult(true, provider = "cpu")
            } catch (ex: Throwable) {
                Log.e(TAG, "Loading TinyASR ${model.id} failed: ${ex.message}", ex)
                EngineLoadResult(false, error = ex.message ?: "Load failed")
            }
        }
    }

    override fun release() {
        synchronized(nativeLock) {
            released = true
            val h = modelsHandle
            modelsHandle = 0L
            modelLangs = emptyArray()
            if (h != 0L) {
                TinyAsrNative.freeModels(h)
            }
        }
    }

    override suspend fun transcribe(samples: FloatArray): String = withContext(Dispatchers.IO) {
        if (samples.isEmpty()) return@withContext ""
        val t0 = System.currentTimeMillis()
        synchronized(nativeLock) {
            val h = modelsHandle
            if (h == 0L) return@withContext ""
            val lang = TinyAsrUtil.resolveLanguage(context, model, modelLangs)
            val beam = model.options["beam"]?.toIntOrNull() ?: 4
            val f = TinyAsrNative.fileNew(h, lang, beam)
            if (f == 0L) {
                Log.e(TAG, "fileNew($lang) failed: ${TinyAsrNative.getLastError()}")
                return@withContext ""
            }
            try {
                val bias = TinyAsrUtil.formatHotwordsContext(loadedHotwords)
                if (bias != null) {
                    TinyAsrNative.fileSetContext(f, bias, null, null, 0f)
                }
                TinyAsrNative.filePush(f, samples)
                TinyAsrNative.fileFinish(f)
                val words = ArrayList<TinyAsrUtil.WordToken>()
                while (true) {
                    val json = TinyAsrNative.fileNext(f) ?: break
                    val arr = runCatching { JSONArray(json) }.getOrNull() ?: continue
                    words.addAll(TinyAsrUtil.parseWords(arr))
                }
                val text = TinyAsrUtil.joinWords(words)
                Log.i(TAG, "${model.id}($lang): ${samples.size / 16000f}s -> ${System.currentTimeMillis() - t0} ms: \"$text\"")
                text
            } finally {
                TinyAsrNative.fileFree(f)
            }
        }
    }

    private companion object {
        const val TAG = "TinyAsrFinal"
    }
}

/**
 * Streaming ("live") recognizer backed by TinyASR (`tinyasr_session_*`: streaming partials + full-context commit).
 */
class TinyAsrLiveEngine(private val context: Context, override val model: AsrModel) : LiveAsrEngine {

    @Volatile private var modelsHandle: Long = 0L
    @Volatile private var released = false
    @Volatile private var modelLangs: Array<String> = emptyArray()
    private val nativeLock = Any()
    private val loadMutex = Mutex()

    override fun isLoaded(): Boolean = modelsHandle != 0L

    override suspend fun load(): EngineLoadResult = loadMutex.withLock {
        if (isLoaded()) return@withLock EngineLoadResult(true, provider = "cpu")
        withContext(Dispatchers.IO) {
            try {
                TinyAsrNative.ensureLoaded()
                val dir = ModelConfig.asrModelDir(context, model)
                val files = AsrModelFiles.tinyAsr(dir, model.fileNames)
                    ?: return@withContext EngineLoadResult(false, error = "Model files not found: ${model.dir}")
                released = false
                val handle = TinyAsrNative.loadFile(files.model, files.vad, model.threads)
                if (handle == 0L) {
                    val err = TinyAsrNative.getLastError().ifBlank { "TinyASR load failed" }
                    Log.w(TAG, "Loading ${model.id} failed: $err")
                    return@withContext EngineLoadResult(false, error = err)
                }
                val langs = TinyAsrNative.listLanguages(handle)
                val committed = synchronized(nativeLock) {
                    if (released) {
                        TinyAsrNative.freeModels(handle)
                        false
                    } else {
                        modelsHandle = handle
                        modelLangs = langs
                        true
                    }
                }
                if (!committed) {
                    return@withContext EngineLoadResult(false, error = "Released during load")
                }
                Log.i(TAG, "Loaded TinyASR live ${model.id} (v${TinyAsrNative.version()}, langs=${langs.joinToString()})")
                EngineLoadResult(true, provider = "cpu")
            } catch (ex: Throwable) {
                Log.e(TAG, "Loading TinyASR live ${model.id} failed: ${ex.message}", ex)
                EngineLoadResult(false, error = ex.message ?: "Load failed")
            }
        }
    }

    override fun release() {
        synchronized(nativeLock) {
            released = true
            val h = modelsHandle
            modelsHandle = 0L
            modelLangs = emptyArray()
            if (h != 0L) {
                TinyAsrNative.freeModels(h)
            }
        }
    }

    override fun createLiveStream(): LiveAsrStream? {
        synchronized(nativeLock) {
            val h = modelsHandle
            if (h == 0L) return null
            val lang = TinyAsrUtil.resolveLanguage(context, model, modelLangs)
            val beam = model.options["beam"]?.toIntOrNull() ?: 4
            val lowCpu = (model.options["lowCpu"] ?: "false").toBoolean()
            val s = TinyAsrNative.sessionNew(h, lang, beam, lowCpu)
            if (s == 0L) {
                Log.e(TAG, "sessionNew($lang) failed: ${TinyAsrNative.getLastError()}")
                return null
            }
            if (ModelConfig.isHotwordsEnabled(context)) {
                val hotwords = UserDictionary.load(context).values.distinct().sorted().joinToString("\n")
                val bias = TinyAsrUtil.formatHotwordsContext(hotwords)
                if (bias != null) {
                    TinyAsrNative.sessionSetContext(s, bias, null, null, 0f)
                }
            }
            return TinyAsrStream(s)
        }
    }

    private inner class TinyAsrStream(private var handle: Long) : LiveAsrStream {
        private val committed = ArrayList<TinyAsrUtil.WordToken>()
        private var partial = emptyList<TinyAsrUtil.WordToken>()

        override fun acceptWaveform(samples: FloatArray) {
            if (handle == 0L || samples.isEmpty()) return
            val json = TinyAsrNative.sessionPush(handle, samples) ?: return
            applyEvents(json)
        }

        override fun isReady(): Boolean = false

        override fun decode() = Unit

        override fun getResult(): String {
            if (committed.isEmpty() && partial.isEmpty()) return ""
            val all = ArrayList<TinyAsrUtil.WordToken>(committed.size + partial.size)
            all.addAll(committed)
            all.addAll(partial)
            return TinyAsrUtil.joinWords(all)
        }

        // TinyASR handles pauses and commits internally within the session; keep the session alive until finish.
        override fun isEndpoint(): Boolean = false

        override fun reset() = Unit

        override fun inputFinished() {
            if (handle == 0L) return
            val json = TinyAsrNative.sessionFinish(handle) ?: return
            applyEvents(json)
            partial = emptyList()
        }

        override fun release() {
            val h = handle
            handle = 0L
            if (h != 0L) {
                TinyAsrNative.sessionFree(h)
            }
        }

        private fun applyEvents(json: String) {
            val events = runCatching { JSONArray(json) }.getOrNull() ?: return
            for (i in 0 until events.length()) {
                val ev = events.optJSONObject(i) ?: continue
                when (ev.optString("type")) {
                    "commit" -> {
                        committed.addAll(TinyAsrUtil.parseWords(ev.optJSONArray("words")))
                        partial = emptyList()
                    }
                    "replace" -> {
                        committed.clear()
                        committed.addAll(TinyAsrUtil.parseWords(ev.optJSONArray("words")))
                        partial = emptyList()
                    }
                    "partial" -> {
                        val open = TinyAsrUtil.parseWords(ev.optJSONArray("open"))
                        val tail = TinyAsrUtil.parseWords(ev.optJSONArray("tail"))
                        partial = if (tail.isEmpty()) open else open + tail
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "TinyAsrLive"
    }
}
