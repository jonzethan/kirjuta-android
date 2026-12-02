package ee.kirjuta.offline

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import ee.kirjuta.offline.audio.Chunk
import ee.kirjuta.offline.audio.Chunker
import ee.kirjuta.offline.audio.FRAME
import ee.kirjuta.offline.audio.SAMPLE_RATE
import ee.kirjuta.offline.audio.WavWriter
import ee.kirjuta.offline.data.AppState
import ee.kirjuta.offline.data.ModelStore
import ee.kirjuta.offline.data.Segment
import ee.kirjuta.offline.data.Sessions
import ee.kirjuta.offline.data.UiState
import ee.kirjuta.offline.engine.Engine
import ee.kirjuta.offline.engine.LangTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Esiplaaniteenus: salvestab mikrofoni (ka lukus ekraaniga), kirjutab WAV-i,
 * lõikab kõne tükkideks ja transkribeerib need järjest.
 */
class RecordingService : Service() {
    companion object {
        private const val TAG = "KirjutaService"
        private const val ACTION_START = "ee.kirjuta.offline.START"
        private const val ACTION_STOP = "ee.kirjuta.offline.STOP"
        private const val CHANNEL = "recording"
        private const val NOTIF_ID = 1
        private const val MAX_MERGE_SAMPLES = 28 * SAMPLE_RATE

        fun start(ctx: Context) =
            ContextCompat.startForegroundService(ctx, Intent(ctx, RecordingService::class.java).setAction(ACTION_START))

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, RecordingService::class.java).setAction(ACTION_STOP))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val running = AtomicBoolean(false)
    private val queuedSamples = AtomicLong(0)
    private var chunks = Channel<Chunk>(Channel.UNLIMITED)
    private var wakeLock: PowerManager.WakeLock? = null
    private var startedAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (!running.get() && !AppState.state.value.finishing) begin()
            ACTION_STOP -> end()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        ee.kirjuta.offline.data.AppLog.init(applicationContext)
        startedAt = System.currentTimeMillis()
        startForeground(NOTIF_ID, notification("Salvestab ja kirjutab…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)

        val model = ModelStore.find(this)
        if (AppState.state.value.dictating) {
            AppState.update { it.copy(error = "Dikteerimine käib – lõpeta see enne salvestamist", recording = false) }
            shutdown(); return
        }
        if (!RefineQueue.interrupt()) { // TÄPSUSTA katkestatakse ja jätkub hiljem; importi mitte
            AppState.update { it.copy(error = "Faili kirjutamine käib – oota, kuni see lõpeb", recording = false) }
            shutdown(); return
        }
        if (model == null) {
            AppState.update { it.copy(error = "Mudel puudub", recording = false) }
            shutdown(); return
        }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kirjuta:rec").apply { acquire(6 * 60 * 60 * 1000L) }

        val dir = Sessions.create(this)
        val lang = ee.kirjuta.offline.data.Settings.lang(this)
        val tracker = LangTracker(lang)
        Sessions.setLang(dir, tracker.current)
        chunks = Channel(Channel.UNLIMITED)
        queuedSamples.set(0)
        running.set(true)
        AppState.update {
            it.copy(
                recording = true, finishing = false, sessionDir = dir, segments = emptyList(), lang = tracker.current,
                elapsedMs = 0, backlogMs = 0, error = null, levels = List(UiState.LEVELS) { 0f },
            )
        }

        scope.launch { worker(model, dir, tracker) }
        thread(name = "capture", priority = Thread.MAX_PRIORITY) { capture(dir) }
    }

    private fun end() {
        if (!running.getAndSet(false)) return
        AppState.update { it.copy(recording = false, finishing = true) }
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification("Lõpetab kirjutamist…"))
    }

    @SuppressLint("MissingPermission")
    private fun capture(dir: File) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = maxOf(minBuf, SAMPLE_RATE) * 2
        var rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            rec = AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
        }
        val writer = WavWriter(Sessions.audio(dir))
        val chunker = Chunker { c ->
            queuedSamples.addAndGet(c.samples.size.toLong())
            chunks.trySend(c)
        }
        val frame = ShortArray(FRAME)
        val levels = ArrayDeque(List(UiState.LEVELS) { 0f })
        var total = 0L
        var lastHeader = 0L
        var frameCount = 0
        try {
            rec.startRecording()
            while (running.get()) {
                var off = 0
                while (off < FRAME) {
                    val n = rec.read(frame, off, FRAME - off)
                    if (n < 0) throw IllegalStateException("AudioRecord.read = $n")
                    off += n
                }
                writer.write(frame, FRAME)
                val level = chunker.feed(frame)
                total += FRAME
                levels.removeFirst(); levels.addLast(level)
                if (++frameCount % 2 == 0) {
                    val snapshot = levels.toList()
                    val backlog = queuedSamples.get() * 1000 / SAMPLE_RATE
                    AppState.update { it.copy(elapsedMs = total * 1000 / SAMPLE_RATE, levels = snapshot, backlogMs = backlog) }
                }
                if (total - lastHeader > SAMPLE_RATE * 5) {
                    writer.updateHeader(); lastHeader = total
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "capture failed", e)
            ee.kirjuta.offline.data.AppLog.i(TAG, "capture failed: ${e.message}")
            AppState.update { it.copy(error = "Mikrofon: ${e.message}") }
            running.set(false)
            AppState.update { it.copy(recording = false, finishing = true) }
        } finally {
            runCatching { rec.stop() }
            rec.release()
            writer.close()
            chunker.flush()
            chunks.close()
            AppState.update { it.copy(levels = List(UiState.LEVELS) { 0f }) }
        }
    }

    private suspend fun worker(model: File, dir: File, lang: LangTracker) {
        AppState.update { it.copy(modelLoading = true) }
        val ok = Engine.ensureLoaded(model)
        AppState.update { it.copy(modelLoading = false, modelError = if (ok) null else "Mudelit ei saanud laadida") }
        val queue = ArrayDeque<Chunk>()
        while (true) {
            if (queue.isEmpty()) {
                val c = chunks.receiveCatching().getOrNull() ?: break
                queue.addLast(c)
            }
            while (true) {
                val c = chunks.tryReceive().getOrNull() ?: break
                queue.addLast(c)
            }
            // Kui töö jääb maha, liida järjekorras olevad tükid kokku (kuni 28 s) – üks pikem tükk on odavam.
            var merged = queue.removeFirst()
            while (queue.isNotEmpty() && merged.samples.size + queue.first().samples.size <= MAX_MERGE_SAMPLES) {
                merged += queue.removeFirst()
            }
            if (!ok) {
                queuedSamples.addAndGet(-merged.samples.size.toLong()); continue
            }
            AppState.update { it.copy(processing = true) }
            val floats = merged.toFloats()
            // automaatne keel: tuvastus maksab telefonis ~1 s, seega mahajäämisel jäetakse eelmine keel
            val l = runCatching { lang.resolve(floats, detect = queuedSamples.get() - merged.samples.size < 3L * SAMPLE_RATE) }.getOrDefault(lang.current)
            lang.account(l, floats.size)
            val text = runCatching { Engine.transcribe(floats, l) }
                .onFailure { Log.e(TAG, "transcribe", it) }.getOrDefault(emptyList())
                .joinToString(" ") { it.text }
            queuedSamples.addAndGet(-merged.samples.size.toLong())
            val backlog = queuedSamples.get() * 1000 / SAMPLE_RATE
            if (text.any { it.isLetterOrDigit() }) {
                val seg = Segment(merged.startMs, merged.endMs, text)
                Sessions.appendSegment(dir, seg)
                AppState.update { it.copy(segments = it.segments + seg, processing = false, backlogMs = backlog, lang = l) }
            } else {
                AppState.update { it.copy(processing = false, backlogMs = backlog) }
            }
        }
        Sessions.setLang(dir, lang.dominant)
        AppState.update { it.copy(finishing = false, processing = false, backlogMs = 0) }
        shutdown()
        // täpne ülekirjutus taustal (seadetes AUTO-TÄPSUSTUS); muidu jätka järjekorda
        if (ee.kirjuta.offline.data.Settings.autoRefine(this) && Sessions.durationMs(dir) >= 3000 && Sessions.loadSegments(dir).isNotEmpty()) {
            RefineQueue.addFirst(applicationContext, dir)
        } else RefineQueue.startNext(applicationContext)
    }

    private fun shutdown() {
        running.set(false)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Salvestamine", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_rec)
            .setContentTitle("Kirjuta · REC")
            .setContentText(text)
            .setWhen(startedAt)
            .setUsesChronometer(true)
            .setShowWhen(true)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stat_rec), "Lõpeta", stop).build())
            .build()
    }
}
