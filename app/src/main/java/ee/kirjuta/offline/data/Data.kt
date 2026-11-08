package ee.kirjuta.offline.data

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.core.content.FileProvider
import ee.kirjuta.offline.audio.WavWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** speaker = -1: kõnelejat pole määratud. */
data class Segment(val startMs: Long, val endMs: Long, val text: String, val speaker: Int = -1)

/** Äpi oma logifail (Androidi süsteemilogi on väike ja vanad read kaovad kiiresti). */
object AppLog {
    private var file: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    fun init(ctx: Context) {
        if (file == null) file = File(ctx.getExternalFilesDir(null), "kirjuta.log")
    }

    @Synchronized
    fun i(tag: String, msg: String) {
        android.util.Log.i(tag, msg)
        val f = file ?: return
        runCatching {
            if (f.length() > 2_000_000) {
                val keep = f.readText().takeLast(1_000_000); f.writeText(keep)
            }
            f.appendText("${fmt.format(Date())} $tag: $msg\n")
        }
    }
}

data class SessionInfo(
    val dir: File,
    val startedAt: Long,
    val durationMs: Long,
    val preview: String,
    val lang: String,
    val title: String?,
    val refined: Boolean,
    val pinned: Boolean,
    val speakers: Int,
)

/** Taustatöö (faili import või TÄPSUSTA) olek. */
data class Job(val dir: File, val title: String, val phase: String, val progress: Float) {
    companion object {
        const val DECODE = "decode"
        const val TRANSCRIBE = "transcribe"
        const val DIARIZE = "diarize"
    }
}

/** Kasutaja seaded (keel). */
object Settings {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("kirjuta", Context.MODE_PRIVATE)
    fun lang(ctx: Context): String = prefs(ctx).getString("lang", "et") ?: "et"
    fun setLang(ctx: Context, lang: String) = prefs(ctx).edit().putString("lang", lang).apply()
    /** Viimati valitud kõnelejate arv: 0 = ei erista, -1 = automaatne. */
    fun speakers(ctx: Context): Int = prefs(ctx).getInt("speakers", -1)
    fun setSpeakers(ctx: Context, n: Int) = prefs(ctx).edit().putInt("speakers", n).apply()

