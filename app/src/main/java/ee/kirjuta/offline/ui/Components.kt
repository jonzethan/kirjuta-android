package ee.kirjuta.offline.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import ee.kirjuta.offline.data.Search
import ee.kirjuta.offline.data.Settings
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Path
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import android.media.MediaPlayer
import java.io.File
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ee.kirjuta.offline.data.Segment
import ee.kirjuta.offline.data.formatClock
import kotlinx.coroutines.delay

/** Õrn tehniline ruudustik taustal. */
fun Modifier.gridBackground(step: Dp = 28.dp): Modifier = this
    .background(K.Bg)
    .drawBehind {
        val s = step.toPx()
        var x = s
        while (x < size.width) {
            drawLine(K.Grid, Offset(x, 0f), Offset(x, size.height), 1f); x += s
        }
        var y = s
        while (y < size.height) {
            drawLine(K.Grid, Offset(0f, y), Offset(size.width, y), 1f); y += s
        }
    }

@Composable
fun blink(periodMs: Int = 650): Float {
    val t = rememberInfiniteTransition(label = "blink")
    val a by t.animateFloat(
        initialValue = 1f, targetValue = 0.15f,
        animationSpec = infiniteRepeatable(tween(periodMs), RepeatMode.Reverse), label = "blinkA"
    )
    return a
}

/** Diktofoni punane tuluke. */
@Composable
fun RecLed(active: Boolean, size: Dp = 8.dp) {
    val a = if (active) blink() else 1f
    val color = if (active) K.Rec else K.TextFaint
    Box(
        Modifier
            .size(size * 2.2f)
            .drawBehind {
                if (active) drawCircle(
                    Brush.radialGradient(listOf(K.Rec.copy(alpha = 0.45f * a), Color.Transparent)),
                    radius = this.size.minDimension / 2
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier
                .size(size)
                .alpha(if (active) 0.35f + 0.65f * a else 1f)
                .clip(CircleShape)
                .background(color)
        )
    }
}

@Composable
fun TopBar(recording: Boolean, right: @Composable () -> Unit = {}) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RecLed(recording)
        Spacer(Modifier.width(6.dp))
        Text("KIRJUTA", style = K.label.copy(color = K.Text, fontSize = 13.sp, letterSpacing = 5.sp, fontWeight = FontWeight.Medium))
        Spacer(Modifier.weight(1f))
        right()
    }
}

@Composable
fun Waveform(levels: List<Float>, active: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val n = levels.size
        val gap = 3.dp.toPx()
        val w = (size.width - gap * (n - 1)) / n
        val mid = size.height / 2
        levels.forEachIndexed { i, l ->
            val v = if (active) (Math_sqrt(l) * 0.95f + 0.05f) else 0.05f
            val h = (size.height * v).coerceAtLeast(2.dp.toPx())
            val alpha = if (active) 0.25f + 0.75f * (i.toFloat() / n) else 1f
            drawRoundRect(
                color = (if (active) K.Rec else K.Line).copy(alpha = alpha),
                topLeft = Offset(i * (w + gap), mid - h / 2),
                size = Size(w, h),
                cornerRadius = CornerRadius(w / 2, w / 2)
            )
        }
    }
}

private fun Math_sqrt(x: Float) = kotlin.math.sqrt(x.toDouble()).toFloat()

/** Suur salvestusnupp: ring + punane täpp, salvestamise ajal muutub ruuduks. */
@Composable
fun RecordButton(recording: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val inner by animateDpAsState(if (recording) 26.dp else 58.dp, label = "inner")
    val corner by animateDpAsState(if (recording) 6.dp else 29.dp, label = "corner")
    val pulse = if (recording) blink(900) else 0f
    Box(
        Modifier
            .size(88.dp)
            .drawBehind {
                if (recording) drawCircle(
                    Brush.radialGradient(listOf(K.Rec.copy(alpha = 0.28f * pulse), Color.Transparent)),
                    radius = size.minDimension * 0.75f
                )
            }
            .border(1.5.dp, if (recording) K.Rec.copy(alpha = 0.7f) else K.Line, CircleShape)
            .clip(CircleShape)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier
                .size(inner)
                .clip(RoundedCornerShape(corner))
                .background(if (enabled) K.Rec else K.TextFaint)
        )
    }
}

