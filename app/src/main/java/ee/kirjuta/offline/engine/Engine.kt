package ee.kirjuta.offline.engine

import android.util.Log
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

object WhisperNative {
    init {
        System.loadLibrary("kirjuta")
    }

    @JvmStatic external fun nativeInit(path: String): Long
    @JvmStatic external fun nativeFree(ptr: Long)
    @JvmStatic external fun nativeTranscribe(ptr: Long, audio: FloatArray, threads: Int, audioCtx: Int, lang: String, beam: Int, singlePass: Boolean, maxTokens: Int, tempInc: Float, noSpeechThold: Float): ByteArray?
    /** [p_et, p_en] heli esimese ≤ 6 s põhjal; null = ei õnnestunud. */
    @JvmStatic external fun nativeDetect(ptr: Long, audio: FloatArray, threads: Int): FloatArray?
    @JvmStatic external fun nativeSystemInfo(): String
    /** true = katkesta käimasolev whisper_full (tagastab tühja tulemuse). */
    @JvmStatic external fun nativeSetAbort(on: Boolean)
}

/** Üks Whisperi kontekst, kõik kutsed ühel lõimel (whisper.cpp nõue). */
object Engine {
    private const val TAG = "KirjutaBench"
    const val THREADS = 6 // Snapdragon 8 Gen 2 peal mõõdetult parim

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "whisper").apply { priority = Thread.MAX_PRIORITY }
    }
    private val dispatcher = executor.asCoroutineDispatcher()

    /**
     * Katkesta käimasolev TÄPSUSTA kõne (salvestamine/dikteerimine algab). Katkestuslipp võetakse maha
     * whisperi lõimel kohe pärast käimasolevat kõnet, et see ei jääks järgmisele (nt dikteerimise) kõnele.
     */
    fun abortCurrent() {
        WhisperNative.nativeSetAbort(true)
        executor.execute { WhisperNative.nativeSetAbort(false) }
    }

    private var ptr = 0L
    var modelName: String? = null
        private set

    suspend fun ensureLoaded(model: File): Boolean = withContext(dispatcher) {
        if (ptr != 0L && modelName == model.name) return@withContext true
        if (ptr != 0L) {
            WhisperNative.nativeFree(ptr); ptr = 0L; modelName = null
        }
        val t0 = System.currentTimeMillis()
        ptr = WhisperNative.nativeInit(model.absolutePath)
        if (ptr != 0L) modelName = model.name
        ee.kirjuta.offline.data.AppLog.i(TAG, "model ${model.name} loaded=${ptr != 0L} in ${System.currentTimeMillis() - t0} ms")
        ptr != 0L
    }

    /** Vabasta mudel (~500 MB): HyperOS lõpetab suure taustaprotsessi ja hõlbustusteenus jääb siis surnuks. */
    suspend fun unload() = withContext(dispatcher) {
        if (ptr != 0L) {
            WhisperNative.nativeFree(ptr); ptr = 0L
            ee.kirjuta.offline.data.AppLog.i(TAG, "model $modelName unloaded")
            modelName = null
        }
    }

    /**
     * Akna pikkus (audio_ctx) tüki pikkuse järgi: lühike tükk = kiire kodeerija.
     * 1500 = 30 s. Alla ~400 läheb mudel segadusse, seega vähemalt 640.
     */
    private fun audioCtxFor(seconds: Double): Int {
        val ctx = (seconds * 50 + 250).toInt().coerceAtLeast(640)
        return if (ctx >= 1500) 0 else ctx
    }

    /** Lõik tüki sees: ajad millisekundites tüki algusest. */
    data class Piece(val t0: Long, val t1: Long, val text: String)

    /** Täpse režiimi ühe akna tulemus: [endMs] = kus mudel lõpetas (viimase lõigu lõpp enne koristust), 0 = midagi ei tulnud. */
    data class Window(val pieces: List<Piece>, val endMs: Long)

    /**
     * Reaalaja-režiim: lühike aken (kiire), greedy.
     * Täpne režiim (failid, TÄPSUSTA): alati täis 30 s aken + beam search.
     */
    suspend fun transcribe(samples: FloatArray, lang: String): List<Piece> = transcribeImpl(samples, lang, accurate = false).pieces

    /**
     * Dikteerimine: [final] = lõplik lause (temperature_inc 0.2, eelarve sek*12+40),
     * muidu jooksev tekst (eelarve sek*10+30). Greedy, aken min 384.
     */
    suspend fun transcribeDictation(samples: FloatArray, lang: String, final: Boolean): List<Piece> {
        val seconds = samples.size / 16000.0
        // Telefonis on kodeerija aeg ~5 ms aknaühiku kohta (768 → ~4 s): lühike lause väiksema aknaga.
        // Mõõdetud (7.11): 1,4 s „Send it.“ – 768 andis „Sajad.“, 384 ja 256 õigesti „Send it.“
        val ctx = (seconds * 50 + if (final) 250 else 200).toInt().coerceAtLeast(384).let { if (it >= 1500) 0 else it }
        val budget = if (final) (seconds * 12 + 40).toInt() else (seconds * 10 + 30).toInt()
        return transcribeImpl(samples, lang, accurate = false, ctxOverride = ctx, maxTokens = budget,
            tempInc = if (final) 0.5f else 0f /* telefonis max 3 katset (Macis 0.2) */, log = final).pieces
    }

    /**
     * Täpne režiim (TÄPSUSTA, import; Maci Jobs.accurate port): üks kodeerija käivitus, greedy, sõnade eelarve,
     * kordused / madal tõenäosus → sama koht uuesti temperatuuriga 0.2 (beam 2 + inc 0 tegi muusika kohal
     * hallutsinatsioone ja jättis lõike vahele). Akent ei visata kunagi „vaikuseks“ (no_speech_thold 2).
     * Kutsuja jätkab vajadusel kohast [Window.endMs].
     */
    suspend fun transcribeWindow(samples: FloatArray, lang: String): Window {
        val seconds = samples.size / 16000.0
        return transcribeImpl(samples, lang, accurate = true, maxTokens = (seconds * 12 + 40).toInt(), tempInc = 0.2f, noSpeechThold = 2f)
    }

    /** Eesti/inglise tõenäosused (eraldi whisperi olek, ~6 s aken). null = mudel pole laaditud või viga. */
    suspend fun detect(samples: FloatArray): Pair<Float, Float>? = withContext(dispatcher) {
        if (ptr == 0L) return@withContext null
        WhisperNative.nativeDetect(ptr, samples, THREADS)?.let { it[0] to it[1] }
    }

    private suspend fun transcribeImpl(
        samples: FloatArray, lang: String, accurate: Boolean,
        ctxOverride: Int? = null, maxTokens: Int = 0, tempInc: Float = 0f, log: Boolean = true, noSpeechThold: Float = 0f,
    ): Window = withContext(dispatcher) {
        check(ptr != 0L) { "Mudel pole laaditud" }
        if (ctxOverride == null) WhisperNative.nativeSetAbort(false) // dikteerimise katkestus ei tohi siia jääda
        val seconds = samples.size / 16000.0
        // täpne: täis aken pikkadele tükkidele; lühikesele (nt kogu fail < 20 s) piisava varuga lühem aken
        val ctx = ctxOverride ?: if (accurate) {
            if (seconds >= 20.0) 0 else (seconds * 50 + 400).toInt().coerceAtLeast(768).let { if (it >= 1500) 0 else it }
        } else audioCtxFor(seconds)
        val beam = 1
        val t0 = System.currentTimeMillis()
        val raw = WhisperNative.nativeTranscribe(ptr, samples, THREADS, ctx, lang, beam, accurate, maxTokens, tempInc, noSpeechThold)?.toString(Charsets.UTF_8) ?: ""
        val pieces = ArrayList<Piece>()
        val seen = HashSet<String>()
        var cleaned = false
        var endMs = 0L
        for (line in raw.split('\n')) {
            val p = line.split('\t', limit = 3)
            if (p.size < 3) continue
            if (p[2].isNotBlank()) endMs = maxOf(endMs, p[1].toLongOrNull() ?: 0)
            val text = TextCleaner.clean(p[2].trim())
            if (text != p[2].trim()) cleaned = true
            if (text.isEmpty() || !seen.add(text.lowercase())) continue
            pieces += Piece(p[0].toLongOrNull() ?: 0, p[1].toLongOrNull() ?: 0, text)
        }
        // kogu tüki ulatuses korduvad laused (mudel kordab vahel eelmist lõiku)
        val ms = System.currentTimeMillis() - t0
        if (log) ee.kirjuta.offline.data.AppLog.i(TAG, "chunk %.1f s ctx=%d beam=%d lang=%s took %d ms rtf=%.2f%s%s".format(
            seconds, ctx, beam, lang, ms, ms / 1000.0 / seconds,
            if (accurate) " end=%.1f".format(endMs / 1000.0) else "", if (cleaned) " cleaned" else ""))
        Window(pieces, endMs)
    }
}

