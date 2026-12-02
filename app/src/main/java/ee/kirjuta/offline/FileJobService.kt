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
import ee.kirjuta.offline.audio.Chunker
import ee.kirjuta.offline.audio.Decoder
import ee.kirjuta.offline.audio.FRAME
import ee.kirjuta.offline.audio.SAMPLE_RATE
import ee.kirjuta.offline.audio.WavReader
import ee.kirjuta.offline.data.AppLog
import ee.kirjuta.offline.data.AppState
import ee.kirjuta.offline.engine.Diarizer
import ee.kirjuta.offline.data.Job
import ee.kirjuta.offline.data.ModelStore
import ee.kirjuta.offline.data.Segment
import ee.kirjuta.offline.data.Sessions
import ee.kirjuta.offline.data.Settings
import ee.kirjuta.offline.engine.Engine
import ee.kirjuta.offline.engine.LangTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Taustatöö: helifaili import + transkribeerimine, olemasoleva salvestise TÄPSUSTA või ainult kõnelejad.
 * Täpne režiim (Maci Jobs.accurate port): kõnelõigud (VAD) rühmitatakse kuni 20 s akendeks, üks kodeerija
 * käivitus akna kohta. (Pimesi 30 s aknad jätsid Maci katsetes kõnet vahele: vaikusega algav aken visati
 * „vaikuseks“ ja aken võis alata keset sõna.) TÄPSUSTA on katkestatav (salvestamine/dikteerimine).
 */