@Composable
fun ActionChip(label: String, accent: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, if (accent) K.Accent.copy(alpha = 0.5f) else K.Line, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(label, style = K.label.copy(color = if (accent) K.Accent else K.Text, letterSpacing = 1.5.sp))
    }
}

@Composable
fun ActionsRow(onText: () -> Unit, onAudio: () -> Unit, onCopy: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
    ) {
        ActionChip("EKSPORT ↗", onClick = onText)
        ActionChip("HELI ↗", onClick = onAudio)
        ActionChip("KOPEERI", onClick = onCopy)
    }
}

/** Ühe lõigu rida: ajatempel vasakul, tekst paremal; uus lõik "trükitakse" ekraanile. */
@Composable
fun SegmentRow(
    seg: Segment, animate: Boolean, active: Boolean = false, onClick: (() -> Unit)? = null,
    speakerLabel: String? = null, onSpeakerClick: (() -> Unit)? = null,
    /** Otsingusõna: vasted tõstetakse esile; [currentMatch] = see lõik on otsingus valitud. */
    query: String = "", currentMatch: Boolean = false,
) {
    var shown by remember(seg.startMs, seg.text) { mutableIntStateOf(if (animate) 0 else seg.text.length) }
    LaunchedEffect(seg.startMs, seg.text) {
        if (animate) {
            val step = (900 / seg.text.length.coerceAtLeast(1)).coerceIn(4, 22).toLong()
            while (shown < seg.text.length) {
                shown = (shown + 1).coerceAtMost(seg.text.length); delay(step)
            }
        }
    }
    if (speakerLabel != null && seg.speaker >= 0) {
        val c = speakerColor(seg.speaker)
        Row(
            Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Spacer(Modifier.width(56.dp))
            Box(Modifier.size(6.dp).clip(CircleShape).background(c))
            Spacer(Modifier.width(8.dp))
            Text(
                speakerLabel.uppercase(),
                style = K.label.copy(color = c, fontSize = 10.sp),
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .then(if (onSpeakerClick != null) Modifier.clickable(onClick = onSpeakerClick) else Modifier)
                    .padding(horizontal = 4.dp, vertical = 2.dp)
            )
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) K.Accent.copy(alpha = 0.07f) else Color.Transparent)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 8.dp, horizontal = 4.dp)
    ) {
        Text(
            formatClock(seg.startMs),
            style = K.stamp.copy(color = if (active) K.Accent else K.TextFaint),
            modifier = Modifier.width(52.dp).padding(top = 6.dp)
        )
        val ranges = if (query.isBlank() || shown < seg.text.length) emptyList() else Search.ranges(seg.text, query)
        if (ranges.isEmpty()) Text(seg.text.take(shown), style = K.body)
        else Text(highlight(seg.text, ranges, currentMatch), style = K.body)
    }
}

private fun highlight(text: String, ranges: List<IntRange>, strong: Boolean): AnnotatedString = buildAnnotatedString {
    var last = 0
    for (r in ranges) {
        append(text.substring(last, r.first))
        withStyle(SpanStyle(background = K.Accent.copy(alpha = if (strong) 0.45f else 0.2f), color = K.Text)) {
            append(text.substring(r.first, r.last + 1))
        }
        last = r.last + 1
    }
    append(text.substring(last))
}

/** Vilkuv kursor = "kuulan". */
@Composable
fun LiveCursor(label: String) {
    val a = blink(500)
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.width(52.dp))
        Box(Modifier.size(width = 9.dp, height = 20.dp).alpha(a).background(K.Accent))
        Spacer(Modifier.width(10.dp))
        Text(label, style = K.label.copy(color = K.TextFaint))
    }
}

