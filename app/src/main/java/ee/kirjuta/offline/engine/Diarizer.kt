package ee.kirjuta.offline.engine

import android.content.Context
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import ee.kirjuta.offline.audio.WavReader
import ee.kirjuta.offline.data.AppLog
import ee.kirjuta.offline.data.Segment
import java.io.File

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

    data class Turn(val startMs: Long, val endMs: Long, val speaker: Int)

    fun run(ctx: Context, wav: File, speakers: Int, onProgress: (Float) -> Unit): List<Turn> {
        val samples = WavReader(wav).use { r ->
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
            val turns = result.map { Turn((it.start * 1000).toLong(), (it.end * 1000).toLong(), it.speaker) }
                .sortedBy { it.startMs }
            AppLog.i("KirjutaDiar", "%.0f s audio, speakers=%d -> %d turns, %d speakers in %d ms".format(
                samples.size / 16000.0, speakers, turns.size, turns.map { it.speaker }.distinct().size,
                System.currentTimeMillis() - t0))
            return renumberByFirstAppearance(turns)
        } finally {
            sd.release()
        }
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
