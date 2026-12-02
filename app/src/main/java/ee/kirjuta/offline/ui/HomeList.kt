package ee.kirjuta.offline.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DismissDirection
import androidx.compose.material3.DismissValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SwipeToDismiss
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDismissState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ee.kirjuta.offline.data.SessionInfo
import ee.kirjuta.offline.data.Sessions
import ee.kirjuta.offline.data.formatClock
import java.io.File
import java.util.Date

/**
 * Salvestiste nimekiri: kinnitatud üleval, ülejäänud päevade kaupa.
 * Libista vasakule = kustuta (saab tagasi võtta), paremale = kinnita üles / vabasta.
 */
@Composable
fun SessionList(
    list: List<SessionInfo>,
    locked: Set<String>,
    onOpen: (File) -> Unit,
    onDelete: (SessionInfo) -> Unit,
    onTogglePin: (SessionInfo) -> Unit,
    /** Märk: TÄPSUSTATUD / KIIRE / OOTAB / TÖÖS. */
    status: (SessionInfo) -> String? = { null },
    /** Otsingu vastete arv salvestise kohta (null = otsing pole aktiivne). */
    matches: Map<String, Int>? = null,
) {
    val rowExtra = RowExtra(status, matches)
    val pinned = list.filter { it.pinned }
    val byDay = list.filter { !it.pinned }.groupBy { Sessions.dayFormat.format(Date(it.startedAt)) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 12.dp)) {
        if (pinned.isNotEmpty()) {
            item(key = "h-pinned") { Header("▲ KINNITATUD", accent = true) }
            items(pinned, key = { it.dir.name }) {
                SwipeRow(it, it.dir.name !in locked, onOpen, onDelete, onTogglePin, rowExtra)
            }
        }
        byDay.forEach { (day, sessions) ->
            item(key = "h-$day") { Header(day.uppercase()) }
            items(sessions, key = { it.dir.name }) {
                SwipeRow(it, it.dir.name !in locked, onOpen, onDelete, onTogglePin, rowExtra)
            }
        }
        item(key = "hint") {
            Text(
                if (matches != null) "${list.size} salvestist, ${matches.values.sum()} vastet" else "← kustuta · kinnita →",
                style = K.stamp.copy(fontSize = 10.sp),
                modifier = Modifier.fillMaxWidth().padding(top = 18.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}

@Composable
private fun Header(text: String, accent: Boolean = false) {
    Text(
        text, style = K.label.copy(fontSize = 10.sp, color = if (accent) K.Accent else K.TextFaint),
        modifier = Modifier.padding(start = 18.dp, top = 18.dp, bottom = 6.dp)
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeRow(
    info: SessionInfo,
    enabled: Boolean,
    onOpen: (File) -> Unit,
    onDelete: (SessionInfo) -> Unit,
    onTogglePin: (SessionInfo) -> Unit,
    extra: RowExtra,
) {
    if (!enabled) {
        SessionRow(info, onOpen, extra); return
    }
    val state = rememberDismissState(confirmValueChange = { v ->
        when (v) {
            DismissValue.DismissedToStart -> { onDelete(info); true }
            DismissValue.DismissedToEnd -> { onTogglePin(info); false } // kinnitamine: rida jääb paika
            else -> false
        }
    })
    SwipeToDismiss(
        state = state,
        directions = setOf(DismissDirection.StartToEnd, DismissDirection.EndToStart),
        background = {
            val dir = state.dismissDirection
            val toEnd = dir == DismissDirection.StartToEnd
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        when (dir) {
                            DismissDirection.EndToStart -> K.Rec.copy(alpha = 0.22f)
                            DismissDirection.StartToEnd -> K.Accent.copy(alpha = 0.14f)
                            null -> K.Bg
                        }
                    )
                    .padding(horizontal = 22.dp),
                contentAlignment = if (toEnd) Alignment.CenterStart else Alignment.CenterEnd
            ) {
                if (dir != null) Text(
                    if (toEnd) (if (info.pinned) "▼ VABASTA" else "▲ KINNITA") else "KUSTUTA",
                    style = K.label.copy(color = if (toEnd) K.Accent else K.Rec)
                )
            }
        },
        dismissContent = { SessionRow(info, onOpen, extra) }
    )
}

class RowExtra(val status: (SessionInfo) -> String?, val matches: Map<String, Int>?)

@Composable
private fun SessionRow(it: SessionInfo, onOpen: (File) -> Unit, extra: RowExtra) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(K.Bg)
            .clickable { onOpen(it.dir) }
            .padding(horizontal = 18.dp, vertical = 12.dp)
    ) {
        Column(Modifier.width(58.dp)) {
            Text(Sessions.timeFormat.format(Date(it.startedAt)), style = K.label.copy(color = K.Text, letterSpacing = 1.sp))
            Spacer(Modifier.height(4.dp))
            Text(formatClock(it.durationMs), style = K.stamp.copy(color = K.Accent))
        }
        Column(Modifier.weight(1f)) {
            it.title?.let { t ->
                Text(t, style = K.label.copy(color = K.Text, letterSpacing = 0.5.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(3.dp))
            }
            Text(
                it.preview.ifBlank { "(tekst puudub)" },
                style = K.body.copy(fontSize = 15.sp, lineHeight = 21.sp, color = K.TextDim),
                maxLines = 2, overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Tag(if (it.lang == "en") "ENG" else "EST")
            extra.status(it)?.let { st -> Tag(st, accent = st != "KIIRE") }
            extra.matches?.get(it.dir.name)?.let { n -> Tag("$n vastet", accent = true) }
            if (it.speakers > 0) Row(verticalAlignment = Alignment.CenterVertically) {
                repeat(it.speakers.coerceAtMost(5)) { i ->
                    Box(Modifier.padding(start = 2.dp).size(5.dp).clip(CircleShape).background(speakerColor(i)))
                }
            }
            if (it.pinned) Text("▲", style = K.stamp.copy(color = K.Accent, fontSize = 10.sp))
        }
    }
}

@Composable
private fun Tag(text: String, accent: Boolean = false) {
    Text(
        text,
        style = K.stamp.copy(fontSize = 9.sp, color = if (accent) K.Accent else K.TextFaint),
        modifier = Modifier.clip(RoundedCornerShape(4.dp))
            .border(1.dp, if (accent) K.Accent.copy(alpha = 0.45f) else K.Line, RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 2.dp)
    )
}

/** "Kustutatud · VÕTA TAGASI" riba. */
@Composable
fun UndoBar(text: String, onUndo: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .padding(12.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(K.Surface)
            .border(1.dp, K.Line, RoundedCornerShape(12.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, style = K.label.copy(color = K.Text), modifier = Modifier.weight(1f))
        Text("VÕTA TAGASI", style = K.label.copy(color = K.Accent), modifier = Modifier.clickable(onClick = onUndo).padding(4.dp))
    }
}