@Composable
fun Transcript(
    segments: List<Segment>,
    live: Boolean,
    liveLabel: String,
    animateLast: Boolean,
    state: LazyListState,
    modifier: Modifier = Modifier,
    activeStart: Long? = null,
    onSegmentClick: ((Segment) -> Unit)? = null,
) {
    // reverseLayout: uusim all, ekraan "jookseb" ülespoole nagu teleprompter
    LazyColumn(modifier, state = state, reverseLayout = true, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 18.dp, vertical = 12.dp)) {
        if (live) item(key = "cursor") { LiveCursor(liveLabel) }
        val rev = segments.asReversed()
        items(rev, key = { it.startMs }) { seg ->
            SegmentRow(
                seg, animate = animateLast && seg === segments.last(),
                active = seg.startMs == activeStart,
                onClick = onSegmentClick?.let { cb -> { cb(seg) } }
            )
        }
    }
}

@Composable
fun Divider() = Box(Modifier.fillMaxWidth().height(1.dp).background(K.Line))

/** Keelevalik: liugur AUTO | EST | ENG (AUTO = eesti/inglise tuvastatakse lõigu kaupa). */
@Composable
fun LangSwitch(lang: String, enabled: Boolean, onChange: (String) -> Unit) {
    val options = listOf("auto" to "AUTO", "et" to "EST", "en" to "ENG")
    val idx = options.indexOfFirst { it.first == lang }.coerceAtLeast(0)
    val itemW = 64.dp
    val offset by animateDpAsState(itemW * idx, label = "langThumb")
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .border(1.dp, K.Line, RoundedCornerShape(50))
            .padding(3.dp)
    ) {
        Box(
            Modifier
                .padding(start = offset)
                .size(width = itemW, height = 30.dp)
                .clip(RoundedCornerShape(50))
                .background(K.Accent.copy(alpha = 0.14f))
                .border(1.dp, K.Accent.copy(alpha = 0.55f), RoundedCornerShape(50))
        )
        Row {
            options.forEach { (code, label) ->
                Box(
                    Modifier
                        .size(width = itemW, height = 30.dp)
                        .clip(RoundedCornerShape(50))
                        .clickable(enabled = enabled) { onChange(code) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(label, style = K.label.copy(color = if (code == lang) K.Accent else K.TextFaint, letterSpacing = 2.sp))
                }
            }
        }
    }
}

/** Lihtne helimängija salvestise jaoks. */
class AudioPlayer(private val file: File, initialSpeed: Float = 1f) {
    private var mp: MediaPlayer? = null
    /** Taasesituse kiirus 0,5–2× (helikõrgus jääb samaks). */
    var speed by mutableFloatStateOf(initialSpeed)
        private set

    fun changeSpeed(v: Float) {
        speed = v
        mp?.let { if (it.isPlaying) applySpeed(it) }
    }

    // NB: playbackParams peatatud mängijale paneb selle mängima – seega ainult mängimise ajal
    private fun applySpeed(p: MediaPlayer) {
        runCatching { p.playbackParams = p.playbackParams.setSpeed(speed) }
    }
    var playing by mutableStateOf(false)
        private set
    var posMs by mutableLongStateOf(0L)
        private set
    var durMs by mutableLongStateOf(((file.length() - 44).coerceAtLeast(0)) / 32)
        private set

    private fun ensure(): MediaPlayer? {
        mp?.let { return it }
        return runCatching {
            MediaPlayer().apply {
                setDataSource(file.absolutePath)
                prepare()
                setOnCompletionListener { this@AudioPlayer.playing = false; posMs = durMs }
            }
        }.getOrNull()?.also { mp = it; durMs = it.duration.toLong() }
    }

    fun toggle() {
        val p = ensure() ?: return
        if (p.isPlaying) {
            p.pause(); playing = false
        } else {
            if (posMs >= durMs - 200) p.seekTo(0)
            p.start(); applySpeed(p); playing = true
        }
    }