/** Whisperi tüüpiliste vigade koristus: korduvad laused, võõras tähestik, vaikuse-"Aitäh". */
object TextCleaner {
    private val silencePhrases = setOf(
        "aitäh", "tänan", "aitäh vaatamast", "aitäh kuulamast", "tänan tähelepanu eest",
        "thank you", "thanks for watching", "thank you for watching", "you", "bye",
    )

    /** Subtiitrifailide moodi hallutsinatsioon: „* *01:30 - 01:29:* Mirko: Aitäh.“ */
    private val subtitleJunk = Regex("\\d{1,2}:\\d{2}\\s*[-–]\\s*\\d{1,2}:\\d{2}|^\\s*\\*")
    /** „Bat-Bat-Bat-…“ (kordamine ühe sõna sees). */
    private val hyphenRepeat = Regex("\\b([\\p{L}\\p{N}]+)(?:-\\1\\b){2,}", RegexOption.IGNORE_CASE)

    fun clean(text: String): String {
        if (text.isBlank()) return ""
        if (subtitleJunk.containsMatchIn(text)) return ""
        val text = hyphenRepeat.replace(text, "\$1")
        // 1) sõnad võõra tähestikuga (kirillitsa, hangul jne) välja
        val words = text.split(Regex("\\s+")).filter { w -> w.none { Character.isLetter(it) && !isLatin(it) } }
        var t = words.joinToString(" ")
        // 2) korduvad laused: jäta iga lause alles ainult esimest korda
        val sentences = t.split(Regex("(?<=[.!?…])\\s+"))
        val seen = HashSet<String>()
        val kept = ArrayList<String>()
        for (s in sentences) {
            val key = norm(s)
            if (key.isEmpty()) continue
            if (seen.add(key)) kept.add(s)
        }
        t = kept.joinToString(" ")
        // 3) sama 1–3-sõnaline fraas järjest mitu korda ("see on siis see, et see on siis see...")
        t = collapseRepeats(t)
        // 4) kogu tükk on ainult vaikuse-fraas
        if (norm(t) in silencePhrases) return ""
        return t.trim()
    }

    private fun isLatin(c: Char) = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.LATIN

    private fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), "").trim().replace(Regex("\\s+"), " ")

    private fun collapseRepeats(t: String): String {
        val w = t.split(' ').filter { it.isNotEmpty() }.toMutableList()
        for (n in 1..6) {
            var i = 0
            while (i + 2 * n <= w.size) {
                var reps = 1
                while (i + (reps + 1) * n <= w.size &&
                    (0 until n).all { k -> norm(w[i + k]) == norm(w[i + reps * n + k]) }
                ) reps++
                if (reps >= 3) {
                    repeat((reps - 1) * n) { w.removeAt(i + n) }
                }
                i++
            }
        }
        return w.joinToString(" ")
    }
}
