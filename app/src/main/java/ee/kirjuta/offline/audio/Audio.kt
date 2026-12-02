package ee.kirjuta.offline.audio

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.sqrt

const val SAMPLE_RATE = 16000
const val FRAME = 480 // 30 ms

/** Tükk heli, mis läheb transkribeerimisele. startMs = asukoht sessiooni algusest. */
class Chunk(val startMs: Long, val samples: ShortArray) {
    val durationMs: Long get() = samples.size * 1000L / SAMPLE_RATE
    val endMs: Long get() = startMs + durationMs
    operator fun plus(other: Chunk) = Chunk(startMs, samples + other.samples)
    fun toFloats() = FloatArray(samples.size) { samples[it] / 32768f }
}

/** 16 kHz mono 16-bit WAV, kirjutatakse jooksvalt (päist uuendatakse aeg-ajalt, et katkestus ei rikuks faili). */
class WavWriter(file: File) : Closeable {
    private val raf = RandomAccessFile(file, "rw").apply { setLength(0); write(header(0)) }
    private val bytes = ByteBuffer.allocate(FRAME * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
    var dataBytes = 0L
        private set

    fun write(buf: ShortArray, n: Int) {
        bytes.clear()
        for (i in 0 until n) bytes.putShort(buf[i])
        raf.write(bytes.array(), 0, n * 2)
        dataBytes += n * 2
    }

    fun updateHeader() {
        val pos = raf.filePointer
        raf.seek(0)
        raf.write(header(dataBytes))
        raf.seek(pos)
    }

    override fun close() {
        updateHeader()
        raf.close()
    }

    companion object {
        fun header(dataLen: Long): ByteArray {
            val b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            b.put("RIFF".toByteArray()); b.putInt((36 + dataLen).toInt())
            b.put("WAVE".toByteArray()); b.put("fmt ".toByteArray())
            b.putInt(16); b.putShort(1); b.putShort(1)
            b.putInt(SAMPLE_RATE); b.putInt(SAMPLE_RATE * 2)
            b.putShort(2); b.putShort(16)
            b.put("data".toByteArray()); b.putInt(dataLen.toInt())
            return b.array()
        }

        /** Kui äpp katkes salvestamise ajal, paranda päise pikkused. */
        fun repair(file: File) {
            if (!file.exists() || file.length() < 44) return
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(40)
                val b = ByteArray(4); raf.readFully(b)
                val stored = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
                val actual = file.length() - 44
                if (stored != actual) {
                    raf.seek(0); raf.write(header(actual))
                }
            }
        }
    }
}

/**
 * Lihtne energiapõhine VAD: jälgib mürataset ja lõikab kõne pauside kohalt tükkideks.
 * - paus >= PAUSE_MS pärast vähemalt MIN_MS heli -> tükk valmis
 * - tükk >= MAX_MS -> lõika vaikseima koha pealt viimase 4 s sees
 * - ainult vaikus -> visatakse ära (ei koorma mudelit)
 */
class Chunker(
    private val minMs: Int = MIN_MS,
    private val pauseMs: Int = PAUSE_MS,
    private val maxMs: Int = MAX_MS,
    /** Vähim kõne hulk tükis. Dikteerimisel 200 ms, et lühike „saada“ tuleks eraldi tükina. */
    private val minSpeechMs: Int = 500,
    /** Absoluutne kõnelävi (RMS). TÄPSUSTA kõnelõikude leidmisel 40, et vaikne kõne ei jääks vahele (nagu Macis). */
    private val minLevel: Double = 120.0,
    private val emit: (Chunk) -> Unit,
) {
    companion object {
        const val MIN_MS = 1500
        const val PAUSE_MS = 420
        const val MAX_MS = 12000
        const val PREROLL_MS = 300
    }

    private val capacity = SAMPLE_RATE * (maxMs / 1000 + 2)
    private val buf = ShortArray(capacity)
    private var len = 0
    private val rms = FloatArray(capacity / FRAME + 1)
    private val isSpeech = BooleanArray(capacity / FRAME + 1)
    private val frames get() = len / FRAME
    private var startSample = 0L // buf[0] absoluutne asukoht
    private var noiseFloor = -1.0
    private var silenceRun = 0 // kaadrites
    private var speechFrames = 0

    /** feed() saab alati täpselt FRAME näidist. Tagastab taseme 0..1 visualiseerimiseks. */
    fun feed(frame: ShortArray): Float {
        var sum = 0.0
        for (s in frame) sum += s.toDouble() * s
        val r = sqrt(sum / FRAME)
        if (noiseFloor < 0) noiseFloor = r
        noiseFloor = if (r < noiseFloor) noiseFloor * 0.9 + r * 0.1 else noiseFloor + (r - noiseFloor) * 0.002
        val speech = r > max(noiseFloor * 1.8, minLevel)

        val f = frames
        System.arraycopy(frame, 0, buf, len, FRAME)
        len += FRAME
        rms[f] = r.toFloat()
        isSpeech[f] = speech
        if (speech) {
            speechFrames++; silenceRun = 0
        } else silenceRun++

        val lenMs = frames * 30
        when {
            speechFrames == 0 && lenMs >= 2000 -> dropSilence()
            lenMs >= minMs && silenceRun * 30 >= pauseMs && speechFrames * 30 >= minSpeechMs -> {
                val keep = (silenceRun - 8).coerceAtLeast(0) // jäta ~240 ms vaikust tüki lõppu
                cut(frames - keep)
            }
            lenMs >= maxMs -> cut(quietestFrame(frames - 3000 / 30, frames))
        }
        return (r / 6000.0).coerceIn(0.0, 1.0).toFloat()
    }

    fun flush() {
        if (speechFrames * 30 >= minSpeechMs) cut(frames)
        startSample += len
        len = 0
        speechFrames = 0
        silenceRun = 0
    }

    /** Pooleliolev kõne jooksva teksti jaoks; null = liiga vähe kõnet või lõplik tükk on kohe tulemas. */
    fun pending(): Chunk? {
        if (speechFrames * 30 < 700 || len == 0 || silenceRun * 30 >= maxOf(210, pauseMs - 400)) return null
        return Chunk(startSample * 1000 / SAMPLE_RATE, buf.copyOf(len))
    }

    private fun quietestFrame(from: Int, to: Int): Int {
        var best = to
        var bestV = Float.MAX_VALUE
        for (i in from.coerceAtLeast(1) until to) {
            if (rms[i] < bestV) {
                bestV = rms[i]; best = i
            }
        }
        return best
    }

    private fun cut(atFrame: Int) {
        val at = atFrame * FRAME
        emit(Chunk(startSample * 1000 / SAMPLE_RATE, buf.copyOf(at)))
        shift(atFrame)
    }

    private fun dropSilence() {
        val keepFrames = PREROLL_MS / 30
        shift(frames - keepFrames)
    }

    private fun shift(nFrames: Int) {
        val n = nFrames * FRAME
        System.arraycopy(buf, n, buf, 0, len - n)
        val remainingFrames = frames - nFrames
        System.arraycopy(rms, nFrames, rms, 0, remainingFrames)
        System.arraycopy(isSpeech, nFrames, isSpeech, 0, remainingFrames)
        len -= n
        startSample += n
        speechFrames = 0
        silenceRun = 0
        for (i in 0 until remainingFrames) {
            if (isSpeech[i]) {
                speechFrames++; silenceRun = 0
            } else silenceRun++
        }
    }
}
