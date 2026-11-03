package ee.kirjuta.offline.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Suvaline helifail (WAV, MP3, M4A/AAC, OGG/Opus, FLAC – mida Android oskab) -> 16 kHz mono 16-bit WAV.
 * Kasutab Androidi enda dekoodreid, lisateeke pole vaja.
 */
object Decoder {
    fun decodeToWav(ctx: Context, uri: Uri, out: File, onProgress: (Float) -> Unit) {
        val ex = MediaExtractor()
        ex.setDataSource(ctx, uri, null)
        val track = (0 until ex.trackCount).firstOrNull {
            ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: throw IllegalArgumentException("Failis pole heliriba")
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        val mime = fmt.getString(MediaFormat.KEY_MIME)!!
        val durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(fmt, null, null, 0)
        codec.start()

        var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var floatPcm = false
        var resampler = Resampler(rate)
        val writer = WavWriter(out)
        val outBuf = ShortArray(8192)
        var outLen = 0
        val emit: (Short) -> Unit = { v ->
            outBuf[outLen++] = v
            if (outLen == outBuf.size) {
                writer.write(outBuf, outLen); outLen = 0
            }
        }

        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        try {
            while (!outputDone) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                            if (durationUs > 0) onProgress((ex.sampleTime.toFloat() / durationUs).coerceIn(0f, 1f))
                            ex.advance()
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        floatPcm = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        resampler = Resampler(rate)
                    }
                    o >= 0 -> {
                        val b = codec.getOutputBuffer(o)!!.order(ByteOrder.LITTLE_ENDIAN)
                        b.position(info.offset); b.limit(info.offset + info.size)
                        if (floatPcm) {
                            val fb = b.asFloatBuffer()
                            while (fb.remaining() >= channels) {
                                var sum = 0f
                                repeat(channels) { sum += fb.get() }
                                resampler.push(sum / channels, emit)
                            }
                        } else {
                            val sb = b.asShortBuffer()
                            while (sb.remaining() >= channels) {
                                var sum = 0f
                                repeat(channels) { sum += sb.get() / 32768f }
                                resampler.push(sum / channels, emit)
                            }
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            if (outLen > 0) writer.write(outBuf, outLen)
        } finally {
            writer.close()
            codec.stop(); codec.release()
            ex.release()
        }
        onProgress(1f)
    }
}

/** Lineaarne ümberdiskreetimine 16 kHz-le + madalpääsfilter (vältimaks moonutust kõrgemalt sageduselt). */
private class Resampler(inRate: Int) {
    private val step = inRate / 16000.0
    private var t = 0.0
    private var prev = 0f
    private var have = false
    private val lp: Biquad? = if (inRate > 16000) Biquad.lowpass(inRate, 7200.0) else null

    fun push(x0: Float, out: (Short) -> Unit) {
        val x = lp?.process(x0) ?: x0
        if (!have) {
            prev = x; have = true; return
        }
        while (t <= 1.0) {
            val v = prev + (x - prev) * t.toFloat()
            out((v * 32767f).coerceIn(-32768f, 32767f).toInt().toShort())
            t += step
        }
        t -= 1.0
        prev = x
    }
}

private class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0
    fun process(x: Float): Float {
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1; x1 = x.toDouble(); y2 = y1; y1 = y
        return y.toFloat()
    }

    companion object {
        fun lowpass(rate: Int, fc: Double, q: Double = 1 / sqrt(2.0)): Biquad {
            val w = 2 * PI * fc / rate
            val alpha = sin(w) / (2 * q)
            val c = cos(w)
            val a0 = 1 + alpha
            return Biquad((1 - c) / 2 / a0, (1 - c) / a0, (1 - c) / 2 / a0, -2 * c / a0, (1 - alpha) / a0)
        }
    }
}

/** Loeb 16 kHz mono WAV-i tükkhaaval. */
class WavReader(file: File) : AutoCloseable {
    private val raf = RandomAccessFile(file, "r")
    val totalSamples: Long = (raf.length() - 44) / 2

    fun read(startSample: Long, count: Int): ShortArray {
        val n = count.coerceAtMost((totalSamples - startSample).coerceAtLeast(0).toInt())
        val bytes = ByteArray(n * 2)
        raf.seek(44 + startSample * 2)
        raf.readFully(bytes)
        return ShortArray(n) { i -> ((bytes[2 * i].toInt() and 0xff) or (bytes[2 * i + 1].toInt() shl 8)).toShort() }
    }

    override fun close() = raf.close()
}
