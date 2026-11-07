package ee.kirjuta.offline.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.alpha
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ee.kirjuta.offline.FileJobService
import ee.kirjuta.offline.data.AppState
import ee.kirjuta.offline.data.Job
import ee.kirjuta.offline.data.ModelStore
import ee.kirjuta.offline.data.SessionInfo
import ee.kirjuta.offline.data.Sessions
import ee.kirjuta.offline.data.Settings
import ee.kirjuta.offline.data.Share
import ee.kirjuta.offline.data.formatClock
import ee.kirjuta.offline.engine.Diarizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Date

/** Avaekraan: salvestiste nimekiri päevade kaupa + salvestusnupp + keelevalik. */
@Composable
fun HomeScreen(onRecord: () -> Unit, onOpen: (File) -> Unit, onOpenLive: () -> Unit, onDictation: () -> Unit = {}) {
    val ctx = LocalContext.current
    val s by AppState.state.collectAsState()
    var items by remember { mutableStateOf<List<SessionInfo>?>(null) }
    var lang by remember { mutableStateOf(Settings.lang(ctx)) }
    val busy = s.recording || s.finishing
    val job = s.job
    // värskenda nimekirja, kui salvestamine või failitöö lõpeb / algab
    val scope = rememberCoroutineScope()
    var reload by remember { mutableStateOf(0) }
    LaunchedEffect(busy, job == null, job?.dir, reload) {
        val current = s.sessionDir?.name?.takeIf { busy }
        items = Sessions.list(ctx).filter { it.dir.name != current }
    }
    var pendingUri by remember { mutableStateOf<android.net.Uri?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> pendingUri = uri }
    var undo by remember { mutableStateOf<File?>(null) }
    LaunchedEffect(undo) { if (undo != null) { delay(5000); undo = null } }
    val locked = setOfNotNull(s.sessionDir?.name?.takeIf { busy }, job?.dir?.name)

    Column(Modifier.fillMaxSize().gridBackground()) {
        TopBar(recording = s.recording) {
            ActionChip("DIKTEERI") { onDictation() }
            Spacer(Modifier.width(8.dp))
            if (!busy && job == null) {
                ActionChip("+ HELIFAIL") { picker.launch(arrayOf("audio/*")) }
                Spacer(Modifier.width(10.dp))
            }
        }
        Divider()

        if (job != null) {
            Row(
                Modifier.fillMaxWidth().clickable { onOpen(job.dir) }.background(K.Accent.copy(alpha = 0.06f))
                    .padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    jobLabel(job) + (if (job.progress >= 0f) " · ${(job.progress * 100).toInt()}%" else "…"),
                    style = K.label.copy(color = K.Accent)
                )
                Spacer(Modifier.width(10.dp))
                Text(job.title, style = K.stamp.copy(color = K.TextDim), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text("AVA →", style = K.label.copy(color = K.Text))
            }
            if (job.progress >= 0f) LinearProgressIndicator(progress = job.progress, color = K.Accent, trackColor = K.Line, modifier = Modifier.fillMaxWidth().height(2.dp))
            else LinearProgressIndicator(color = K.Accent, trackColor = K.Line, modifier = Modifier.fillMaxWidth().height(2.dp))
        }

        if (busy) {
            // käimasolev salvestis – tagasi selle juurde
            Row(
                Modifier.fillMaxWidth().clickable(onClick = onOpenLive).background(K.Rec.copy(alpha = 0.08f))
                    .padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RecLed(s.recording, 6.dp)
                Spacer(Modifier.width(8.dp))
                Text(if (s.recording) "SALVESTAB · ${formatClock(s.elapsedMs)}" else "LÕPETAB KIRJUTAMIST…", style = K.label.copy(color = K.Rec))
                Spacer(Modifier.weight(1f))
                Text("AVA →", style = K.label.copy(color = K.Text))
            }
            Divider()
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            val list = items
            when {
                list == null -> {}
                list.isEmpty() -> Column(
                    Modifier.align(Alignment.Center).padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("— VALMIS —", style = K.label.copy(color = K.Accent))
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Vajuta punast nuppu ja räägi.\nTekst ilmub lause haaval.\nKõik töötab telefonis, internetita.",
                        style = K.body.copy(color = K.TextDim, fontSize = 15.sp, lineHeight = 23.sp),
                        textAlign = TextAlign.Center
                    )
                }
                else -> SessionList(
                    list, locked, onOpen,
                    onDelete = { info ->
                        items = list - info
                        scope.launch {
                            undo = withContext(Dispatchers.IO) { Sessions.moveToTrash(ctx, info.dir) }
                        }
                    },
                    onTogglePin = { info ->
                        Sessions.setPinned(info.dir, !info.pinned); reload++
                    }
                )
            }
            undo?.let { trashed ->
                UndoBar("Salvestis kustutatud", modifier = Modifier.align(Alignment.BottomCenter), onUndo = {
                    Sessions.restore(ctx, trashed); undo = null; reload++
                })
            }
        }

        Divider()
        Column(Modifier.fillMaxWidth().background(K.Bg), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(18.dp))
            LangSwitch(lang, enabled = !busy) { lang = it; Settings.setLang(ctx, it) }
            Spacer(Modifier.height(18.dp))
            RecordButton(recording = false, enabled = !busy && job == null && !s.dictating, onClick = onRecord)
            Spacer(Modifier.height(10.dp))
            Text(
                when {
                    s.error != null && !busy -> s.error!!
                    s.modelLoading -> "laadin mudelit…"
                    busy -> "salvestis käib"
                    s.dictating -> "dikteerimine käib"
                    job != null -> "oota, fail on töös"
                    else -> "uus salvestis"
                },
                style = K.label.copy(fontSize = 10.sp, color = K.TextFaint)
            )
            Spacer(Modifier.height(22.dp))
        }
    }

    pendingUri?.let { uri ->
        SpeakerChoiceDialog(
            title = "HELIFAIL",
            note = "Fail kirjutatakse täis 30 s akendega (~0,5× heli pikkusest). Kõnelejate eristamine lisab veidi aega.",
            confirmLabel = "ALUSTA",
            allowOff = true,
            onDismiss = { pendingUri = null },
            onConfirm = { n -> FileJobService.import(ctx, uri, lang, n); pendingUri = null }
        )
    }
}

