package ee.kirjuta.offline.dictation

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import androidx.core.content.ContextCompat
import ee.kirjuta.offline.MainActivity
import ee.kirjuta.offline.R
import ee.kirjuta.offline.audio.FRAME
import ee.kirjuta.offline.audio.SAMPLE_RATE
import ee.kirjuta.offline.audio.WavReader
import ee.kirjuta.offline.audio.WavWriter
import ee.kirjuta.offline.data.AppLog
import ee.kirjuta.offline.data.AppState
import ee.kirjuta.offline.data.ModelStore
import ee.kirjuta.offline.data.Segment
import ee.kirjuta.offline.data.Sessions
import ee.kirjuta.offline.data.Settings
import ee.kirjuta.offline.engine.Engine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Indikaatori olek. */
data class DictUi(
    val phase: Phase = Phase.IDLE,
    val levels: List<Float> = List(LEVELS) { 0f },
    val preview: String = "",
    val error: String? = null,
) {
    enum class Phase { IDLE, LOADING, LISTENING, WRITING, AWAITING_SEND, SENT, FINISHING, ERROR }
    val active get() = phase != Phase.IDLE && phase != Phase.ERROR
    companion object { const val LEVELS = 14 }
}

/** Kuhu tekst läheb: päris lahter (hõlbustusteenus) või test (logi). */
interface TextTarget {
    fun reset()
    fun update(text: String)
    fun send()
}

/**
 * Dikteerimise juhtimine: helitugevus üles+alla → [toggle]. Mikrofon töötab esiplaaniteenuses [DictationService],
 * tekst läheb aktiivsesse lahtrisse hõlbustusteenuse ([KirjutaAccessibility]) kaudu.
 */
object Dictation {
    private const val TAG = "Dict"
    val ui = MutableStateFlow(DictUi())
    private val main = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null

    fun toggle(ctx: Context) {
        if (ui.value.active) stop() else start(ctx)
    }

    fun start(ctx: Context, testFile: File? = null) {
        if (ui.value.active) return
        AppLog.init(ctx.applicationContext)
        appCtx = ctx.applicationContext
        val s = AppState.state.value
        val err = when {
            s.recording || s.finishing -> "Salvestamine käib – dikteerimine pole praegu võimalik"
            s.job != null && !s.job.cancellable -> "Faili kirjutamine käib – oota, kuni see lõpeb"
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                "Mikrofoni luba puudub: ava Kirjuta ja alusta korra salvestamist, et luba anda"
            ModelStore.find(ctx) == null -> "Mudel puudub – ava Kirjuta"
            testFile == null && KirjutaAccessibility.instance == null -> "Lülita sisse: Seaded → Hõlbustus → Kirjuta"
            else -> null
        }
        if (err != null) {
            fail(err); return
        }
        ui.value = DictUi(phase = DictUi.Phase.LOADING)
        AppState.update { it.copy(dictating = true) }
        ee.kirjuta.offline.RefineQueue.interrupt() // TÄPSUSTA jätkub pärast dikteerimist
        try {
            ContextCompat.startForegroundService(ctx, Intent(ctx, DictationService::class.java)
                .setAction(DictationService.ACTION_START).putExtra("test_file", testFile?.absolutePath))
        } catch (e: Exception) {
            AppLog.i(TAG, "teenust ei saanud käivitada: $e")
            AppState.update { it.copy(dictating = false) }
            ee.kirjuta.offline.RefineQueue.startNext(ctx.applicationContext)
            fail("Androidi piirang: mikrofoni teenust ei saanud taustalt käivitada (${e.javaClass.simpleName})")
        }
    }

    /** Kasutaja lõpetas: mikrofon kinni, viimane lause kirjutatakse veel ära. */
    fun stop() {
        if (!ui.value.active || ui.value.phase == DictUi.Phase.FINISHING) return
        ui.value = ui.value.copy(phase = DictUi.Phase.FINISHING)
        DictationService.current?.requestStop()
    }

    fun fail(msg: String) {
        AppLog.i(TAG, "viga: $msg")
        ui.value = DictUi(phase = DictUi.Phase.ERROR, error = msg)
        main.postDelayed({ if (ui.value.phase == DictUi.Phase.ERROR) ui.value = DictUi() }, 6000)
    }

    private val unloadCheck = Runnable {
        val s = AppState.state.value
        if (!ui.value.active && !s.recording && !s.finishing && s.job == null && !s.dictating && !MainActivity.visible) {
            @Suppress("OPT_IN_USAGE")
            kotlinx.coroutines.GlobalScope.launch { Engine.unload() }
        }
    }

    /** 60 s pärast dikteerimise lõppu vabasta mudel, kui midagi muud seda ei kasuta (väike protsess = HyperOS ei tapa). */
    fun scheduleUnload() {
        main.removeCallbacks(unloadCheck)
        main.postDelayed(unloadCheck, 60_000)
    }

