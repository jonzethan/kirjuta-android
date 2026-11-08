package ee.kirjuta.offline.dictation

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import ee.kirjuta.offline.data.AppLog
import ee.kirjuta.offline.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Hõlbustusteenus (Seaded → Hõlbustus → Kirjuta):
 * - helitugevus üles + alla korraga → dikteerimine sisse/välja (ka hõlbustuse otsetee / nupp);
 * - kirjutab dikteeritud teksti fookuses olevasse tekstilahtrisse ja saadab sõnumi;
 * - näitab ujuvat indikaatorit (TYPE_ACCESSIBILITY_OVERLAY, eraldi luba pole vaja).
 */
class KirjutaAccessibility : AccessibilityService() {
    companion object {
        private const val TAG = "DictA11y"
        /** Kaks klahvi loetakse „korraga“ vajutatuks, kui vahe on alla selle. */
        private const val COMBO_MS = 350L
        @Volatile var instance: KirjutaAccessibility? = null
            private set

        /** Seadetest: näita / peida rõnga eelvaade (rakendab ka uue nihke ja suuruse). Peab olema põhilõimes. */
        fun previewRing(on: Boolean) { instance?.overlay?.previewRing(on) }

        private const val SHORTCUT ="accessibility_shortcut_target_service"

        /**
         * Kas Androidi helitugevuse otsetee on aktiivne (siis püüab süsteem ↑+↓ ise kinni). NB! Puuduv väärtus (null)
         * = vaikimisi otsetee = samuti aktiivne; välja lülitab ainult tühi väärtus.
         */
        fun isShortcutTarget(ctx: Context): Boolean = runCatching {
            val v = android.provider.Settings.Secure.getString(ctx.contentResolver, SHORTCUT)
            v == null || v.contains(ctx.packageName)
        }.getOrDefault(false)

        /** Lülita otsetee välja (vajab WRITE_SECURE_SETTINGS, antakse adb-ga; ilma selleta ainult logi + hoiatus). */
        fun clearShortcut(ctx: Context): Boolean {
            if (!isShortcutTarget(ctx)) return true
            return runCatching {
                android.provider.Settings.Secure.putString(ctx.contentResolver, SHORTCUT, "")
            }.onSuccess { AppLog.i(TAG, "helitugevuse otsetee eemaldatud") }
                .onFailure { AppLog.i(TAG, "HOIATUS: helitugevuse otsetee on sees, ↑+↓ ei jõua äppi (eemaldamise luba puudub)") }
                .getOrDefault(false)
        }
    }

