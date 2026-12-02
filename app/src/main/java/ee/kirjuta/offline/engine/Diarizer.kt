package ee.kirjuta.offline.engine

import android.content.Context
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import ee.kirjuta.offline.audio.WavReader
import ee.kirjuta.offline.data.AppLog
import ee.kirjuta.offline.data.Segment
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Kõnelejate eristamine (sherpa-onnx): pyannote segmenteerimine + wespeaker hääle-"sõrmejälg" + rühmitamine.
 * Keelest sõltumatu. Mudelid on APK assets'is (diar/).
 */
object Diarizer {
    const val OFF = 0
    const val AUTO = -1

    /** Lävend automaatrežiimis – valitud 2 kõnelejaga eestikeelse salvestise peal (0,8 = sama tulemus kui "2"). */
    private const val AUTO_THRESHOLD = 0.8f

    /** Kogu heli peab mahtuma mällu (float[]): ~90 min = 350 MB. */
    const val MAX_MINUTES = 90

    /** Automaatrežiimis liidetakse rühm, millel on alla selle osa kogu kõnest, ajaliselt lähima kõnelejaga (Maci port). */
    private const val MINOR_SHARE = 0.08

    private const val EMB_MODEL = "diar/embedding.onnx"

    data class Turn(val startMs: Long, val endMs: Long, val speaker: Int)

    /** Kogu heli float-massiivina (piir [MAX_MINUTES]). */
    fun loadSamples(wav: File): FloatArray = WavReader(wav).use { r ->
            require(r.totalSamples <= MAX_MINUTES * 60L * 16000) { "Kõnelejate eristamine töötab kuni $MAX_MINUTES min salvestistega" }
            // loe plokkhaaval otse float-massiivi (mitte kogu short[] korraga – poole väiksem mälutipp)
            val out = FloatArray(r.totalSamples.toInt())
            var pos = 0
            while (pos < out.size) {
                val block = r.read(pos.toLong(), minOf(160_000, out.size - pos))
                for (i in block.indices) out[pos + i] = block[i] / 32768f
                pos += block.size
            }
            out
        }

    fun run(ctx: Context, wav: File, speakers: Int, onProgress: (Float) -> Unit): List<Turn> =
        run(ctx, loadSamples(wav), speakers, onProgress)

    fun run(ctx: Context, samples: FloatArray, speakers: Int, onProgress: (Float) -> Unit): List<Turn> {
        val config = OfflineSpeakerDiarizationConfig(
            OfflineSpeakerSegmentationModelConfig(
                OfflineSpeakerSegmentationPyannoteModelConfig("diar/segmentation.int8.onnx", 0.5f), 4, false, "cpu"
            ),
            SpeakerEmbeddingExtractorConfig("diar/embedding.onnx", 4, false, "cpu"),
            FastClusteringConfig(if (speakers > 0) speakers else -1, AUTO_THRESHOLD, false),
            0.3f, 0.5f,
        )
        val t0 = System.currentTimeMillis()
        val sd = OfflineSpeakerDiarization(ctx.assets, config)
        try {
            // NB: processWithCallback jookseb selle AAR-iga Androidis kokku (JNI ei leia tagasikutset) -> process()
            onProgress(-1f)
            val result = sd.process(samples)
            var turns = result.map { Turn((it.start * 1000).toLong(), (it.end * 1000).toLong(), it.speaker) }
                .sortedBy { it.startMs }
            if (speakers <= 0) turns = mergeMinor(turns)
            AppLog.i("KirjutaDiar", "%.0f s audio, speakers=%d -> %d turns, %d speakers in %d ms".format(
                samples.size / 16000.0, speakers, turns.size, turns.map { it.speaker }.distinct().size,
                System.currentTimeMillis() - t0))
            return renumberByFirstAppearance(turns)
        } finally {
            sd.release()
        }
    }

    /** Väga vähe rääkinud „kõneleja“ on enamasti sama inimene teises akustikas (nt kaugemal mikrofonist). */
    private fun mergeMinor(turns: List<Turn>): List<Turn> {
        val dur = HashMap<Int, Long>()
        for (t in turns) dur[t.speaker] = (dur[t.speaker] ?: 0) + t.endMs - t.startMs
        val total = maxOf(1L, dur.values.sum()).toDouble()
        val minor = dur.filter { it.value / total < MINOR_SHARE }.keys
        if (minor.isEmpty() || minor.size >= dur.size) return turns
        val major = turns.filter { it.speaker !in minor }
        return turns.map { t ->
            if (t.speaker !in minor) t else {
                val mid = (t.startMs + t.endMs) / 2
                t.copy(speaker = major.minBy { abs((it.startMs + it.endMs) / 2 - mid) }.speaker)
            }
        }
    }

