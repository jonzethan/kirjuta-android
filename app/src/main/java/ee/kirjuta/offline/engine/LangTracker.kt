package ee.kirjuta.offline.engine

import ee.kirjuta.offline.data.AppLog

/**
 * Keele valik (Maci LangTracker port): "auto" (eesti/inglise automaatselt), "et" või "en".
 * Auto-režiimis tuvastatakse keel iga tüki/akna kohta (≥ 1 s heli); ebakindla tulemuse korral jääb eelmine keel.
 */
class LangTracker(val mode: String, initial: String = "et") {
    @Volatile var current: String = if (mode == AUTO) initial else mode
        private set
    private val msByLang = HashMap<String, Long>()

    /** Keel, mida räägiti kõige rohkem (sessiooni `lang` faili jaoks). */
    val dominant: String
        get() = synchronized(msByLang) { msByLang.maxByOrNull { it.value }?.key } ?: current

    /** Vali keel sellele helile (auto-režiimis tuvastab). detect = false → jäta eelmine (nt reaalajas mahajäämisel). */
    suspend fun resolve(samples: FloatArray, detect: Boolean = true): String {
        if (mode != AUTO) return mode
        if (detect && samples.size >= 16000) {
            val p = Engine.detect(samples)
            if (p != null) {
                val (et, en) = p
                val share = en / maxOf(et + en, 1e-6f)
                val prev = current
                val next = if (share > 0.6f) "en" else if (share < 0.4f) "et" else prev
                if (next != prev) AppLog.i("Lang", "%s -> %s (en %.2f, et %.2f)".format(prev, next, en, et))
                current = next
            }
        }
        return current
    }

    fun account(lang: String, samples: Int) = synchronized(msByLang) {
        msByLang[lang] = (msByLang[lang] ?: 0L) + samples * 1000L / 16000
    }

    companion object {
        const val AUTO = "auto"
    }
}