    fun seek(ms: Long, play: Boolean = false) {
        val p = ensure() ?: return
        p.seekTo(ms.toInt()); posMs = ms
        if (play && !p.isPlaying) {
            p.start(); applySpeed(p); playing = true
        }
    }

    fun tick() {
        mp?.let { if (it.isPlaying) posMs = it.currentPosition.toLong() }
    }

    fun release() {
        mp?.release(); mp = null; playing = false
    }
}

@Composable
fun rememberPlayer(file: File): AudioPlayer {
    val ctx = LocalContext.current
    val p = remember(file.absolutePath, file.length()) { AudioPlayer(file, Settings.playbackSpeed(ctx)) }
    DisposableEffect(p) { onDispose { p.release() } }
    LaunchedEffect(p, p.playing) {
        while (p.playing) {
            p.tick(); delay(120)
        }
    }
    return p
}

/** Mängitava lõigu algus (esiletõstmiseks). */
fun activeSegmentStart(segments: List<Segment>, player: AudioPlayer): Long? {
    if (!player.playing && player.posMs == 0L) return null
    return segments.lastOrNull { it.startMs <= player.posMs + 150 }?.startMs
}

@Composable
fun PlayerBar(player: AudioPlayer, modifier: Modifier = Modifier) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    Row(modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(42.dp)
                .clip(CircleShape)
                .border(1.dp, K.Accent.copy(alpha = 0.6f), CircleShape)
                .clickable { player.toggle() },
            contentAlignment = Alignment.Center
        ) {
            Canvas(Modifier.size(14.dp)) {
                if (player.playing) {
                    val w = size.width * 0.32f
                    drawRect(K.Accent, topLeft = Offset(0f, 0f), size = Size(w, size.height))
                    drawRect(K.Accent, topLeft = Offset(size.width - w, 0f), size = Size(w, size.height))
                } else {
                    val path = Path().apply {
                        moveTo(size.width * 0.12f, 0f); lineTo(size.width, size.height / 2)
                        lineTo(size.width * 0.12f, size.height); close()
                    }
                    drawPath(path, K.Accent)
                }
            }
        }
        Spacer(Modifier.width(12.dp))
        Text(formatClock(player.posMs), style = K.stamp.copy(color = K.Text))
        Slider(
            value = dragging ?: (if (player.durMs > 0) player.posMs.toFloat() / player.durMs else 0f),
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let { player.seek((it * player.durMs).toLong()) }
                dragging = null
            },
            colors = SliderDefaults.colors(
                thumbColor = K.Accent, activeTrackColor = K.Accent, inactiveTrackColor = K.Line
            ),
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
        )
        Text(formatClock(player.durMs), style = K.stamp)
        Spacer(Modifier.width(8.dp))
        val ctx = LocalContext.current
        Text(
            speedLabel(player.speed),
            style = K.label.copy(color = if (player.speed != 1f) K.Accent else K.TextDim, fontSize = 11.sp),
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .border(1.dp, if (player.speed != 1f) K.Accent.copy(alpha = 0.5f) else K.Line, RoundedCornerShape(8.dp))
                .clickable {
                    val next = SPEEDS[(SPEEDS.indexOf(player.speed) + 1).mod(SPEEDS.size)]
                    player.changeSpeed(next); Settings.setPlaybackSpeed(ctx, next)
                }
                .padding(horizontal = 7.dp, vertical = 6.dp)
        )
    }
}

private val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

fun speedLabel(v: Float): String =
    (if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString().trimEnd('0').replace('.', ',')) + "×"

private val speakerPalette = listOf(
    Color(0xFF5EE6FF), Color(0xFFFFB547), Color(0xFFB48CFF), Color(0xFF6BE38F), Color(0xFFFF7AB8), Color(0xFF7AA2FF),
)

fun speakerColor(speaker: Int): Color = speakerPalette[speaker.mod(speakerPalette.size)]