class FileJobService : Service() {
    companion object {
        private const val TAG = "KirjutaJob"
        private const val ACTION_IMPORT = "ee.kirjuta.offline.IMPORT"
        private const val ACTION_REFINE = "ee.kirjuta.offline.REFINE"
        private const val ACTION_DIARIZE = "ee.kirjuta.offline.DIARIZE"
        private const val CHANNEL = "jobs"
        private const val NOTIF_ID = 2
        private const val GROUP = 20 * SAMPLE_RATE
        private const val MAX_GAP = 3 * SAMPLE_RATE

        @Volatile private var cancelRequested = false

        /** Katkesta käimasolev TÄPSUSTA (reaalaja-tekst taastatakse). */
        fun cancel() {
            cancelRequested = true
            Engine.abortCurrent()
        }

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
        cancelRequested = false
        AppLog.init(applicationContext)
        scope.launch {
            try {
                step(intent.action ?: "") {
                    when (intent.action) {
                        ACTION_IMPORT -> runImport(intent.data!!, intent.getStringExtra("lang") ?: "et", speakers)
                        ACTION_REFINE -> runRefine(File(intent.getStringExtra("dir")!!), speakers)
                        ACTION_DIARIZE -> File(intent.getStringExtra("dir")!!).let { d ->
                            diarize(d, Sessions.title(d) ?: Sessions.displayFormat.format(java.util.Date(Sessions.startedAt(d))), speakers)
                        }
                    }
                }
                // TÄPSUSTA KÕIK: järgmised samas teenuses (uut esiplaaniteenust Android taustalt alustada ei luba)
                while (true) {
                    val next = RefineQueue.takeNext() ?: break
                    cancelRequested = false
                    step("queue ${next.name}") { runRefine(next, Settings.speakers(this@FileJobService)) }
                }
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

    private suspend fun step(name: String, block: suspend () -> Unit) {
        val t0 = System.currentTimeMillis()
        try {
            AppLog.i(TAG, "start $name")
            block()
            AppLog.i(TAG, "done $name in ${(System.currentTimeMillis() - t0) / 1000} s")
        } catch (e: Throwable) {
            Log.e(TAG, "job failed", e)
            AppLog.i(TAG, "FAILED $name: ${e.javaClass.simpleName}: ${e.message}")
            AppState.update { it.copy(error = "Viga: ${e.message}") }
        }
    }

    private suspend fun runImport(uri: Uri, lang: String, speakers: Int) {
        var title = "helifail"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) title = c.getString(0) ?: title
        }
        val dir = Sessions.create(this)
        Sessions.setLang(dir, if (lang == "en") "en" else "et")
        Sessions.setTitle(dir, title)
        progress(Job(dir, title, Job.DECODE, 0f))
        Decoder.decodeToWav(this, uri, Sessions.audio(dir)) { p -> progress(Job(dir, title, Job.DECODE, p)) }
        AppLog.i(TAG, "decoded $title -> ${Sessions.durationMs(dir) / 1000} s")
        val tracker = LangTracker(lang)
        transcribe(dir, Job(dir, title, Job.TRANSCRIBE, 0f), tracker)
        Sessions.setLang(dir, tracker.dominant)
        if (speakers != Diarizer.OFF) diarize(dir, title, speakers)
    }

    private suspend fun runRefine(dir: File, speakers: Int) {
        val title = Sessions.title(dir) ?: Sessions.displayFormat.format(java.util.Date(Sessions.startedAt(dir)))
        Sessions.archiveLiveSegments(dir)
        val tracker = LangTracker(Settings.lang(this), initial = Sessions.lang(dir))
        if (!transcribe(dir, Job(dir, title, Job.TRANSCRIBE, 0f, cancellable = true), tracker)) {
            Sessions.restoreLiveSegments(dir)
            AppLog.i(TAG, "refine ${dir.name} katkestatud")
            return
        }
        Sessions.setLang(dir, tracker.dominant)
        if (speakers != Diarizer.OFF && !cancelRequested) diarize(dir, title, speakers)
    }

    private fun diarize(dir: File, title: String, speakers: Int) {
        progress(Job(dir, title, Job.DIARIZE, -1f))
        val segs = Diarizer.assignSpeakers(this, Sessions.audio(dir), Sessions.loadSegments(dir), speakers) { p ->
            progress(Job(dir, title, Job.DIARIZE, p))
        }
        Sessions.saveSegments(dir, segs)
        progress(Job(dir, title, Job.DIARIZE, 1f))
    }

    /** Kõnelõigud (VAD) heli sees: (algus, lõpp) näidistes. Loeb faili plokkhaaval. */
    private fun speechRegions(wav: WavReader): List<Pair<Long, Long>> {
        val out = ArrayList<Pair<Long, Long>>()
        val ch = Chunker(minMs = 3000, pauseMs = 800, maxMs = 15000, minLevel = 40.0) { c ->
            val a = c.startMs * SAMPLE_RATE / 1000
            out += a to a + c.samples.size
        }
        val frame = ShortArray(FRAME)
        var pos = 0L
        while (pos < wav.totalSamples) {
            val block = wav.read(pos, 160 * FRAME)
            var i = 0
            while (i + FRAME <= block.size) {
                System.arraycopy(block, i, frame, 0, FRAME); ch.feed(frame); i += FRAME
            }
            pos += block.size
            if (block.size < 160 * FRAME) break
        }
        ch.flush()
        return out
    }

    /**
     * Täpne ülekirjutus VAD-rühmade kaupa: kõnelõigud liidetakse kuni 20 s rühmadeks (pikem kui 3 s vaikus
     * alustab uut rühma), iga rühm = üks kodeerija käivitus. Kui mudel jättis rühma lõpu kirjutamata, tehakse
     * ülejäänud lõigud uue rühmana. Kui tulemus on kahtlaselt hõre (mudel hüppas kõnest üle), kirjutatakse
     * lõigud ükshaaval. false = katkestati.
     */
    private suspend fun transcribe(dir: File, job: Job, lang: LangTracker): Boolean {
        val model = ModelStore.find(this) ?: throw IllegalStateException("Mudel puudub")
        progress(job)
        check(Engine.ensureLoaded(model)) { "Mudelit ei saanud laadida" }
        WavReader(Sessions.audio(dir)).use { wav ->
            val total = wav.totalSamples.coerceAtLeast(1)
            val regions = speechRegions(wav)
            AppLog.i(TAG, "${regions.size} kõnelõiku, ${total / SAMPLE_RATE} s heli")
            var lastText = ""
            fun ms(n: Long) = n * 1000 / SAMPLE_RATE
            fun add(seg: Segment) {
                if (seg.text.equals(lastText, ignoreCase = true)) return
                Sessions.appendSegment(dir, seg); lastText = seg.text
            }
            suspend fun decode(a: Long, b: Long): Engine.Window {
                val sh = wav.read(a, (b - a).toInt())
                val f = FloatArray(sh.size) { sh[it] / 32768f }
                val l = lang.resolve(f)
                lang.account(l, f.size)
                return Engine.transcribeWindow(f, l)
            }
            var i = 0
            while (i < regions.size) {
                if (cancelRequested) return false
                var j = i + 1
                while (j < regions.size && regions[j].second - regions[i].first <= GROUP &&
                    regions[j].first - regions[j - 1].second <= MAX_GAP) j++
                val a = regions[i].first
                val b = regions[j - 1].second
                val w = decode(a, b)
                if (cancelRequested) return false
                val speechSec = (i until j).sumOf { regions[it].second - regions[it].first } / SAMPLE_RATE.toDouble()
                val chars = w.pieces.sumOf { it.text.length }
                // üle hüpatud kõne: üks pikk lõik vähese tekstiga või kogu rühm liiga hõre
                val skipped = w.pieces.any { it.t1 - it.t0 > 8000 && it.text.length / ((it.t1 - it.t0) / 1000.0) < 3 }
                if (j - i > 1 && (skipped || chars < speechSec * 3)) {
                    AppLog.i(TAG, "rühm %.1f–%.1f s hõre (%d märki / %.1f s kõnet) -> lõigud ükshaaval".format(
                        a / 16000.0, b / 16000.0, chars, speechSec))
                    for (r in i until j) {
                        if (cancelRequested) return false
                        val (ra, rb) = regions[r]
                        val wr = decode(ra, rb)
                        for (p in wr.pieces) add(Segment(ms(ra) + p.t0, ms(ra) + p.t1, p.text))
                    }
                    i = j
                } else {
                    for (p in w.pieces) add(Segment(ms(a) + p.t0, ms(a) + p.t1, p.text))
                    // mudel lõpetas varem: järgmine rühm algab esimesest lõigust, mis algab pärast viimast teksti
                    val end = a + w.endMs * SAMPLE_RATE / 1000
                    var k = i + 1
                    while (k < j && regions[k].first < end - SAMPLE_RATE / 4) k++
                    i = if (w.endMs > 0 && k < j && b - end > 2 * SAMPLE_RATE) k else j
                }
                progress(job.copy(progress = (regions.getOrNull(i)?.first ?: total).toFloat() / total))
            }
        }
        return !cancelRequested
    }

    private fun progress(job: Job) {
        AppState.update { it.copy(job = job) }
        val now = System.currentTimeMillis()
        if (now - lastNotif > 1000) {
            lastNotif = now
            val label = when (job.phase) {
                Job.DECODE -> "Teisendan"
                Job.DIARIZE -> "Eristan kõnelejaid"
                else -> if (job.cancellable) "Täpsustan" else "Kirjutan"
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

/**
 * TÄPSUSTA järjekord (Maci refineQueue port): täpsustamata salvestised ükshaaval taustal.
 * Salvestamine/dikteerimine katkestab käimasoleva töö ja see jätkub hiljem.
 */
object RefineQueue {
    /** Täpsustamata salvestised (vähemalt 3 s, mitte käimasolev). */
    fun unrefined(list: List<ee.kirjuta.offline.data.SessionInfo>): List<File> {
        val s = AppState.state.value
        val live = s.sessionDir?.takeIf { s.recording || s.finishing }
        return list.filter { !it.refined && it.durationMs >= 3000 && it.dir != live }.map { it.dir }
    }

    fun addAll(ctx: Context, dirs: List<File>) {
        AppState.update { st -> st.copy(refineQueue = st.refineQueue + dirs.filter { it !in st.refineQueue && it != st.job?.dir }) }
        startNext(ctx)
    }

    fun addFirst(ctx: Context, dir: File) {
        AppState.update { st -> st.copy(refineQueue = listOf(dir) + (st.refineQueue - dir)) }
        startNext(ctx)
    }

    /** Tühjenda järjekord ja katkesta käimasolev TÄPSUSTA. */
    fun clear() {
        AppState.update { it.copy(refineQueue = emptyList()) }
        if (AppState.state.value.job?.cancellable == true) FileJobService.cancel()
    }

    /**
     * Salvestamine/dikteerimine tahab mudelit: katkesta TÄPSUSTA ja pane see järjekorra algusesse.
     * true = mudel on vaba või vabaneb kohe; false = käib import/muu töö, mida katkestada ei saa.
     */
    fun interrupt(): Boolean {
        val j = AppState.state.value.job ?: return true
        if (!j.cancellable) return false
        AppLog.i("KirjutaJob", "TÄPSUSTA ${j.dir.name} katkestatud, jätkub hiljem")
        AppState.update { st -> st.copy(refineQueue = listOf(j.dir) + (st.refineQueue - j.dir)) }
        FileJobService.cancel()
        return true
    }

    /** Teenuse sees: järgmine järjekorra salvestis (null = järjekord tühi või mudel on muuks vaja). */
    @Synchronized
    fun takeNext(): File? {
        val s = AppState.state.value
        if (s.recording || s.finishing || s.dictating) return null
        val next = s.refineQueue.firstOrNull { it.exists() && !Sessions.isRefined(it) }
        AppState.update { st -> st.copy(refineQueue = st.refineQueue.dropWhile { it != next }.drop(1)) }
        return next
    }

    /** Teenus ei tööta: alusta järjekorra esimest. */
    @Synchronized
    fun startNext(ctx: Context) {
        val s = AppState.state.value
        if (s.job != null || s.recording || s.finishing || s.dictating || s.refineQueue.isEmpty()) return
        val next = s.refineQueue.firstOrNull { it.exists() && !Sessions.isRefined(it) }
        AppState.update { st -> st.copy(refineQueue = st.refineQueue.dropWhile { it != next }.drop(1)) }
        next ?: return
        // koht kinni kohe, et teine startNext sama tööd ei alustaks
        AppState.update { it.copy(job = Job(next, Sessions.title(next) ?: Sessions.displayFormat.format(java.util.Date(Sessions.startedAt(next))),
            Job.TRANSCRIBE, 0f, cancellable = true)) }
        try {
            FileJobService.refine(ctx, next, Settings.speakers(ctx))
        } catch (e: Exception) {
            // Android ei luba taustalt esiplaaniteenust alustada: proovi uuesti, kui äpp avatakse
            AppLog.i("KirjutaJob", "järjekorra töö ootab: ${e.javaClass.simpleName}")
            AppState.update { st -> st.copy(job = null, refineQueue = listOf(next) + st.refineQueue) }
        }
    }
}