fun jobLabel(job: Job) = when (job.phase) {
    Job.DECODE -> "TEISENDAN"
    Job.DIARIZE -> "ERISTAN KÕNELEJAID"
    else -> "KIRJUTAN"
}

/** Käimasolev salvestis: tekst jookseb, lainekuju, kell, stopp-nupp. Pärast lõppu ekspordinupud. */
@Composable
fun LiveScreen(onStop: () -> Unit, onBack: () -> Unit, onOpen: (File) -> Unit) {
    val ctx = LocalContext.current
    val s by AppState.state.collectAsState()
    val listState = rememberLazyListState()
    BackHandler(onBack = onBack)

    LaunchedEffect(s.segments.size) {
        if (s.segments.isNotEmpty()) listState.animateScrollToItem(0)
    }
    val busy = s.recording || s.finishing
    // "töötab ka lukus ekraaniga" – näitab 3,5 s ja hajub
    var showHint by remember { mutableStateOf(true) }
    LaunchedEffect(s.recording) {
        if (s.recording) {
            showHint = true; delay(3500); showHint = false
        }
    }
    val hintAlpha by animateFloatAsState(if (showHint) 1f else 0f, tween(900), label = "hint")
    val dirNow = s.sessionDir
    val player = if (!busy && dirNow != null) rememberPlayer(Sessions.audio(dirNow)) else null
    var refineAsk by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().gridBackground()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = "Tagasi", tint = K.TextDim) }
            RecLed(s.recording, 7.dp)
            Spacer(Modifier.width(4.dp))
            Text(
                when {
                    s.recording -> "SALVESTAB"
                    s.finishing -> "LÕPETAB"
                    else -> "VALMIS"
                },
                style = K.label.copy(color = if (s.recording) K.Rec else K.Text, letterSpacing = 3.sp)
            )
            Spacer(Modifier.weight(1f))
            Text(if (s.lang == "en") "ENG" else "EST", style = K.label.copy(color = K.Accent), modifier = Modifier.padding(end = 14.dp))
        }
        Divider()

        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (s.segments.isEmpty() && !busy) {
                Text("(teksti ei tuvastatud)", style = K.body.copy(color = K.TextFaint), modifier = Modifier.align(Alignment.Center))
            } else {
                val label = when {
                    s.finishing -> "kirjutan viimast lõiku…"
                    s.processing && s.backlogMs > 3000 -> "kirjutan · järjekorras ${s.backlogMs / 1000} s"
                    s.processing -> "kirjutan…"
                    else -> "kuulan"
                }
                Transcript(
                    segments = s.segments, live = busy, liveLabel = label, animateLast = busy,
                    state = listState, modifier = Modifier.fillMaxSize(),
                    activeStart = player?.let { activeSegmentStart(s.segments, it) },
                    onSegmentClick = player?.let { p -> { seg -> p.seek(seg.startMs, play = true) } }
                )
            }
        }

        Divider()
        Column(Modifier.fillMaxWidth().background(K.Bg), horizontalAlignment = Alignment.CenterHorizontally) {
            val dir = s.sessionDir
            if (!busy && dir != null) {
                Spacer(Modifier.height(14.dp))
                player?.let { PlayerBar(it) }
                Spacer(Modifier.height(10.dp))
                ActionsRow(
                    onText = { Share.text(ctx, dir, s.segments) },
                    onAudio = { Share.audio(ctx, dir) },
                    onCopy = { Share.copy(ctx, dir, s.segments) },
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionChip("← KÕIK SALVESTISED", onClick = onBack)
                    if (s.job == null) ActionChip("TÄPSUSTA", accent = true) { refineAsk = true }
                }
                Spacer(Modifier.height(28.dp))
            } else {
                Spacer(Modifier.height(16.dp))
                Waveform(
                    s.levels, active = s.recording,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).height(36.dp)
                )
                Spacer(Modifier.height(14.dp))
                Text(formatClock(s.elapsedMs, forceHours = true), style = K.clock)
                Spacer(Modifier.height(4.dp))
                Text(
                    s.error ?: if (s.recording) "töötab ka lukus ekraaniga" else "kirjutan viimase lõigu…",
                    style = K.label.copy(fontSize = 10.sp, color = if (s.error != null) K.Rec else K.TextFaint),
                    modifier = Modifier.alpha(if (s.error != null || !s.recording) 1f else hintAlpha)
                )
                Spacer(Modifier.height(18.dp))
                RecordButton(recording = s.recording, enabled = s.recording, onClick = onStop)
                Spacer(Modifier.height(28.dp))
            }
        }
    }
    if (refineAsk && dirNow != null) {
        SpeakerChoiceDialog(
            title = "TÄPSUSTA",
            note = "Kogu heli kirjutatakse uuesti täis 30 s akende ja täpsema otsinguga (~0,5× heli pikkusest). Praegune tekst jääb varuks.",
            confirmLabel = "ALUSTA", allowOff = true,
            onDismiss = { refineAsk = false },
            onConfirm = { n -> refineAsk = false; FileJobService.refine(ctx, dirNow, n); onOpen(dirNow) }
        )
    }
}