    /**
     * Kõnelejad olemasolevale tekstile (tekst jääb samaks). speakers: AUTO, 1 = kõik üks kõneleja, 2–5 täpne arv.
     * AUTO: pyannote pöörded → lause kaupa kattumine → hääle järgi üle vaadatud.
     * Täpne arv: laused rühmitatakse hääle järgi (töötab ka siis, kui pyannote vahetusi ei leia – muusika, kõlarid).
     */
    fun assignSpeakers(ctx: Context, wav: File, segs: List<Segment>, speakers: Int, onProgress: (Float) -> Unit): List<Segment> {
        if (segs.isEmpty()) return segs
        if (speakers == 1) return segs.map { it.copy(speaker = 0) }
        val samples = loadSamples(wav)
        if (speakers > 1) return clusterSentences(ctx, segs, samples, speakers)
        val turns = run(ctx, samples, AUTO, onProgress)
        if (turns.map { it.speaker }.distinct().size < 2) return segs.map { it.copy(speaker = 0) }
        return assignByVoice(ctx, segs, turns, samples)
    }

    // --- hääle-„sõrmejälg“ lause kaupa (Maci Diarizer.swift port) ---

    /** Normaliseeritud sõrmejälg iga lause kohta (lühikese lause ümbrust laiendatakse 1 s-ni); null = ei saanud. */
    private fun embeddings(ctx: Context, segs: List<Segment>, samples: FloatArray): List<FloatArray?> {
        val e = runCatching { SpeakerEmbeddingExtractor(ctx.assets, SpeakerEmbeddingExtractorConfig(EMB_MODEL, 4, false, "cpu")) }
            .getOrElse { AppLog.i("KirjutaDiar", "embedding: ${it.message}"); return segs.map { null } }
        try {
            return segs.map { seg ->
                var a = (seg.startMs * 16).toInt().coerceIn(0, samples.size)
                var b = (seg.endMs * 16).toInt().coerceIn(0, samples.size)
                if (b - a < 16000) {
                    val pad = (16000 - (b - a)) / 2; a = maxOf(0, a - pad); b = minOf(samples.size, b + pad)
                }
                if (b - a < 8000) return@map null
                val st = e.createStream()
                try {
                    st.acceptWaveform(samples.copyOfRange(a, b), 16000)
                    st.inputFinished()
                    if (e.isReady(st)) normalized(e.compute(st)) else null
                } finally { st.release() }
            }
        } finally { e.release() }
    }

    private fun normalized(v: FloatArray): FloatArray {
        var n = 0f; for (x in v) n += x * x
        val d = maxOf(1e-6f, sqrt(n)); return FloatArray(v.size) { v[it] / d }
    }

    private fun dot(x: FloatArray, y: FloatArray): Float { var t = 0f; for (i in x.indices) t += x[i] * y[i]; return t }
    private fun dur(s: Segment) = s.endMs - s.startMs

    /** Kõnelejate keskmised sõrmejäljed (ainult ≥ 1,5 s lausetest – lühikeste oma on mürane; kaal = pikkus). */
    private fun centroids(segs: List<Segment>, embs: List<FloatArray?>): Map<Int, FloatArray> {
        val cent = HashMap<Int, FloatArray>()
        segs.forEachIndexed { i, seg ->
            val v = embs[i] ?: return@forEachIndexed
            if (dur(seg) < 1500) return@forEachIndexed
            val w = minOf(10_000L, dur(seg)) / 1000f
            val c = cent.getOrPut(seg.speaker) { FloatArray(v.size) }
            for (k in v.indices) c[k] += v[k] * w
        }
        return cent.mapValues { normalized(it.value) }
    }

    /** k-keskmised: iga lause lähima keskmise juurde, kuni midagi ei muutu (max 5 korda). */
    private fun refineByVoice(segs: List<Segment>, embs: List<FloatArray?>): List<Segment> {
        var out = segs
        repeat(5) {
            val cent = centroids(out, embs)
            if (cent.size < 2) return renumber(out)
            var changed = 0
            out = out.mapIndexed { i, seg ->
                val v = embs[i] ?: return@mapIndexed seg
                val best = cent.maxBy { dot(v, it.value) }.key
                if (best != seg.speaker) changed++
                seg.copy(speaker = best)
            }
            if (changed == 0) return renumber(out)
        }
        return renumber(out)
    }

    /** Kõneleja 0 = see, kes räägib esimesena. */
    private fun renumber(segs: List<Segment>): List<Segment> {
        val map = LinkedHashMap<Int, Int>()
        segs.forEach { if (it.speaker !in map) map[it.speaker] = map.size }
        return segs.map { it.copy(speaker = map[it.speaker]!!) }
    }

