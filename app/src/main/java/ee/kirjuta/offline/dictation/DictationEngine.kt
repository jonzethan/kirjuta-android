package ee.kirjuta.offline.dictation

import android.os.Handler
import android.os.Looper
import ee.kirjuta.offline.audio.Chunk
import ee.kirjuta.offline.audio.Chunker
import ee.kirjuta.offline.audio.FRAME
import ee.kirjuta.offline.audio.SAMPLE_RATE
import ee.kirjuta.offline.data.AppLog
import ee.kirjuta.offline.data.Segment
import ee.kirjuta.offline.engine.Engine
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors

/**
 * Dikteerimine aktiivsesse tekstilahtrisse (üks kõneleja). Port Maci `DictationEngine`-ist (sama käitumine):
 * - jooksev tekst tuleb ~0,6 s tagant, lause lõppedes (paus) kirjutatakse lause täpsemalt üle;
 * - iga lõpetatud lause järel oodatakse võlusõna („saada“, „send it“) eraldi lausena: see kustutatakse,
 *   sõnum saadetakse ja oodatakse [Config.postSendSec] s – uue teksti korral algab uus sõnum, muidu lõpp;
 *   muud sõnad → eelmise lause lõppu punkt ja jätkatakse samas sõnumis;
 * - lõpusõna („lõpeta“) eraldi lausena → lõpp ilma saatmata;
 * - [Config.silenceSec] s ilma tuvastatud tekstita → lõpp.
 *
 * [feed] kutsu alati samalt (mikrofoni) lõimelt. Kõik [Listener]-i kutsed tulevad pealõimel.
 */