    // dikteerimine
    fun magicWords(ctx: Context): String = prefs(ctx).getString("dict_magic", "saada, send it") ?: ""
    fun setMagicWords(ctx: Context, v: String) = prefs(ctx).edit().putString("dict_magic", v).apply()
    fun stopWords(ctx: Context): String = prefs(ctx).getString("dict_stop", "lõpeta, stop dictation") ?: ""
    fun setStopWords(ctx: Context, v: String) = prefs(ctx).edit().putString("dict_stop", v).apply()
    /** Nii kaua ilma tuvastatud tekstita → dikteerimine lõpeb. */
    fun dictSilenceSec(ctx: Context): Int = prefs(ctx).getInt("dict_silence", 30)
    fun setDictSilenceSec(ctx: Context, v: Int) = prefs(ctx).edit().putInt("dict_silence", v).apply()
    /** Pärast saatmist nii kaua ilma uue tekstita → lõpp. */
    fun dictPostSendSec(ctx: Context): Int = prefs(ctx).getInt("dict_postsend", 6)
    fun setDictPostSendSec(ctx: Context, v: Int) = prefs(ctx).edit().putInt("dict_postsend", v).apply()
    /** Salvesta dikteerimised ka salvestiste nimekirja. */
    fun saveDictations(ctx: Context): Boolean = prefs(ctx).getBoolean("dict_save", false)
    fun setSaveDictations(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("dict_save", v).apply()
    /** Helitugevus üles + alla korraga = dikteerimine sisse/välja. */
    fun dictVolumeKeys(ctx: Context): Boolean = prefs(ctx).getBoolean("dict_keys", true)
    fun setDictVolumeKeys(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("dict_keys", v).apply()

    /** Dikteerimise keel (eraldi salvestamise keelest), vaikimisi eesti. */
    fun dictLang(ctx: Context): String = prefs(ctx).getString("dict_lang", "et") ?: "et"
    fun setDictLang(ctx: Context, v: String) = prefs(ctx).edit().putString("dict_lang", v).apply()
    /** Arvsõnad numbriteks. */
    fun dictDigits(ctx: Context): Boolean = prefs(ctx).getBoolean("dict_digits", true)
    fun setDictDigits(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("dict_digits", v).apply()

    /** Jooksev tekst ka lahtrisse (vaikimisi ainult indikaatorisse). */
    fun dictLiveInField(ctx: Context): Boolean = prefs(ctx).getBoolean("dict_live", false)
    fun setDictLiveInField(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("dict_live", v).apply()

    /** Dikteerimise pikim kestus minutites. */
    fun dictMaxMin(ctx: Context): Int = prefs(ctx).getInt("dict_max_min", 5)
    fun setDictMaxMin(ctx: Context, v: Int) = prefs(ctx).edit().putInt("dict_max_min", v).apply()

    /** Rõnga nihe kaamera ava suhtes pikslites (+ = paremale / alla) ja raadiuse muutus pikslites. */
    fun ringDx(ctx: Context): Int = prefs(ctx).getInt("ring_dx", 0)
    fun ringDy(ctx: Context): Int = prefs(ctx).getInt("ring_dy", 0)
    fun ringSize(ctx: Context): Int = prefs(ctx).getInt("ring_size", 0)
    fun setRing(ctx: Context, dx: Int, dy: Int, size: Int) =
        prefs(ctx).edit().putInt("ring_dx", dx).putInt("ring_dy", dy).putInt("ring_size", size).apply()

    fun list(s: String) = s.split(',').map { it.trim() }.filter { it.isNotEmpty() }
}

fun formatClock(ms: Long, forceHours: Boolean = false): String {
    val s = ms / 1000
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0 || forceHours) "%02d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
}

object Sessions {
    private val idFormat = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
    val displayFormat = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale("et"))
    val dayFormat = SimpleDateFormat("EEEE, d. MMMM yyyy", Locale("et"))
    val timeFormat = SimpleDateFormat("HH:mm", Locale("et"))

    fun root(ctx: Context) = File(ctx.getExternalFilesDir(null), "sessions").apply { mkdirs() }
    private fun trash(ctx: Context) = File(root(ctx), ".trash").apply { mkdirs() }
    fun create(ctx: Context): File = File(root(ctx), idFormat.format(Date())).apply { mkdirs() }
    fun audio(dir: File) = File(dir, "audio.wav")
    private fun segFile(dir: File) = File(dir, "segments.tsv")
    fun startedAt(dir: File): Long = runCatching { idFormat.parse(dir.name)!!.time }.getOrDefault(dir.lastModified())
    fun lang(dir: File): String = File(dir, "lang").takeIf { it.exists() }?.readText()?.trim() ?: "et"
    fun setLang(dir: File, lang: String) = File(dir, "lang").writeText(lang)
    fun title(dir: File): String? = File(dir, "title").takeIf { it.exists() }?.readText()?.trim()
    fun setTitle(dir: File, t: String) = File(dir, "title").writeText(t)
    fun isRefined(dir: File) = File(dir, "segments.live.tsv").exists() || title(dir) != null

    /** TÄPSUSTA: reaalajas tehtud tekst jääb varuks, uus tekst kirjutatakse nullist. */
    fun archiveLiveSegments(dir: File) {
        val cur = segFile(dir)
        val live = File(dir, "segments.live.tsv")
        if (!live.exists() && cur.exists()) cur.renameTo(live) else cur.delete()
    }

    fun isPinned(dir: File) = File(dir, "pinned").exists()
    fun setPinned(dir: File, pinned: Boolean) {
        val f = File(dir, "pinned"); if (pinned) f.writeText("1") else f.delete()
    }

    /** Kõnelejate nimed: "0=Kapten" ridadena. Vaikimisi "Kõneleja N". */
    fun speakerNames(dir: File): Map<Int, String> {
        val f = File(dir, "speakers.txt")
        if (!f.exists()) return emptyMap()
        return f.readLines().mapNotNull { l ->
            val i = l.indexOf('='); if (i <= 0) null else l.substring(0, i).toIntOrNull()?.let { it to l.substring(i + 1) }
        }.toMap()
    }

    fun setSpeakerName(dir: File, speaker: Int, name: String) {
        val m = speakerNames(dir).toMutableMap()
        if (name.isBlank()) m.remove(speaker) else m[speaker] = name.trim().replace('\n', ' ')
        File(dir, "speakers.txt").writeText(m.entries.joinToString("") { "${it.key}=${it.value}\n" })
    }

    fun speakerName(names: Map<Int, String>, speaker: Int) = names[speaker] ?: "Kõneleja ${speaker + 1}"

    fun durationMs(dir: File): Long = ((audio(dir).length() - 44).coerceAtLeast(0)) / 32

    // segments.tsv: algus_ms \t lõpp_ms \t tekst [\t kõneleja]
    private fun line(s: Segment): String {
        val clean = s.text.replace('\t', ' ').replace('\n', ' ')
        return "${s.startMs}\t${s.endMs}\t$clean" + (if (s.speaker >= 0) "\t${s.speaker}" else "") + "\n"
    }

    fun appendSegment(dir: File, s: Segment) = segFile(dir).appendText(line(s))

    fun saveSegments(dir: File, segs: List<Segment>) {
        val tmp = File(dir, "segments.tsv.tmp")
        tmp.writeText(segs.joinToString("") { line(it) })
        tmp.renameTo(segFile(dir))
    }

    fun loadSegments(dir: File): List<Segment> {
        val f = segFile(dir)
        if (!f.exists()) return emptyList()
        return f.readLines().mapNotNull { line ->
            val p = line.split('\t')
            if (p.size < 3) null
            else Segment(p[0].toLongOrNull() ?: 0, p[1].toLongOrNull() ?: 0, p[2], p.getOrNull(3)?.toIntOrNull() ?: -1)
        }
    }

    suspend fun list(ctx: Context): List<SessionInfo> = withContext(Dispatchers.IO) {
        root(ctx).listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty()
            .sortedByDescending { it.name }
            .map { dir ->
                WavWriter.repair(audio(dir))
                val segs = loadSegments(dir)
                SessionInfo(
                    dir, startedAt(dir), durationMs(dir), segs.joinToString(" ") { it.text }.take(160), lang(dir),
                    title(dir), isRefined(dir), isPinned(dir), segs.map { it.speaker }.filter { it >= 0 }.distinct().size
                )
            }
    }

    fun delete(dir: File) = dir.deleteRecursively()

    /** Pehme kustutus (saab tagasi võtta). Prügikast tühjendatakse äpi järgmisel käivitusel. */
    fun moveToTrash(ctx: Context, dir: File): File {
        val dest = File(trash(ctx), dir.name)
        dest.deleteRecursively()
        dir.renameTo(dest)
        return dest
    }

    fun restore(ctx: Context, trashed: File) {
        trashed.renameTo(File(root(ctx), trashed.name))
    }

    fun emptyTrash(ctx: Context) = trash(ctx).listFiles().orEmpty().forEach { it.deleteRecursively() }

    fun plainText(dir: File, segs: List<Segment>, withTimes: Boolean = true): String = buildString {
        val names = speakerNames(dir)
        append("Kirjuta · ${title(dir) ?: displayFormat.format(Date(startedAt(dir)))} · kestus ${formatClock(durationMs(dir))}\n\n")
        var lastSpeaker = -2
        for (s in segs) {
            if (s.speaker >= 0) {
                // kõneleja vahetus = uus lõik
                if (s.speaker != lastSpeaker) {
                    if (lastSpeaker != -2) append('\n')
                    if (withTimes) append("[${formatClock(s.startMs)}] ")
                    append(speakerName(names, s.speaker)).append(": ")
                } else append(' ')
                append(s.text)
                lastSpeaker = s.speaker
            } else {
                if (withTimes) append("[${formatClock(s.startMs)}] ")
                append(s.text).append('\n')
            }
        }
        if (lastSpeaker >= 0) append('\n')
    }
}

object ModelStore {
    fun dir(ctx: Context) = File(ctx.getExternalFilesDir(null), "models").apply { mkdirs() }

    /** Tähestikus esimene .bin (taltech-et-turbo-q4_0.bin < ...q5_0.bin). */
    fun find(ctx: Context): File? = dir(ctx).listFiles { f -> f.name.endsWith(".bin") && f.length() > 50_000_000 }
        ?.minByOrNull { it.name }

    suspend fun import(ctx: Context, uri: Uri, onProgress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val cr = ctx.contentResolver
        var name = "model.bin"
        var size = -1L
        cr.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0) name = c.getString(ni) ?: name
                if (si >= 0) size = c.getLong(si)
            }
        }
        if (!name.endsWith(".bin")) name += ".bin"
        val tmp = File(dir(ctx), "$name.part")
        cr.openInputStream(uri)!!.use { input ->
            tmp.outputStream().use { out ->
                val b = ByteArray(1 shl 20)
                var total = 0L
                while (true) {
                    val n = input.read(b)
                    if (n < 0) break
                    out.write(b, 0, n)
                    total += n
                    if (size > 0) onProgress(total.toFloat() / size)
                }
            }
        }
        val dest = File(dir(ctx), name)
        tmp.renameTo(dest)
        dest
    }
}