@Composable
fun SessionDetailScreen(dir: File, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val st by AppState.state.collectAsState()
    val job = st.job?.takeIf { it.dir == dir }
    // failitöö ajal loe tekst uuesti, kui edenemine muutub
    var namesVersion by remember { mutableStateOf(0) }
    val segments = remember(dir, job?.progress, job?.phase, job == null) { Sessions.loadSegments(dir) }
    val names = remember(dir, namesVersion, job == null) { Sessions.speakerNames(dir) }
    var confirmDelete by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf<String?>(null) } // "refine" | "diarize"
    var renaming by remember { mutableStateOf<Int?>(null) }
    val player = rememberPlayer(Sessions.audio(dir))
    val active = activeSegmentStart(segments, player)
    BackHandler(onBack = onBack)

    Column(Modifier.fillMaxSize().gridBackground()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = "Tagasi", tint = K.TextDim) }
            Text(
                Sessions.title(dir) ?: Sessions.displayFormat.format(Date(Sessions.startedAt(dir))),
                style = K.label.copy(color = K.Text, letterSpacing = 2.sp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = { confirmDelete = true }, enabled = job == null) {
                Icon(Icons.Default.Delete, contentDescription = "Kustuta", tint = K.TextDim)
            }
        }
        Divider()
        if (job != null) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp)) {
                Text(
                    jobLabel(job) + (if (job.progress >= 0f) " · ${(job.progress * 100).toInt()}%" else "…"),
                    style = K.label.copy(color = K.Accent)
                )
                Spacer(Modifier.height(6.dp))
                if (job.progress >= 0f) LinearProgressIndicator(progress = job.progress, color = K.Accent, trackColor = K.Line, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(color = K.Accent, trackColor = K.Line, modifier = Modifier.fillMaxWidth())
            }
            Divider()
        }
        val listState = rememberLazyListState()
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
            items(segments.size, key = { segments[it].startMs }) { i ->
                val seg = segments[i]
                val newSpeaker = seg.speaker >= 0 && (i == 0 || segments[i - 1].speaker != seg.speaker)
                SegmentRow(
                    seg, animate = false, active = seg.startMs == active,
                    onClick = { player.seek(seg.startMs, play = true) },
                    speakerLabel = if (newSpeaker) Sessions.speakerName(names, seg.speaker) else null,
                    onSpeakerClick = { renaming = seg.speaker }
                )
            }
        }
        // mängimise ajal hoia aktiivne lõik nähtaval
        LaunchedEffect(active) {
            val i = segments.indexOfFirst { it.startMs == active }
            if (player.playing && i >= 0 && listState.layoutInfo.visibleItemsInfo.none { it.index == i }) listState.animateScrollToItem(i)
        }
        Divider()
        Spacer(Modifier.height(12.dp))
        if (job?.phase != Job.DECODE) PlayerBar(player)
        Spacer(Modifier.height(10.dp))
        ActionsRow(
            onText = { Share.text(ctx, dir, segments) },
            onAudio = { Share.audio(ctx, dir) },
            onCopy = { Share.copy(ctx, dir, segments) },
        )
        if (job == null && st.job == null && !st.recording) {
            Spacer(Modifier.height(10.dp))
            Row(Modifier.align(Alignment.CenterHorizontally), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!Sessions.isRefined(dir)) ActionChip("TÄPSUSTA", accent = true) { ask = "refine" }
                ActionChip(if (segments.any { it.speaker >= 0 }) "KÕNELEJAD ↻" else "KÕNELEJAD", accent = true) { ask = "diarize" }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "kestus ${formatClock(Sessions.durationMs(dir))} · ${if (Sessions.lang(dir) == "en") "inglise" else "eesti"} keel · ${segments.size} lõiku",
            style = K.stamp, modifier = Modifier.align(Alignment.CenterHorizontally)
        )
        Spacer(Modifier.height(24.dp))
    }

    when (ask) {
        "refine" -> SpeakerChoiceDialog(
            title = "TÄPSUSTA",
            note = "Kogu heli kirjutatakse uuesti täis 30 s akende ja täpsema otsinguga (~0,5× heli pikkusest). Praegune tekst jääb varuks.",
            confirmLabel = "ALUSTA", allowOff = true,
            onDismiss = { ask = null },
            onConfirm = { n -> ask = null; FileJobService.refine(ctx, dir, n) }
        )
        "diarize" -> SpeakerChoiceDialog(
            title = "KÕNELEJAD",
            note = "Tekst jääb samaks, lisatakse ainult kõnelejate sildid. Kui tead täpset arvu, vali see – tulemus on täpsem.",
            confirmLabel = "ERISTA", allowOff = false,
            onDismiss = { ask = null },
            onConfirm = { n -> ask = null; FileJobService.diarize(ctx, dir, n) }
        )
    }
    renaming?.let { spk ->
        RenameSpeakerDialog(
            current = Sessions.speakerName(names, spk),
            onDismiss = { renaming = null },
            onSave = { name -> Sessions.setSpeakerName(dir, spk, name); renaming = null; namesVersion++ }
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = K.Surface,
            title = { Text("Kustuta salvestis?") },
            text = { Text("Heli ja tekst kustutatakse jäädavalt.", color = K.TextDim) },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { Sessions.delete(dir) }
                        if (AppState.state.value.sessionDir == dir) {
                            AppState.update { it.copy(sessionDir = null, segments = emptyList(), elapsedMs = 0) }
                        }
                        onBack()
                    }
                }) { Text("KUSTUTA", color = K.Rec) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("LOOBU", color = K.TextDim) } }
        )
    }
}

