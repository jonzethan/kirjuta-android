package ee.kirjuta.offline

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.content.ContextCompat
import ee.kirjuta.offline.audio.Decoder
import ee.kirjuta.offline.audio.SAMPLE_RATE
import ee.kirjuta.offline.audio.WavReader
import ee.kirjuta.offline.data.AppLog
import ee.kirjuta.offline.data.AppState
import ee.kirjuta.offline.engine.Diarizer
import ee.kirjuta.offline.data.Job
import ee.kirjuta.offline.data.ModelStore
import ee.kirjuta.offline.data.Segment
import ee.kirjuta.offline.data.Sessions
import ee.kirjuta.offline.engine.Engine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Taustatöö: helifaili import + transkribeerimine, või olemasoleva salvestise TÄPSUSTA
 * (kogu heli uuesti täis 30 s akende ja beam searchiga – aeglasem, aga täpsem).
 */
class FileJobService : Service() {
    companion object {
        private const val TAG = "KirjutaJob"
        private const val ACTION_IMPORT = "ee.kirjuta.offline.IMPORT"
        private const val ACTION_REFINE = "ee.kirjuta.offline.REFINE"
        private const val ACTION_DIARIZE = "ee.kirjuta.offline.DIARIZE"
        private const val CHANNEL = "jobs"
        private const val NOTIF_ID = 2
        private const val WINDOW = 30 * SAMPLE_RATE
        private const val MIN_ADVANCE = 3L * SAMPLE_RATE

        /** speakers: Diarizer.OFF (0) = ei erista, Diarizer.AUTO (-1), või täpne arv. */
        fun import(ctx: Context, uri: Uri, lang: String, speakers: Int) = ContextCompat.startForegroundService(
            ctx, Intent(ctx, FileJobService::class.java).setAction(ACTION_IMPORT).setData(uri)
                .putExtra("lang", lang).putExtra("speakers", speakers).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        )

        fun refine(ctx: Context, dir: File, speakers: Int) = ContextCompat.startForegroundService(
            ctx, Intent(ctx, FileJobService::class.java).setAction(ACTION_REFINE).putExtra("dir", dir.absolutePath)
                .putExtra("speakers", speakers)
        )

        fun diarize(ctx: Context, dir: File, speakers: Int) = ContextCompat.startForegroundService(
            ctx, Intent(ctx, FileJobService::class.java).setAction(ACTION_DIARIZE).putExtra("dir", dir.absolutePath)
                .putExtra("speakers", speakers)
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val busy = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotif = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, notification("Valmistan ette…", 0f), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (intent == null || !busy.compareAndSet(false, true)) return START_NOT_STICKY
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kirjuta:job").apply { acquire(4 * 60 * 60 * 1000L) }
        val speakers = intent.getIntExtra("speakers", 0)
        AppLog.init(applicationContext)
        scope.launch {
            val t0 = System.currentTimeMillis()
            try {
                AppLog.i(TAG, "start ${intent.action} speakers=$speakers")
                when (intent.action) {
                    ACTION_IMPORT -> runImport(intent.data!!, intent.getStringExtra("lang") ?: "et", speakers)
                    ACTION_REFINE -> runRefine(File(intent.getStringExtra("dir")!!), speakers)
                    ACTION_DIARIZE -> File(intent.getStringExtra("dir")!!).let { d ->
                        diarize(d, Sessions.title(d) ?: Sessions.displayFormat.format(java.util.Date(Sessions.startedAt(d))), speakers)
                    }
                }
                AppLog.i(TAG, "done ${intent.action} in ${(System.currentTimeMillis() - t0) / 1000} s")
            } catch (e: Throwable) {
                Log.e(TAG, "job failed", e)
                AppLog.i(TAG, "FAILED ${intent.action}: ${e.javaClass.simpleName}: ${e.message}")
                AppState.update { it.copy(error = "Viga: ${e.message}") }
            } finally {
                AppState.update { it.copy(job = null) }
                wakeLock?.let { if (it.isHeld) it.release() }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                busy.set(false)
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runImport(uri: Uri, lang: String, speakers: Int) {
        var title = "helifail"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) title = c.getString(0) ?: title
        }
        val dir = Sessions.create(this)
        Sessions.setLang(dir, lang)
        Sessions.setTitle(dir, title)
        progress(Job(dir, title, Job.DECODE, 0f))
        Decoder.decodeToWav(this, uri, Sessions.audio(dir)) { p -> progress(Job(dir, title, Job.DECODE, p)) }
        AppLog.i(TAG, "decoded $title -> ${Sessions.durationMs(dir) / 1000} s")
        transcribe(dir, title, lang)
        if (speakers != Diarizer.OFF) diarize(dir, title, speakers)
    }

    private suspend fun runRefine(dir: File, speakers: Int) {
        val title = Sessions.title(dir) ?: Sessions.displayFormat.format(java.util.Date(Sessions.startedAt(dir)))
        Sessions.archiveLiveSegments(dir)
        transcribe(dir, title, Sessions.lang(dir))
        if (speakers != Diarizer.OFF) diarize(dir, title, speakers)
    }

    private fun diarize(dir: File, title: String, speakers: Int) {
        progress(Job(dir, title, Job.DIARIZE, 0f))
        val turns = Diarizer.run(this, Sessions.audio(dir), speakers) { p -> progress(Job(dir, title, Job.DIARIZE, p)) }
        val segs = Diarizer.assign(Sessions.loadSegments(dir), turns)
        Sessions.saveSegments(dir, segs)
        progress(Job(dir, title, Job.DIARIZE, 1f))
    }

    private suspend fun transcribe(dir: File, title: String, lang: String) {
        val model = ModelStore.find(this) ?: throw IllegalStateException("Mudel puudub")
        progress(Job(dir, title, Job.TRANSCRIBE, 0f))
        check(Engine.ensureLoaded(model)) { "Mudelit ei saanud laadida" }
        WavReader(Sessions.audio(dir)).use { wav ->
            val total = wav.totalSamples
            var pos = 0L
            var lastText = ""
            while (pos < total) {
                val remaining = total - pos
                var len: Int
                var samples: ShortArray
                if (remaining <= WINDOW) {
                    len = remaining.toInt()
                    samples = wav.read(pos, len)
                } else {
                    // täis aken, lõpp vaikseimast kohast viimase 4 s sees
                    samples = wav.read(pos, WINDOW)
                    len = quietestCut(samples, WINDOW - 4 * SAMPLE_RATE, WINDOW)
                    samples = samples.copyOf(len)
                }
                val floats = FloatArray(samples.size) { samples[it] / 32768f }
                val offsetMs = pos * 1000 / SAMPLE_RATE
                val w = Engine.transcribeWindow(floats, lang)
                for (p in w.pieces) {
                    if (p.text.equals(lastText, ignoreCase = true)) continue
                    val seg = Segment(offsetMs + p.t0, offsetMs + p.t1, p.text)
                    Sessions.appendSegment(dir, seg)
                    lastText = p.text
                }
                // Mudel jätab poolelioleva viimase lause sageli kirjutamata ja lõpetab varem.
                // Jätka järgmist akent sealt (nagu Whisper ise), mitte uue täisaknaga ainult sabale.
                val end = w.endMs * SAMPLE_RATE / 1000
                pos += if (end >= MIN_ADVANCE && end < len - SAMPLE_RATE) end else len.toLong()
                progress(Job(dir, title, Job.TRANSCRIBE, pos.toFloat() / total))
            }
        }
    }

    /** 100 ms akende RMS, vaikseima akna lõpp. */
    private fun quietestCut(s: ShortArray, from: Int, to: Int): Int {
        val win = SAMPLE_RATE / 10
        var best = to
        var bestV = Double.MAX_VALUE
        var i = from.coerceAtLeast(win)
        while (i + win <= to) {
            var sum = 0.0
            for (k in i until i + win) sum += s[k].toDouble() * s[k]
            val r = sqrt(sum / win)
            if (r < bestV) {
                bestV = r; best = i + win / 2
            }
            i += win / 2
        }
        return best
    }

    private fun progress(job: Job) {
        AppState.update { it.copy(job = job) }
        val now = System.currentTimeMillis()
        if (now - lastNotif > 1000) {
            lastNotif = now
            val label = when (job.phase) {
                Job.DECODE -> "Teisendan"
                Job.DIARIZE -> "Eristan kõnelejaid"
                else -> "Kirjutan"
            } + " · ${job.title}"
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(label, job.progress))
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(text: String, progress: Float): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Failide kirjutamine", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_rec)
            .setContentTitle("Kirjuta")
            .setContentText(text)
            .setProgress(1000, (progress.coerceAtLeast(0f) * 1000).toInt(), progress < 0f)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }
}