data class UiState(
    val modelFile: File? = null,
    val modelLoading: Boolean = false,
    val modelError: String? = null,
    val recording: Boolean = false,
    val finishing: Boolean = false,
    val sessionDir: File? = null,
    val lang: String = "et",
    val segments: List<Segment> = emptyList(),
    val elapsedMs: Long = 0,
    val backlogMs: Long = 0,
    val processing: Boolean = false,
    val levels: List<Float> = List(LEVELS) { 0f },
    val error: String? = null,
    val job: Job? = null,
    /** Dikteerimine käib (salvestada samal ajal ei saa). */
    val dictating: Boolean = false,
) {
    companion object {
        const val LEVELS = 56
    }
}

object AppState {
    val state = MutableStateFlow(UiState())
    fun update(f: (UiState) -> UiState) = state.update(f)
}

object Share {
    private fun uri(ctx: Context, f: File): Uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)

    fun text(ctx: Context, dir: File, segs: List<Segment>) {
        val f = File(dir, "kirjuta-${dir.name}.txt")
        f.writeText(Sessions.plainText(dir, segs))
        val i = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri(ctx, f))
            .putExtra(Intent.EXTRA_SUBJECT, "Kirjuta ${dir.name}")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(i, "Ekspordi tekst"))
    }

    fun audio(ctx: Context, dir: File) {
        val f = Sessions.audio(dir)
        WavWriter.repair(f)
        val i = Intent(Intent.ACTION_SEND)
            .setType("audio/wav")
            .putExtra(Intent.EXTRA_STREAM, uri(ctx, f))
            .putExtra(Intent.EXTRA_SUBJECT, "Kirjuta ${dir.name}.wav")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(i, "Ekspordi heli"))
    }


    fun copy(ctx: Context, dir: File, segs: List<Segment>) {
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Kirjuta", Sessions.plainText(dir, segs, withTimes = false)))
        Toast.makeText(ctx, "Tekst kopeeritud", Toast.LENGTH_SHORT).show()
    }
}