class DictationEngine(
    private val cfg: Config,
    private val listener: Listener,
    /** Käivitatakse esimesena töölõimel (mudeli laadimine); false = viga. */
    private val prepare: () -> Boolean = { true },
    /** Kas tohib whisperi katkestada (päris mootor). */
    private val abortable: Boolean = true,
    private val decoder: Decoder = Decoder { f, lang, final -> runBlocking { Engine.transcribeDictation(f, lang, final) } },
) {
    enum class State { LOADING, LISTENING, WRITING, AWAITING_SEND, SENT, STOPPED }
    enum class StopReason { USER, SILENCE, AFTER_SEND, STOP_WORD, ERROR, MAX_TIME }

    data class Config(
        val magicWords: List<String>,
        val stopWords: List<String>,
        val silenceSec: Double,
        /** Dikteerimise pikim kestus (s), 0 = piiranguta. Taustajutt ei hoia seda lõputult lahti. */
        val maxSec: Double = 300.0,
        val postSendSec: Double,
        val lang: String,
        /** Arvsõnad numbriteks („kaks“ → „2“ kontekstis). */
        val digits: Boolean = true,
        /** Jooksev tekst ka lahtrisse (muidu ainult indikaatorisse, lahtrisse lähevad valmis laused). */
        val liveInField: Boolean = false,
    )

    interface Listener {
        /** Kogu tekst, mis peaks praegu lahtris olema (selle sõnumi algusest). */
        fun onText(text: String)
        /** Võlusõna: lahtris on juba sõnum ilma võlusõnata (onText tuli enne) → saada. */
        fun onSend()
        fun onState(state: State)
        fun onLevel(level: Float) {}
        fun onStop(reason: StopReason)
        /** Lõplik lause (salvestamiseks): ajad ms dikteerimise algusest. */
        fun onFinal(seg: Segment) {}
        /** Kogu tekst koos jooksva osaga (indikaatori jaoks). */
        fun onPreview(text: String) {}
        fun onNothingToSend() {}
    }

    fun interface Decoder {
        fun decode(samples: FloatArray, lang: String, final: Boolean): List<Engine.Piece>
    }

    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor { r -> Thread(r, "dictation") }
    private val lock = Any()

    // lukuga
    private val pendingFinals = ArrayDeque<Chunk>()
    private var interimBusy = false
    private var finalBusy = false
    private var ready = false
    private var stopped = false
    private var sendRequested = false
    private var textSeen = false
    private var forceCut = false
    /** Uus lahter valiti: pooleli heli lõigatakse ja enne valimist öeldu visatakse ära. */
    private var boundary = false
    private var discardNext = false
    private val discard = HashSet<Chunk>() // identiteedi järgi
    private var current: Chunk? = null

    // ainult töölõimel
    private val finals = ArrayList<String>()
    private var interim = ""
    private var lastInterimMagic = false

    /** Mikrofoni taseme uuendused (praegune indikaator neid ei kasuta). */
    @Volatile var wantLevels = false

    // ainult mikrofoni lõimel
    private val chunker = Chunker(minMs = 800, pauseMs = 700, maxMs = 15000, minSpeechMs = 200) { enqueueFinal(it) }
    private var samplesIn = 0L
    private var lastTextSample = 0L
    private var lastInterimSample = 0L
    private var sentAtSample = -1L
    private var frameCount = 0

    init {
        post { listener.onState(State.LOADING) }
        work.execute {
            val ok = runCatching(prepare).getOrDefault(false)
            synchronized(lock) { ready = ok }
            if (ok) post { listener.onState(State.LISTENING) }
            else {
                AppLog.i(TAG, "mudelit ei saanud laadida")
                finish(StopReason.ERROR)
            }
        }
    }

    /** Täpselt [FRAME] näidist (16 kHz mono). */
    fun feed(frame: ShortArray) {
        if (synchronized(lock) { stopped }) return
        val level = chunker.feed(frame)
        samplesIn += FRAME
        if (wantLevels && ++frameCount % 2 == 0) post { listener.onLevel(level) }

        val sr = SAMPLE_RATE.toLong()
        // Taimerid nullib ainult päriselt tuvastatud tekst (mitte müra, mida energia-VAD peab kõneks).
        var sent: Boolean; var text: Boolean; var cut: Boolean; var bound: Boolean
        synchronized(lock) {
            sent = sendRequested; text = textSeen; cut = forceCut; bound = boundary
            sendRequested = false; textSeen = false; forceCut = false; boundary = false
        }
        if (text) { lastTextSample = samplesIn; sentAtSample = -1 } // räägib edasi: uus sõnum
        if (bound) {
            synchronized(lock) { discardNext = true }
            chunker.flush() // enne lahtri valimist öeldud heli → eraldi tükk, mis visatakse ära
            synchronized(lock) { discardNext = false }
        } else if (cut) chunker.flush()
        if (sent) sentAtSample = samplesIn
        val idle = !hasWork()
        // pärast saatmist: postSendSec jooksul pole uut teksti → lõpp
        if (sentAtSample >= 0 && samplesIn - sentAtSample > (cfg.postSendSec * sr).toLong() && idle) {
            finish(StopReason.AFTER_SEND); return
        }
        if (cfg.maxSec > 0 && samplesIn > (cfg.maxSec * sr).toLong()) {
            finish(StopReason.MAX_TIME); return
        }
        if (samplesIn - lastTextSample > (cfg.silenceSec * sr).toLong() && idle) {
            finish(StopReason.SILENCE); return
        }
        // jooksev tekst ~0,6 s tagant – ainult kui see läheb lahtrisse (muidu raisatud protsessoriaeg ja lõplik lause ootab)
        if (cfg.liveInField && samplesIn - lastInterimSample >= sr * 6 / 10) {
            lastInterimSample = samplesIn
            chunker.pending()?.let { enqueueInterim(it) }
        }
    }

    /** Kasutaja lõpetas: viimane lause kirjutatakse veel ära. Kutsu mikrofoni lõimelt pärast viimast [feed]-i. */
    fun stop() {
        if (synchronized(lock) { stopped }) return
        chunker.flush()
        finish(StopReason.USER)
    }

    /** Kasutaja valis uue tekstilahtri (pealõimelt). */
    fun newField() {
        synchronized(lock) {
            boundary = true
            pendingFinals.forEach { discard += it }
            current?.let { discard += it }
        }
    }

    private fun hasWork() = synchronized(lock) { pendingFinals.isNotEmpty() || finalBusy || !ready }

    private fun finish(reason: StopReason) {
        synchronized(lock) { if (stopped) return; stopped = true }
        // ootab, kuni lõplikud tükid on tehtud
        work.execute {
            if (reason != StopReason.ERROR) while (synchronized(lock) { pendingFinals.isNotEmpty() }) processFinal()
            if (interim.isNotEmpty()) { interim = ""; publish() }
            AppLog.i(TAG, "stop $reason")
            post { listener.onState(State.STOPPED); listener.onStop(reason) }
        }
        work.shutdown()
    }

    private fun enqueueFinal(c: Chunk) {
        synchronized(lock) {
            pendingFinals.addLast(c)
            if (discardNext) discard += c
            // pooleli jooksev tekst on nüüd vana – katkesta, et lõplik lause algaks kohe
            if (interimBusy && !finalBusy) abort(true)
        }
        runCatching { work.execute { processFinal() } }
    }

    private fun enqueueInterim(c: Chunk) {
        synchronized(lock) {
            if (!ready || interimBusy || finalBusy || pendingFinals.isNotEmpty() || stopped) return
            interimBusy = true
        }
        val ok = runCatching {
            work.execute {
                try {
                    abort(false)
                    if (synchronized(lock) { pendingFinals.isNotEmpty() || stopped }) return@execute
                    val t0 = System.currentTimeMillis()
                    val text = decoder.decode(c.toFloats(), cfg.lang, false).joinToString(" ") { it.text }.trim()
                    if (synchronized(lock) { pendingFinals.isNotEmpty() }) { // vahepeal lõigati – vana tulemus
                        AppLog.i(TAG, "jooksev katkestatud %d ms".format(System.currentTimeMillis() - t0)); return@execute
                    }
                    AppLog.i(TAG, "jooksev %.1f s %d ms".format(c.samples.size / 16000.0, System.currentTimeMillis() - t0))
                    interim = text
                    if (text.any { it.isLetter() }) synchronized(lock) { textSeen = true }
                    // võlusõna jooksvas tekstis kaks korda järjest (~1,2 s): lõika kohe, ära oota pausi
                    // (taustamüra korral ei pruugi energia-VAD pausi üldse leida)
                    val magicNow = endsWith(text, cfg.magicWords) || endsWith(text, cfg.stopWords)
                    if (magicNow && lastInterimMagic) synchronized(lock) { forceCut = true }
                    lastInterimMagic = magicNow
                    publish()
                    post { listener.onState(State.WRITING) }
                } finally {
                    synchronized(lock) { interimBusy = false }
                }
            }
        }.isSuccess
        if (!ok) synchronized(lock) { interimBusy = false }
    }

    private fun processFinal() {
        val c = synchronized(lock) {
            if (pendingFinals.isEmpty() || !ready) return
            finalBusy = true
            pendingFinals.removeFirst().also { current = it }
        }
        abort(false)
        try {
            processFinalChunk(c)
        } finally {
            synchronized(lock) { finalBusy = false; current = null }
        }
    }

    private fun processFinalChunk(c: Chunk) {
        val f = c.toFloats()
        val secs = f.size / SAMPLE_RATE.toDouble()
        val lang = cfg.lang
        val pieces = decoder.decode(f, lang, true)
        var text = pieces.joinToString(" ") { it.text }.trim()
        // NB! Macis proovitakse lühikest tükki ka teises keeles („send it“ eesti režiimis). Telefonis maksab see
        // iga lühikese lause kohta ~2,5 s lisaks – välja jäetud; võlusõnad öeldakse dikteerimise keeles.
        AppLog.i(TAG, "lause %.1f s [%s]: %s".format(secs, lang, text))
        lastInterimMagic = false
        interim = ""
        if (text.none { it.isLetterOrDigit() }) { publish(); return }
        val beforeField = synchronized(lock) { discard.remove(c) }
        if (beforeField && !isStop(text) && !(pieces.size >= 2 && isStop(pieces.last().text))) {
            AppLog.i(TAG, "öeldud enne lahtri valimist, ei kirjuta")
            publish(); return
        }

        // lõpusõna („lõpeta“): kustuta see lahtrist ja lõpeta ilma saatmata
        if (isStop(text) || (pieces.size >= 2 && isStop(pieces.last().text))) {
            val rest = if (isStop(text)) "" else pieces.dropLast(1).joinToString(" ") { it.text }.trim()
            if (rest.isNotEmpty()) { finals += rest; emitFinal(c, rest) }
            publish()
            AppLog.i(TAG, "lõpeta")
            finish(StopReason.STOP_WORD)
            return
        }
        // võlusõna: kogu lause või viimane (pausiga eraldatud) whisperi lõik
        var send = false
        if (isMagic(text)) {
            send = true; text = ""
        } else if (pieces.size >= 2 && isMagic(pieces.last().text)) {
            send = true
            text = pieces.dropLast(1).joinToString(" ") { it.text }.trim()
        }
        if (text.isNotEmpty()) {
            synchronized(lock) { textSeen = true }
            finals += text
            emitFinal(c, text)
        }
        if (send && finals.isEmpty()) {
            AppLog.i(TAG, "võlusõna, aga sõnum on tühi")
            post { listener.onNothingToSend() }
        }
        if (send && finals.isNotEmpty()) {
            publish() // lahtris on täpselt sõnum (võlusõna kustutatud)
            finals.clear()
            AppLog.i(TAG, "saada")
            post { listener.onSend(); listener.onState(State.SENT) }
            synchronized(lock) { sendRequested = true }
            return
        }
        publish()
        if (finals.isNotEmpty()) post { listener.onState(State.AWAITING_SEND) }
    }

    private fun abort(on: Boolean) {
        if (abortable) runCatching { ee.kirjuta.offline.engine.WhisperNative.nativeSetAbort(on) }
    }

    private fun emitFinal(c: Chunk, text: String) {
        val seg = Segment(c.startMs, c.endMs, text)
        post { listener.onFinal(seg) }
    }

    /** Kõik lõplikud laused + jooksev tekst. Lause vahel: kui eelmine ei lõppenud märgiga, pane punkt. */
    private fun publish() {
        val fmt = { l: List<String> -> join(if (cfg.digits) l.map { EtNumbers.convert(it) } else l) }
        val full = fmt(finals + listOfNotNull(interim.takeIf { it.isNotEmpty() }))
        val field = if (cfg.liveInField) full else fmt(finals)
        post { listener.onPreview(full); listener.onText(field) }
    }

    private fun post(r: () -> Unit) { main.post(r) }

    fun isMagic(text: String) = matches(text, cfg.magicWords)
    fun isStop(text: String) = matches(text, cfg.stopWords)

    companion object {
        private const val TAG = "Dict"

        fun join(parts: List<String>): String {
            val out = StringBuilder()
            for (p in parts) {
                if (out.isNotEmpty()) {
                    while (out.isNotEmpty() && out.last() in ",;:- ") out.setLength(out.length - 1) // „sand,“ → „sand.“
                    if (out.isNotEmpty() && out.last() !in ".?!…") out.append('.')
                    if (out.isNotEmpty()) out.append(' ')
                }
                out.append(p)
            }
            return out.toString()
        }

        /** Kas tekst lõpeb mõne sõnaga loendist (kogu tekst või viimane lause). */
        fun endsWith(text: String, words: List<String>): Boolean {
            if (matches(text, words)) return true
            val sentences = text.split('.', '!', '?').map { it.trim() }.filter { it.isNotEmpty() }
            return sentences.size >= 2 && matches(sentences.last(), words)
        }

        /**
         * Lubatud üks täheviga (5+ tähte): „saada“ ≈ „saata“, „sada“; „send it“ ≈ „sent it“.
         * Ühesõnaline käsk võib olla kuni 3-sõnalise lause viimane sõna ja pöördes („ah ja lõpetage“, „lõpetaja“).
         */
        fun matches(text: String, words: List<String>): Boolean {
            val n = norm(text)
            if (n.isEmpty()) return false
            val tokens = n.split(' ')
            return words.any { w ->
                val m = norm(w)
                if (m.isEmpty()) return@any false
                if (m == n || (m.length >= 5 && distance(m, n) <= 1) || n == "$m $m") return@any true
                if (' ' in m || m.length < 5 || tokens.size !in 1..3) return@any false
                val last = tokens.last()
                val stem = m.dropLast(1) // „lõpet“, „saad“
                (last.startsWith(stem) && last.length <= m.length + 2) || distance(m, last) <= 1
            }
        }

        /** Levenshtein; > 1 erinevuse korral piisab teadmisest, et see on > 1. */
        fun distance(a: String, b: String): Int {
            if (kotlin.math.abs(a.length - b.length) > 1) return 2
            var prev = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                val cur = IntArray(b.length + 1)
                cur[0] = i
                for (j in 1..b.length) {
                    cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                }
                prev = cur
            }
            return prev[b.length]
        }

        fun norm(s: String): String =
            s.lowercase().filter { it.isLetter() || it == ' ' }.split(' ').filter { it.isNotEmpty() }.joinToString(" ")

        /** Maci `--words` testjuhtumid: tekst, saada?, lõpeta?. Tagastab vigade arvu. */
        fun selfTestWords(log: (String) -> Unit): Int {
            val magic = listOf("saada", "send it")
            val stop = listOf("lõpeta", "stop dictation")
            val cases = listOf(
                Triple("Saada.", true, false), Triple("Sada.", true, false), Triple("Saata!", true, false),
                Triple("Send it.", true, false), Triple("No okei saada seega.", false, false),
                Triple("Ma tahan sulle pilti saada.", false, false), Triple("Lõpeta.", false, true),
                Triple("Lõpetaja.", false, true), Triple("Ah ja lõpetage.", false, true), Triple("Lõpetan.", false, true),
                Triple("Stop dictation.", false, true), Triple("Me lõpetasime kell üheksa ja läksime koju.", false, false),
                Triple("Sajad inimesed.", false, false),
            )
            var bad = 0
            for ((t, send, st) in cases) {
                val a = matches(t, magic); val b = matches(t, stop)
                val ok = a == send && b == st
                if (!ok) bad++
                log("${if (ok) "✓" else "✗"} $t  saada=$a lõpeta=$b")
            }
            return bad
        }
    }
}