    /** Kasutaja valis uue tekstilahtri: enne seda öeldut sinna ei kirjutata. */
    fun onNewField() {
        DictationService.current?.engine?.newField()
    }

    /** Lühike teade indikaatoris, dikteerimine jätkub. */
    fun notice(msg: String) {
        AppLog.i(TAG, "teade: $msg")
        ui.value = ui.value.copy(error = msg)
        main.postDelayed({ if (ui.value.error == msg && ui.value.active) ui.value = ui.value.copy(error = null) }, 5000)
    }

    internal fun ended() {
        AppState.update { it.copy(dictating = false) }
        appCtx?.let { ee.kirjuta.offline.RefineQueue.startNext(it) }
        if (ui.value.phase != DictUi.Phase.ERROR) ui.value = DictUi()
    }

    /** Hõlbustusteenuse lahter või (testis) logi. */
    internal fun target(test: Boolean): TextTarget =
        if (test) LogTarget() else KirjutaAccessibility.instance?.writer ?: LogTarget()

    private class LogTarget : TextTarget {
        private var field = ""
        override fun reset() { field = "" }
        override fun update(text: String) { if (text != field) { field = text; AppLog.i("DictTest", "LAHTER: $text") } }
        override fun send() { AppLog.i("DictTest", "⏎ SAADA"); field = "" }
    }
}

class DictationService : Service() {
    companion object {
        const val ACTION_START = "ee.kirjuta.offline.DICT_START"
        private const val ACTION_STOP = "ee.kirjuta.offline.DICT_STOP"
        private const val CHANNEL = "dictation"
        private const val NOTIF_ID = 3
        private const val TAG = "Dict"
        @Volatile var current: DictationService? = null
            private set
    }