/** Kui mudelit pole: vali fail (nt Allalaadimistest) või lükka adb-ga. */
@Composable
fun ModelMissingScreen(onImported: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var progress by remember { mutableStateOf<Float?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            progress = 0f
            runCatching { ModelStore.import(ctx, uri) { p -> progress = p } }
                .onSuccess { progress = null; onImported() }
                .onFailure { progress = null; error = it.message }
        }
    }
    Column(Modifier.fillMaxSize().gridBackground()) {
        TopBar(recording = false)
        Divider()
        Column(
            Modifier.weight(1f).fillMaxWidth().padding(28.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("MUDEL PUUDUB", style = K.label.copy(color = K.Rec))
            Spacer(Modifier.height(14.dp))
            Text(
                "Vali kõnetuvastuse mudel (TalTech turbo-et q4_0, ~474 MB .bin). Seda on vaja ainult üks kord.",
                style = K.body.copy(fontSize = 15.sp, lineHeight = 22.sp, color = K.TextDim), textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(24.dp))
            val p = progress
            if (p != null) {
                LinearProgressIndicator(progress = p, color = K.Accent, trackColor = K.Line, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text("kopeerin… ${(p * 100).toInt()}%", style = K.stamp)
            } else {
                ActionChip("VALI MUDELIFAIL", accent = true) { picker.launch(arrayOf("*/*")) }
            }
            error?.let { Spacer(Modifier.height(12.dp)); Text(it, style = K.stamp.copy(color = K.Rec)) }
            Spacer(Modifier.height(28.dp))
            Text(
                "või arvutist:\nadb push mudel.bin ${ModelStore.dir(ctx).absolutePath.replace("/storage/emulated/0", "/sdcard")}/",
                style = K.stamp, textAlign = TextAlign.Center
            )
        }
    }
}