    /** Pyannote liidab lühikesed vahelesegamised sageli naabri pöördega; lause kaupa võrdlus leiab need üles. */
    fun assignByVoice(ctx: Context, segs: List<Segment>, turns: List<Turn>, samples: FloatArray): List<Segment> {
        val out = assign(segs, turns)
        if (out.map { it.speaker }.distinct().size < 2) return out
        val t0 = System.currentTimeMillis()
        val res = refineByVoice(out, embeddings(ctx, out, samples))
        AppLog.i("KirjutaDiar", "lausete kaupa üle vaadatud ${out.size} lauset, ${System.currentTimeMillis() - t0} ms")
        return res
    }

    /** Täpne arv: keskmise sidemega aglomeratiivne rühmitus ≥ 1,5 s lausetel, siis k-keskmised. */
    fun clusterSentences(ctx: Context, segs: List<Segment>, samples: FloatArray, k: Int): List<Segment> {
        val t0 = System.currentTimeMillis()
        if (k < 2 || segs.size < 2) return segs.map { it.copy(speaker = 0) }
        val embs = embeddings(ctx, segs, samples)
        var minDur = 1500L
        var idx: List<Int>
        while (true) {
            idx = segs.indices.filter { dur(segs[it]) >= minDur && embs[it] != null }
            if (idx.size >= k || minDur <= 300) break
            minDur /= 2
        }
        if (idx.size < k) return segs
        // keskmine side Lance–Williamsi uuendusega: O(n²) mälu, O(n³) halvimal juhul (n = pikad laused)
        val n = idx.size
        val sim = Array(n) { i -> FloatArray(n) { j -> if (i == j) 0f else dot(embs[idx[i]]!!, embs[idx[j]]!!) } }
        val size = IntArray(n) { 1 }
        val alive = BooleanArray(n) { true }
        val members = Array(n) { mutableListOf(idx[it]) }
        var count = n
        while (count > k) {
            var best = Float.NEGATIVE_INFINITY; var bx = -1; var by = -1
            for (x in 0 until n) if (alive[x]) for (y in x + 1 until n) if (alive[y] && sim[x][y] > best) {
                best = sim[x][y]; bx = x; by = y
            }
            for (z in 0 until n) if (alive[z] && z != bx && z != by) {
                val v = (size[bx] * sim[bx][z] + size[by] * sim[by][z]) / (size[bx] + size[by])
                sim[bx][z] = v; sim[z][bx] = v
            }
            size[bx] += size[by]; members[bx].addAll(members[by]); alive[by] = false; count--
        }
        val clusters = (0 until n).filter { alive[it] }.map { members[it] }
        val lab = HashMap<Int, Int>()
        clusters.forEachIndexed { c, m -> m.forEach { lab[it] = c } }
        val cent = clusters.mapIndexed { c, m ->
            val acc = FloatArray(embs[m[0]]!!.size)
            for (i in m) { val w = minOf(10_000L, dur(segs[i])) / 1000f; val v = embs[i]!!; for (q in v.indices) acc[q] += v[q] * w }
            c to normalized(acc)
        }.toMap()
        val first = segs.mapIndexed { i, seg ->
            val spk = lab[i] ?: embs[i]?.let { v -> cent.maxBy { dot(v, it.value) }.key } ?: 0
            seg.copy(speaker = spk)
        }
        val out = refineByVoice(first, embs)
        AppLog.i("KirjutaDiar", "laused rühmitatud $k kõnelejaks: ${segs.size} lauset, ${System.currentTimeMillis() - t0} ms")
        return out
    }

    /** Kõneleja 1 = see, kes räägib esimesena. */
    private fun renumberByFirstAppearance(turns: List<Turn>): List<Turn> {
        val map = LinkedHashMap<Int, Int>()
        turns.forEach { if (it.speaker !in map) map[it.speaker] = map.size }
        return turns.map { it.copy(speaker = map[it.speaker]!!) }
    }

    /** Iga tekstilõik saab kõneleja, kelle hääl selle ajaga kõige rohkem kattub (või lähima). */
    fun assign(segments: List<Segment>, turns: List<Turn>): List<Segment> {
        if (turns.isEmpty()) return segments
        return segments.map { seg ->
            val overlap = HashMap<Int, Long>()
            for (t in turns) {
                if (t.endMs <= seg.startMs) continue
                if (t.startMs >= seg.endMs) break
                val o = minOf(t.endMs, seg.endMs) - maxOf(t.startMs, seg.startMs)
                if (o > 0) overlap[t.speaker] = (overlap[t.speaker] ?: 0) + o
            }
            val spk = overlap.maxByOrNull { it.value }?.key
                ?: turns.minByOrNull { t ->
                    val mid = (seg.startMs + seg.endMs) / 2
                    minOf(kotlin.math.abs(t.startMs - mid), kotlin.math.abs(t.endMs - mid))
                }!!.speaker
            seg.copy(speaker = spk)
        }
    }
}