    lateinit var writer: FieldWriter
        private set
    private var overlay: DictationOverlay? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val main = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        AppLog.init(applicationContext)
        writer = FieldWriter(this)
        instance = this
        setupKeys()
        val ov = DictationOverlay(this, { writer.bounds() }) { Dictation.toggle(this) }
        overlay = ov
        scope.launch {
            Dictation.ui.collect {
                ov.render(it)
                if (it.active && !polling) { polling = true; main.post(poll) }
            }
        }
        AppLog.i(TAG, "hõlbustusteenus sees")
        // HyperOS seab otsetee ise, kui teenust seadetes lülitatakse → eemalda kohe ja ka hiljem iga muutuse peale
        clearShortcut(this)
        runCatching {
            contentResolver.registerContentObserver(android.provider.Settings.Secure.getUriFor(SHORTCUT), false, shortcutObserver)
        }
    }

    /**
     * Dikteerimise ajal kontrolli fookuses lahtrit ise iga 0,4 s – kõik äpid (nt Google) ei saada fookuse sündmust,
     * ja siis läheks enne lahtri valimist öeldu lahtrisse.
     */
    private var polling = false
    private val poll = object : Runnable {
        override fun run() {
            if (!Dictation.ui.value.active || instance == null) { polling = false; return }
            runCatching { writer.refocus() }
            main.postDelayed(this, 400)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // kasutaja puudutas lahtrit pärast alustamist → senine tekst sinna
        if (event?.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED && Dictation.ui.value.active && ::writer.isInitialized) {
            main.postDelayed({ writer.refocus() }, 150)
        }
    }
    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        shutdown(); return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown(); super.onDestroy()
    }

    private val shortcutObserver = object : android.database.ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { clearShortcut(this@KirjutaAccessibility) }
    }

    private fun shutdown() {
        if (instance !== this) return
        runCatching { contentResolver.unregisterContentObserver(shortcutObserver) }
        instance = null
        teardownKeys()
        scope.cancel()
        overlay?.remove(); overlay = null
        if (Dictation.ui.value.active) Dictation.stop()
    }

    // ---- helitugevus üles + alla ----
    //
    // Esimene klahv läheb süsteemile edasi (helitugevus, kaamera päästik jne töötavad nagu enne).
    // Kui teine klahv tuleb COMBO_MS jooksul, neelatakse see ja esimese klahvi helitugevuse muutus võetakse tagasi.
    //
    // NB! onKeyEvent peab vastama KOHE ja ilma süsteemipäringuteta (AudioManager, startService …): Xiaomi ootab
    // vastust klahvi edastamise ajal; süsteemipäring siit sees = ummik → „accessibility dispatch key timeout“ ja
    // klahvid jõuavad kohale sekundite pärast või üldse mitte. Kõik muu tehakse pärast, main.post-iga.

    private var firstKey = 0
    private var firstAt = 0L
    private val swallowed = HashSet<Int>()
    @Volatile private var keysEnabled = true
    private val prefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        keysEnabled = Settings.dictVolumeKeys(this)
    }

    /** Helitugevuse muutused (süsteemi teade sisaldab eelmist väärtust) – esimese klahvi muutuse tagasivõtmiseks. */
    private data class VolChange(val stream: Int, val prev: Int, val at: Long)
    private val volChanges = ArrayList<VolChange>()
    private val volReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: android.content.Intent?) {
            val stream = i?.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) ?: -1
            val prev = i?.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1) ?: -1
            if (stream < 0 || prev < 0) return
            val now = android.os.SystemClock.uptimeMillis()
            synchronized(volChanges) {
                volChanges.removeAll { now - it.at > 5000 }
                volChanges += VolChange(stream, prev, now)
            }
        }
    }

    private fun setupKeys() {
        keysEnabled = Settings.dictVolumeKeys(this)
        getSharedPreferences("kirjuta", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(prefsListener)
        runCatching {
            val f = android.content.IntentFilter("android.media.VOLUME_CHANGED_ACTION")
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(volReceiver, f, RECEIVER_NOT_EXPORTED) else registerReceiver(volReceiver, f)
        }.onFailure { AppLog.i(TAG, "helitugevuse jälgimine: $it") }
    }

    private fun teardownKeys() {
        runCatching { getSharedPreferences("kirjuta", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(prefsListener) }
        runCatching { unregisterReceiver(volReceiver) }
    }

    override fun onKeyEvent(e: KeyEvent): Boolean {
        val code = e.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        if (!keysEnabled) return false
        when (e.action) {
            KeyEvent.ACTION_DOWN -> {
                if (code in swallowed) return true // kordus (klahv all)
                if (e.repeatCount > 0) return false
                val other = if (code == KeyEvent.KEYCODE_VOLUME_UP) KeyEvent.KEYCODE_VOLUME_DOWN else KeyEvent.KEYCODE_VOLUME_UP
                if (firstKey == other && e.eventTime - firstAt <= COMBO_MS) {
                    swallowed += code
                    firstKey = 0
                    val since = firstAt
                    main.post {
                        AppLog.i(TAG, "helitugevus ↑+↓")
                        Dictation.toggle(this)
                    }
                    main.postDelayed({ restoreVolumes(since) }, 250)
                    return true
                }
                firstKey = code
                firstAt = e.eventTime
                return false
            }
            KeyEvent.ACTION_UP -> return swallowed.remove(code)
        }
        return false
    }

    /** Võta tagasi esimese klahvi helitugevuse muutus (iga kanali esimene muutus pärast [since]). */
    private fun restoreVolumes(since: Long) {
        val first = synchronized(volChanges) {
            volChanges.filter { it.at >= since - 50 }.groupBy { it.stream }.mapValues { it.value.first().prev }
        }
        if (first.isEmpty()) return
        Thread {
            val am = getSystemService(AudioManager::class.java)
            for ((stream, prev) in first) runCatching { am.setStreamVolume(stream, prev, 0) }
        }.start()
    }
}

/**
 * Kirjutab teksti fookuses olevasse lahtrisse. Hoiab meeles lahtri teksti enne sõnumi algust ([base]) ja seda, mis
 * on selle sõnumi jooksul kirjutatud – nii saab jooksva teksti hiljem täpsemaga asendada.
 */
class FieldWriter(private val svc: AccessibilityService) : TextTarget {
    private val TAG = "DictField"
    private val main = Handler(Looper.getMainLooper())
    private var node: AccessibilityNodeInfo? = null
    private var base = ""
    private var typed = ""
    private var warned = false

    private var lastText = ""
    /** Sõnumi osa, mis öeldi enne selle lahtri valimist – seda siia ei kirjutata. */
    private var skip = ""

    override fun reset() {
        node = null; base = ""; typed = ""; lastText = ""; skip = ""
        warned = false
    }

    /** Uus lahter: sinna läheb ainult see, mis öeldakse pärast selle valimist. */
    private fun startField(n: AccessibilityNodeInfo, saidBefore: String) {
        node = n
        base = fieldText(n)
        typed = ""
        skip = saidBefore
        AppLog.i(TAG, "lahter: ${n.packageName} ${n.className} ${n.viewIdResourceName} sees=\"${base.take(30)}\"")
    }

    /** Sõnumi osa, mis kuulub praegusesse lahtrisse (ilma eelmisse lahtrisse jäänud alguseta). */
    private fun visiblePart(text: String): String {
        if (skip.isEmpty()) return text
        var c = 0
        while (c < skip.length && c < text.length && skip[c] == text[c]) c++
        return text.substring(c).trimStart(' ', '.', ',', '!', '?', '…')
    }

    /** Fookus liikus: uus lahter alustab tühjalt (vana jutt sinna ei lähe). */
    fun refocus() {
        val n = focused()
        if (n == null) { node = null; return } // lahter kadus: järgmine (ka sama) alustab tühjalt
        if (n == node) return
        startField(n, lastText)
        Dictation.onNewField()
    }

    /** Fookuses lahtri asukoht ekraanil. */
    fun bounds(): android.graphics.Rect? {
        val n = focused() ?: return null
        return android.graphics.Rect().also { n.getBoundsInScreen(it) }.takeIf { !it.isEmpty }
    }

    /**
     * Fookuses tekstilahter. Mõni äpp (Waze, Instagram) hoiab sisendfookust mõnel muul vaatel – siis otsi aknast
     * fookuses muudetav lahter. Valimata lahtrisse ei kirjutata.
     */
    private fun focused(): AccessibilityNodeInfo? {
        val f = runCatching { svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        if (f?.isEditable == true) return f
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 1500) {
            val x = queue.removeFirst(); visited++
            if (x.isEditable && x.isFocused && x.isVisibleToUser && x.isEnabled) return x
            for (i in 0 until x.childCount) x.getChild(i)?.let { queue.add(it) }
        }
        return null
    }

    private fun fieldText(n: AccessibilityNodeInfo): String {
        if (n.isShowingHintText) return ""
        val t = n.text?.toString().orEmpty()
        return if (n.hintText != null && t == n.hintText.toString()) "" else t
    }

    private fun compose(t: String) =
        if (t.isEmpty() || base.isEmpty() || base.last().isWhitespace()) base + t else "$base $t"

    override fun update(fullText: String) {
        val saidBefore = lastText
        lastText = fullText
        val n = focused()
        if (n == null) {
            if (!warned && fullText.isNotEmpty()) {
                val any = runCatching { svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
                AppLog.i(TAG, "fookuses tekstilahtrit pole" + (any?.let { " (fookuses ${it.className} ${it.viewIdResourceName}, muudetav=${it.isEditable})" } ?: ""))
                warned = true
            }
            node = null // järgmine lahter alustab tühjalt
            return
        }
        warned = false
        if (node == null || n != node) startField(n, saidBefore)
        else {
            // kasutaja muutis lahtrit käsitsi (nt kustutas mustandi või meie teksti): ära pane kustutatut tagasi
            val cur = fieldText(n)
            val expected = compose(typed)
            if (cur != expected && cur.trimEnd() != expected.trimEnd()) {
                AppLog.i(TAG, "lahtrit muudeti käsitsi (${expected.length} → ${cur.length} märki), alustan lahtri praegusest sisust")
                base = cur; typed = ""; skip = saidBefore
            }
        }
        val text = visiblePart(fullText)
        if (text == typed) return
        val full = compose(text)
        if (setText(n, full)) {
            typed = text; AppLog.i(TAG, "kirjutatud (${full.length} märki)"); return
        }
        // vahel on lahtri viide aegunud (äpp joonistas vaate ümber) → värskenda ja proovi uuesti
        if (n.refresh() && setText(n, full)) {
            typed = text; AppLog.i(TAG, "kirjutatud pärast värskendust"); return
        }
        // varu: mõni äpp ei luba SET_TEXT-i → vali erinev lõpp ja kleebi lõikelaualt
        AppLog.i(TAG, "SET_TEXT ei toiminud (${n.packageName}, toimingud: ${n.actionList.joinToString { it.id.toString() }}), kleebin")
        val old = compose(typed)
        var common = 0
        while (common < old.length && common < full.length && old[common] == full[common]) common++
        select(n, common, old.length)
        if (common < full.length) {
            svc.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Kirjuta", full.substring(common)))
            val ok = n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            n.refresh()
            AppLog.i(TAG, "kleepimine=$ok, lahtris nüüd: \"${fieldText(n).takeLast(40)}\"")
            if (!ok) Dictation.notice("See äpp ei luba kirjutada – tekst on lõikelaual, kleebi ise")
        } else if (common < old.length) {
            n.performAction(AccessibilityNodeInfo.ACTION_CUT)
        }
        typed = text
    }

    private fun setText(n: AccessibilityNodeInfo, s: String): Boolean {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s) }
        if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        select(n, s.length, s.length)
        return true
    }

    private fun select(n: AccessibilityNodeInfo, start: Int, end: Int) {
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        }
        n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
    }

    /** Saada: ekraanil olev saatmisnupp (WhatsApp, Messenger …), muidu klaviatuuri Enter / „Saada“. */
    override fun send() {
        val n = node ?: focused()
        // äpp vahetab mikrofoninupu saatmisnupu vastu alles pärast teksti muutumist
        main.postDelayed({
            val how = when {
                clickSendButton() -> "nupp"
                n != null && Build.VERSION.SDK_INT >= 30 && n.performAction(AccessibilityAction.ACTION_IME_ENTER.id) -> "Enter"
                else -> null
            }
            AppLog.i(TAG, "saatmine: ${how ?: "EI ÕNNESTUNUD"}")
            if (how == null) Dictation.notice("Saatmisnuppu ei leitud – vajuta ise „Saada“")
            reset()
        }, 250)
    }

    private val exactLabels = setOf("send", "saada", "saatke", "send message", "saada sõnum", "sõnumi saatmine", "отправить")
    private val badWords = listOf("voice", "hääl", "audio", "sticker", "kleeps", "gif", "photo", "foto", "pilt", "location",
        "asukoht", "feedback", "tagasiside", "money", "raha", "later", "hiljem", "schedule", "ajasta")

    private fun score(x: AccessibilityNodeInfo): Int {
        if (!x.isVisibleToUser || !x.isEnabled) return 0
        val label = DictationEngine.norm((x.contentDescription ?: x.text ?: "").toString())
        if (badWords.any { it in label }) return 0
        if (label in exactLabels) return 3
        val id = x.viewIdResourceName?.substringAfter(":id/")?.lowercase().orEmpty()
        if (id.isNotEmpty() && badWords.none { it in id } &&
            (id == "send" || id.startsWith("send") || id.endsWith("send") || id.endsWith("send_button") || id.endsWith("sendbutton"))
        ) return 2
        if (label.length <= 25 && (label.startsWith("send ") || label.startsWith("saada "))) return 1
        return 0
    }

    private fun clickSendButton(): Boolean {
        val root = svc.rootInActiveWindow ?: return false
        var best: AccessibilityNodeInfo? = null
        var bestScore = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 3000) {
            val x = queue.removeFirst(); visited++
            val s = score(x)
            if (s > bestScore) { best = x; bestScore = s }
            for (i in 0 until x.childCount) x.getChild(i)?.let { queue.add(it) }
        }
        var target = best ?: return false
        while (!target.isClickable) target = target.parent ?: return false
        AppLog.i(TAG, "saatmisnupp: ${best.contentDescription ?: best.text} id=${best.viewIdResourceName}")
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }
}
