package ee.kirjuta.offline.dictation

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import ee.kirjuta.offline.data.Settings

/**
 * Indikaator: helendav rõngas ümber kaamera ava (punane vilgub = kuulab, sinine = saadetud, hall = laeb,
 * oranž = viga). Tekstiga riba ainult vea / teate korral. Kaamera avata ekraanil: väike tuluke paremal üleval.
 * Ei võta fookust (tekst läheb edasi sinna lahtrisse, kus kursor on). Riba puudutus = lõpeta.
 */
class DictationOverlay(
    private val ctx: Context,
    /** Fookuses tekstilahtri asukoht ekraanil (et indikaator seda ei kataks). */
    private val fieldBounds: () -> android.graphics.Rect?,
    private val onTap: () -> Unit,
) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val dp = ctx.resources.displayMetrics.density
    private var shown = false
    private var lastPlace = 0L
    private var lastPhase: DictUi.Phase? = null

    private val bg = GradientDrawable().apply {
        cornerRadius = 40 * dp
        setColor(0xF70E1217.toInt())
        setStroke((1 * dp).toInt(), LINE)
    }
    private val dot = DotView(ctx)
    private val title = TextView(ctx).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = 11f; letterSpacing = 0.12f; setTextColor(TEXT); maxLines = 1
    }
    private val sub = TextView(ctx).apply {
        typeface = Typeface.MONOSPACE
        textSize = 10f; setTextColor(DIM); maxWidth = (200 * dp).toInt(); maxLines = 1
    }
    /** Tekst ainult vea / teate korral; muidu on näha ainult tuluke. */
    private val textBox = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(title); addView(sub)
        visibility = View.GONE
    }
    private val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = bg
        val pad = (5 * dp).toInt()
        setPadding(pad, pad, pad, pad)
        elevation = 6 * dp
        addView(dot, LinearLayout.LayoutParams((16 * dp).toInt(), (16 * dp).toInt()))
        addView(textBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = (8 * dp).toInt(); marginEnd = (6 * dp).toInt()
        })
        setOnClickListener { onTap() }
    }

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.END
        x = (14 * dp).toInt()
        y = (44 * dp).toInt()
    }

    // ---- rõngas kaamera ava ümber ----
    private val ring = RingView(ctx).apply { setOnClickListener { onTap() } } // puudutus = lõpeta
    private var ringShown = false
    private var ringFixed = false
    private val ringParams = WindowManager.LayoutParams(
        0, 0,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30)
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    private var holeCache: RectF? = null
    private var holeRotation = -1

    /** Kaamera ava; arvutatakse uuesti ainult ekraani pööramisel. */
    private fun hole(): RectF? {
        val rot = runCatching { ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).rotation }.getOrDefault(0)
        if (rot != holeRotation) { holeRotation = rot; holeCache = computeHole(); ringOrigin = null }
        return holeCache
    }

    /** Kaamera ava (ümmargune) ekraani koordinaatides või null (pole / sälk / külili). */
    private fun computeHole(): RectF? = runCatching {
        val d = ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val c = d?.cutout ?: return@runCatching null
        var r: RectF? = null
        if (Build.VERSION.SDK_INT >= 31) c.cutoutPath?.let { p -> r = RectF().also { p.computeBounds(it, true) } }
        if (r == null || r!!.isEmpty) {
            val b = c.boundingRectTop.takeIf { !it.isEmpty } ?: return@runCatching null
            val w = b.width().toFloat()
            r = RectF(b.left.toFloat(), b.bottom - w, b.right.toFloat(), b.bottom.toFloat())
        }
        // Xiaomi annab ava asemel ristküliku (nt 68 × 121 = olekuriba kõrgus): ava on selle keskel, läbimõõt = kitsam külg
        val b = r!!
        val dia = minOf(b.width(), b.height())
        if (dia <= 0f || maxOf(b.width(), b.height()) / dia > 2.2f) return@runCatching null // lai sälk, mitte ava
        RectF(b.centerX() - dia / 2, b.centerY() - dia / 2, b.centerX() + dia / 2, b.centerY() + dia / 2)
    }.getOrNull()

    /** Ekraani punkt, mis vastab akna x = 0, y = 0 (ei pruugi olla ekraani nurk); mõõdetakse esimesel näitamisel. */
    private var ringOrigin: IntArray? = null
    /** Seadetest rõnga eelvaade (dikteerimine ei käi). */
    private var previewing = false

    private fun showRing(h: RectF) {
        // kasutaja seadistus (Dikteerimine → Rõngas): nihe ja raadius pikslites
        val sdx = Settings.ringDx(ctx); val sdy = Settings.ringDy(ctx)
        val radius = maxOf(2f, maxOf(h.width(), h.height()) / 2f + Settings.ringSize(ctx))
        val margin = 7 * dp
        val size = (2 * radius + 2 * margin).toInt()
        val sx = h.centerX() - RING_LEFT * dp + sdx - size / 2f // soovitud asukoht ekraanil
        val sy = h.centerY() + RING_DOWN * dp + sdy - size / 2f
        val o = ringOrigin ?: intArrayOf(0, 0)
        val x = (sx - o[0]).toInt(); val y = (sy - o[1]).toInt()
        val changed = ring.holeRadius != radius || ringParams.width != size || ringParams.x != x || ringParams.y != y
        ring.holeRadius = radius
        ringParams.width = size; ringParams.height = size; ringParams.x = x; ringParams.y = y
        if (!ringShown) {
            runCatching { wm.addView(ring, ringParams); ringShown = true; ringFixed = false }
            // kontrolli tegelikku asukohta (akna 0 ei pruugi olla ekraani 0) ja paranda üks kord
            ring.post {
                if (!ringShown || ringFixed) return@post
                ringFixed = true
                val loc = IntArray(2); ring.getLocationOnScreen(loc)
                ringOrigin = intArrayOf(loc[0] - ringParams.x, loc[1] - ringParams.y)
                val dx = sx.toInt() - loc[0]; val dy = sy.toInt() - loc[1]
                if (dx != 0 || dy != 0) {
                    ringParams.x += dx; ringParams.y += dy
                    runCatching { wm.updateViewLayout(ring, ringParams) }
                }
            }
        } else if (changed) {
            ring.invalidate()
            runCatching { wm.updateViewLayout(ring, ringParams) }
        }
    }

    /** Seadete eelvaade: näita rõngast (sinine, ei vilgu) ka siis, kui dikteerimine ei käi. */
    fun previewRing(on: Boolean) {
        previewing = on
        if (Dictation.ui.value.phase != DictUi.Phase.IDLE) { hole()?.let { showRing(it) }; return }
        val h = hole()
        if (on && h != null) {
            ring.color = ACCENT; ring.blinking = false
            showRing(h); ring.invalidate()
        } else removeRing()
    }

    private fun removeRing() {
        if (ringShown) runCatching { wm.removeView(ring) }
        ringShown = false
    }

    fun render(s: DictUi) {
        if (s.phase == DictUi.Phase.IDLE) {
            if (previewing) { removePill(); previewRing(true) } else remove()
            return
        }
        val isError = s.phase == DictUi.Phase.ERROR
        val color = when (s.phase) {
            DictUi.Phase.ERROR -> ORANGE
            DictUi.Phase.SENT -> ACCENT
            DictUi.Phase.LOADING, DictUi.Phase.FINISHING -> DIM
            else -> REC
        }
        val h = hole()
        val needText = isError || s.error != null
        if (h != null) {
            ring.color = if (s.error != null && !isError) ORANGE else color
            ring.blinking = s.active
            ring.invalidate()
            showRing(h)
            // riba ainult teate jaoks
            if (!needText) { removePill(); return }
        } else removeRing()
        val magic = first(Settings.magicWords(ctx), "saada")
        val stop = first(Settings.stopWords(ctx), "lõpeta")
        title.text = when (s.phase) {
            DictUi.Phase.LOADING -> "LAEN…"
            DictUi.Phase.LISTENING -> "KUULAN"
            DictUi.Phase.WRITING -> "KIRJUTAN"
            DictUi.Phase.AWAITING_SEND -> "„${magic.uppercase()}“?"
            DictUi.Phase.SENT -> "SAADETUD ✓"
            DictUi.Phase.FINISHING -> "LÕPETAN…"
            DictUi.Phase.ERROR -> "VIGA"
            DictUi.Phase.IDLE -> ""
        }
        title.setTextColor(if (isError) ORANGE else TEXT)
        val subText = when {
            s.error != null -> s.error
            s.phase == DictUi.Phase.SENT -> "räägi edasi või ütle „$stop“"
            s.preview.isNotEmpty() -> s.preview.takeLast(80)
            else -> "↑+↓ lõpetab"
        }
        sub.text = subText
        sub.setTextColor(if (s.error != null) ORANGE else DIM)
        sub.maxLines = if (s.error != null) 3 else 1
        sub.ellipsize = if (s.error != null) TextUtils.TruncateAt.END else TextUtils.TruncateAt.START
        dot.color = color
        dot.blinking = s.active
        textBox.visibility = if (needText) View.VISIBLE else View.GONE
        bg.setStroke((1 * dp).toInt(), if (s.phase == DictUi.Phase.AWAITING_SEND) ACCENT_DIM else LINE)
        val now = System.currentTimeMillis()
        if (!shown) {
            lastPlace = now; lastPhase = s.phase
            params.y = (44 * dp).toInt()
            runCatching { wm.addView(root, params); shown = true }
            root.post { place() } // tegelik asukoht on teada alles pärast paigutust
        } else if (s.phase != lastPhase || now - lastPlace > 700) {
            lastPlace = now; lastPhase = s.phase
            place()
        }
    }

    /**
     * Vaikimisi ekraani ülaosas. Kui see kataks fookuses lahtrit: lahtri alla, või kui seal on klaviatuur, lahtri kohale.
     * Arvutus ekraani koordinaatides (akna y ei pruugi alata ekraani ülaservast – olekuriba).
     */
    private fun place() {
        if (!shown || !root.isAttachedToWindow || root.height == 0) return
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        val origin = loc[1] - params.y // ekraani y, mis vastab params.y = 0
        val h = root.height
        val gap = (10 * dp).toInt()
        val screenH = ctx.resources.displayMetrics.heightPixels
        val defaultTop = origin + (44 * dp).toInt()
        val f = runCatching { fieldBounds() }.getOrNull()
        var top = defaultTop
        val left = loc[0]; val right = loc[0] + root.width
        if (f != null && f.top < top + h + gap && f.bottom > top - gap && f.left < right && f.right > left) {
            top = f.bottom + gap
            // klaviatuur katab tavaliselt alumise ~45%: siis lahtri kohale
            if (top + h > screenH * 0.55 && f.top - gap - h > origin) top = f.top - gap - h
        }
        val y = top - origin
        if (y != params.y) {
            params.y = y
            runCatching { wm.updateViewLayout(root, params) }
        }
    }

    private fun removePill() {
        if (shown) runCatching { wm.removeView(root) }
        shown = false
    }

    fun remove() {
        removePill()
        removeRing()
    }

    private fun first(list: String, def: String) = Settings.list(list).firstOrNull() ?: def

    private class DotView(ctx: Context) : View(ctx) {
        var color = REC
        var blinking = false
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c: Canvas) {
            val a = if (blinking) 0.35f + 0.65f * (0.5f + 0.5f * Math.cos(System.currentTimeMillis() / 650.0 * Math.PI).toFloat()) else 1f
            val cx = width / 2f; val cy = height / 2f
            p.color = color; p.alpha = (0.25f * 255 * a).toInt()
            c.drawCircle(cx, cy, minOf(cx, cy), p)
            p.alpha = (255 * a).toInt()
            c.drawCircle(cx, cy, minOf(cx, cy) * 0.45f, p)
            if (blinking) postInvalidateDelayed(50)
        }
    }

    /** Helendav rõngas ümber kaamera ava; vilgub. */
    private class RingView(ctx: Context) : View(ctx) {
        var color = REC
        var blinking = false
        var holeRadius = 0f
        private val dp = ctx.resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        override fun onDraw(c: Canvas) {
            val a = if (blinking) 0.25f + 0.75f * (0.5f + 0.5f * Math.cos(System.currentTimeMillis() / 700.0 * Math.PI).toFloat()) else 1f
            val cx = width / 2f; val cy = height / 2f
            val r = holeRadius + 0.5f * dp
            p.color = color
            // pehme kuma
            p.strokeWidth = 4 * dp; p.alpha = (0.22f * 255 * a).toInt()
            c.drawCircle(cx, cy, r + 1f * dp, p)
            // terav rõngas
            p.strokeWidth = 1.6f * dp; p.alpha = (255 * a).toInt()
            c.drawCircle(cx, cy, r, p)
            if (blinking) postInvalidateDelayed(40)
        }
    }

    private companion object {
        /** Xiaomi annab ava asemel olekuriba kõrguse ristküliku; tegelik ava on selle keskpunktist veidi allpool. */
        const val RING_DOWN = 1f
        const val RING_LEFT = 0.7f
        val TEXT = 0xFFE6EBF0.toInt()
        val DIM = 0xFF8893A0.toInt()
        val LINE = 0xFF1B222B.toInt()
        val ACCENT = 0xFF5EE6FF.toInt()
        val ACCENT_DIM = Color.argb(150, 0x5E, 0xE6, 0xFF)
        val REC = 0xFFFF3347.toInt()
        val ORANGE = 0xFFFFA040.toInt()
    }
}