    private val running = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null
    var engine: DictationEngine? = null
        private set
    private var sessionDir: File? = null
    private var savedAny = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (!running.get()) begin(intent.getStringExtra("test_file")?.let(::File))
            ACTION_STOP -> Dictation.stop()
        }
        return START_NOT_STICKY
    }

    fun requestStop() { running.set(false) }

    private fun begin(testFile: File?) {
        try {
            startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            AppLog.i(TAG, "startForeground ebaõnnestus: $e")
            Dictation.fail("Androidi piirang: mikrofoni ei saanud taustal kasutada (${e.javaClass.simpleName})")
            Dictation.ended(); stopSelf(); return
        }
        current = this
        running.set(true)
        // ekraan kustu → dikteerimine lõpeb (lahtrisse kirjutamine vajab niikuinii ekraani)
        registerReceiver(screenOff, android.content.IntentFilter(Intent.ACTION_SCREEN_OFF))
        screenOffRegistered = true
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kirjuta:dict").apply { acquire(60 * 60 * 1000L) }

        val model = ModelStore.find(this)!!
        val ctx = applicationContext
        val target = Dictation.target(testFile != null)
        target.reset()
        val cfg = DictationEngine.Config(
            magicWords = Settings.list(Settings.magicWords(ctx)),
            stopWords = Settings.list(Settings.stopWords(ctx)),
            silenceSec = Settings.dictSilenceSec(ctx).toDouble(),
            maxSec = Settings.dictMaxMin(ctx) * 60.0,
            postSendSec = Settings.dictPostSendSec(ctx).toDouble(),
            lang = Settings.dictLang(ctx),
            digits = Settings.dictDigits(ctx),
            liveInField = Settings.dictLiveInField(ctx),
        )
        AppLog.i(TAG, "start ${if (testFile != null) "TEST ${testFile.name}" else ""} võlusõnad=${cfg.magicWords} lõpusõnad=${cfg.stopWords} keel=${cfg.lang}")
        if (testFile != null) {
            val bad = DictationEngine.selfTestWords { AppLog.i("DictTest", it) }
            AppLog.i("DictTest", "sõnatest: ${if (bad == 0) "kõik õiged" else "$bad viga"}")
            val badN = EtNumbers.selfTest { AppLog.i("DictTest", it) }
            AppLog.i("DictTest", "numbritest: ${if (badN == 0) "kõik õiged" else "$badN viga"}")
        }

        val writer = if (Settings.saveDictations(ctx) && testFile == null) {
            val dir = Sessions.create(ctx)
            Sessions.setTitle(dir, "Dikteerimine")
            Sessions.setLang(dir, cfg.lang)
            sessionDir = dir
            WavWriter(Sessions.audio(dir))
        } else null
        savedAny = false

        val eng = DictationEngine(cfg, object : DictationEngine.Listener {
            override fun onText(text: String) = target.update(text)
            override fun onPreview(text: String) {
                Dictation.ui.value = Dictation.ui.value.copy(preview = text)
            }
            override fun onSend() {
                target.send()
                Dictation.ui.value = Dictation.ui.value.copy(preview = "")
            }
            override fun onState(state: DictationEngine.State) {
                val cur = Dictation.ui.value
                if (!cur.active || cur.phase == DictUi.Phase.FINISHING) return
                val p = when (state) {
                    DictationEngine.State.LOADING -> DictUi.Phase.LOADING
                    DictationEngine.State.LISTENING -> DictUi.Phase.LISTENING
                    DictationEngine.State.WRITING -> DictUi.Phase.WRITING
                    DictationEngine.State.AWAITING_SEND -> DictUi.Phase.AWAITING_SEND
                    DictationEngine.State.SENT -> DictUi.Phase.SENT
                    DictationEngine.State.STOPPED -> return
                }
                Dictation.ui.value = cur.copy(phase = p)
            }
            override fun onLevel(level: Float) {
                val cur = Dictation.ui.value
                Dictation.ui.value = cur.copy(levels = cur.levels.drop(1) + level)
            }
            override fun onNothingToSend() = Dictation.notice("Pole midagi saata – ütle enne sõnum")
            override fun onFinal(seg: Segment) {
                sessionDir?.let { Sessions.appendSegment(it, seg); savedAny = true }
            }
            override fun onStop(reason: DictationEngine.StopReason) {
                running.set(false)
                if (reason == DictationEngine.StopReason.ERROR) Dictation.fail("Mudelit ei saanud laadida")
                if (reason == DictationEngine.StopReason.MAX_TIME) Dictation.fail("Dikteerimine lõpetati: ${Settings.dictMaxMin(ctx)} min täis")
                finishService()
            }
        }, prepare = {
            val t0 = System.currentTimeMillis()
            val ok = runBlocking { Engine.ensureLoaded(model) }
            AppLog.i(TAG, "mudel valmis ${System.currentTimeMillis() - t0} ms")
            ok
        })
        engine = eng

        thread(name = "dict-capture", priority = Thread.MAX_PRIORITY) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                if (testFile != null) feedFile(eng, testFile) else capture(eng, writer)
            } catch (e: Exception) {
                AppLog.i(TAG, "mikrofon: $e")
                main.post { Dictation.fail("Mikrofon: ${e.message}") }
            } finally {
                writer?.close()
                eng.stop() // kui mootor juba lõpetas, ei tee midagi
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())

    @SuppressLint("MissingPermission")
    private fun capture(eng: DictationEngine, writer: WavWriter?) {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = maxOf(minBuf, SAMPLE_RATE) * 2
        var rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            rec = AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
        }
        val frame = ShortArray(FRAME)
        var silentFrames = 0
        var total = 0L
        try {
            rec.startRecording()
            while (running.get()) {
                var off = 0
                while (off < FRAME) {
                    val n = rec.read(frame, off, FRAME - off)
                    if (n < 0) throw IllegalStateException("AudioRecord.read = $n")
                    off += n
                }
                writer?.write(frame, FRAME)
                eng.feed(frame)
                // Androidi taustapiirang annab vahel mikrofoni asemel ainult nulle – anna sellest teada
                if (total < SAMPLE_RATE * 3) {
                    if (frame.all { it.toInt() == 0 }) silentFrames++
                    total += FRAME
                    if (total >= SAMPLE_RATE * 3 && silentFrames * FRAME >= total - FRAME) {
                        AppLog.i(TAG, "mikrofon annab ainult vaikust (taustapiirang?)")
                        main.post { Dictation.fail("Mikrofon annab ainult vaikust – Android ei luba taustal kuulata") }
                        running.set(false)
                    }
                }
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
    }

    /** Test: WAV (16 kHz mono) reaalajas tempos, siis vaikus, kuni mootor ise lõpetab. */
    private fun feedFile(eng: DictationEngine, file: File) {
        val r = WavReader(file)
        var pos = 0L
        val frame = ShortArray(FRAME)
        val t0 = System.nanoTime()
        var fed = 0L
        while (running.get()) {
            val got = r.read(pos, FRAME)
            pos += FRAME
            frame.fill(0)
            System.arraycopy(got, 0, frame, 0, minOf(got.size, FRAME))
            eng.feed(frame)
            fed += FRAME
            val ahead = fed * 1_000_000_000L / SAMPLE_RATE - (System.nanoTime() - t0)
            if (ahead > 0) Thread.sleep(ahead / 1_000_000)
        }
        r.close()
    }

    private var screenOffRegistered = false
    private val screenOff = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            AppLog.i(TAG, "ekraan kustus – lõpetan")
            Dictation.stop()
        }
    }

    private fun finishService() {
        if (screenOffRegistered) { runCatching { unregisterReceiver(screenOff) }; screenOffRegistered = false }
        val dir = sessionDir
        if (dir != null && !savedAny) dir.deleteRecursively()
        sessionDir = null
        engine = null
        current = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        Dictation.ended()
        Dictation.scheduleUnload()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        running.set(false)
        if (current === this) current = null
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Dikteerimine", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2, Intent(this, DictationService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_rec)
            .setContentTitle("Kirjuta · dikteerimine")
            .setContentText("Räägi – tekst läheb aktiivsesse lahtrisse")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stat_rec), "Lõpeta", stop).build())
            .build()
    }
}
