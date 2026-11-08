package ee.kirjuta.offline.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ee.kirjuta.offline.data.Settings
import ee.kirjuta.offline.dictation.Dictation
import ee.kirjuta.offline.dictation.KirjutaAccessibility
import kotlinx.coroutines.delay

/** Dikteerimise seaded + kuidas sisse lülitada. */
@Composable
fun DictationScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    var enabled by remember { mutableStateOf(KirjutaAccessibility.instance != null) }
    var shortcut by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            enabled = KirjutaAccessibility.instance != null
            shortcut = KirjutaAccessibility.isShortcutTarget(ctx)
            delay(1000)
        }
    }
    val d by Dictation.ui.collectAsState()

    var magic by remember { mutableStateOf(Settings.magicWords(ctx)) }
    var stop by remember { mutableStateOf(Settings.stopWords(ctx)) }
    var postSend by remember { mutableStateOf(Settings.dictPostSendSec(ctx).toString()) }
    var silence by remember { mutableStateOf(Settings.dictSilenceSec(ctx).toString()) }
    var maxMin by remember { mutableStateOf(Settings.dictMaxMin(ctx).toString()) }
    var keys by remember { mutableStateOf(Settings.dictVolumeKeys(ctx)) }
    var save by remember { mutableStateOf(Settings.saveDictations(ctx)) }
    var dlang by remember { mutableStateOf(Settings.dictLang(ctx)) }
    var digits by remember { mutableStateOf(Settings.dictDigits(ctx)) }
    var live by remember { mutableStateOf(Settings.dictLiveInField(ctx)) }
    var trial by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize().gridBackground().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = "Tagasi", tint = K.TextDim) }
            Text("DIKTEERIMINE", style = K.label.copy(color = K.Text, fontSize = 13.sp, letterSpacing = 3.sp))
        }
        Divider()
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(18.dp)) {
            Text(
                "Helitugevus üles + alla korraga → räägi ükskõik mis äpis. Tekst läheb lahtrisse, kus kursor on. " +
                    "Lause järel ütle eraldi „${Settings.list(magic).firstOrNull() ?: "saada"}“ → sõnum saadetakse. " +
                    "„${Settings.list(stop).firstOrNull() ?: "lõpeta"}“ või sama klahvikombinatsioon → lõpp.",
                style = K.body.copy(fontSize = 14.sp, lineHeight = 20.sp, color = K.TextDim)
            )
            Spacer(Modifier.height(16.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                RecLed(false, 5.dp)
                Spacer(Modifier.width(6.dp))
                Text(
                    if (enabled) "HÕLBUSTUSTEENUS SEES" else "HÕLBUSTUSTEENUS VÄLJAS",
                    style = K.label.copy(color = if (enabled) K.Accent else K.Rec)
                )
            }
            Spacer(Modifier.height(8.dp))
            if (shortcut) {
                Text(
                    "Androidi helitugevuse otsetee on sees – siis võtab süsteem ↑+↓ endale. HyperOS lülitab selle ise sisse, " +
                        "kui Kirjuta teenust seadetes lülitad. Eemaldamiseks ühenda arvutiga (vt PROJEKT.md).",
                    style = K.body.copy(fontSize = 13.sp, lineHeight = 19.sp, color = K.Rec)
                )
                Spacer(Modifier.height(8.dp))
            }
            if (!enabled) {
                Text(
                    "Seaded → Lisaseaded → Hõlbustus → Allalaaditud rakendused → „Kirjuta – dikteerimine“ → sisse.\n" +
                        "Xiaomi: lisaks rakenduse seadetes Autostart sisse ja Aku → Piiranguid pole, muidu lülitab telefon teenuse välja.",
                    style = K.body.copy(fontSize = 13.sp, lineHeight = 19.sp, color = K.TextDim)
                )
                Spacer(Modifier.height(8.dp))
            }
            Row {
                ActionChip("HÕLBUSTUSE SEADED", accent = !enabled) {
                    ctx.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                Spacer(Modifier.width(8.dp))
                ActionChip("ÄPI SEADED (AKU)") {
                    ctx.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }

            Spacer(Modifier.height(22.dp))
            Field("PROOVI SIIN (puuduta lahtrit, siis helitugevus ↑+↓)", trial, { trial = it }, singleLine = false)
            if (d.error != null) {
                Spacer(Modifier.height(4.dp))
                Text(d.error!!, style = K.body.copy(fontSize = 13.sp, color = K.Rec))
            }

            Spacer(Modifier.height(22.dp))
            Text("DIKTEERIMISE KEEL", style = K.label.copy(fontSize = 10.sp))
            Spacer(Modifier.height(8.dp))
            LangSwitch(dlang, enabled = !d.active) { dlang = it; Settings.setDictLang(ctx, it) }
            Spacer(Modifier.height(16.dp))
            SwitchRow("Arvud numbritena (Mäe tänav 2, 25 eurot)", digits) { digits = it; Settings.setDictDigits(ctx, it) }
            Spacer(Modifier.height(8.dp))
            SwitchRow("Jooksev tekst ka lahtrisse (muidu ainult indikaatoris)", live) { live = it; Settings.setDictLiveInField(ctx, it) }
            Spacer(Modifier.height(8.dp))
            SwitchRow("Helitugevus ↑+↓ alustab / lõpetab", keys) { keys = it; Settings.setDictVolumeKeys(ctx, it) }
            Text(
                "NB! Ära sea Kirjutat Androidi hõlbustuse otseteeks (Hõlbustus → Kirjuta → otsetee): siis püüab Android " +
                    "mõlemad helitugevuse klahvid ise kinni ja kiire ↑+↓ ei tööta.",
                style = K.body.copy(fontSize = 12.sp, lineHeight = 17.sp, color = K.TextFaint)
            )
            Spacer(Modifier.height(16.dp))
            Field("VÕLUSÕNAD (saadab, komaga eraldatud)", magic, { magic = it; Settings.setMagicWords(ctx, it) })
            Spacer(Modifier.height(12.dp))
            Field("LÕPUSÕNAD (lõpetab ilma saatmata)", stop, { stop = it; Settings.setStopWords(ctx, it) })
            Spacer(Modifier.height(12.dp))
            Row {
                Field("LÕPP PÄRAST SAATMIST, S", postSend, {
                    postSend = it.filter(Char::isDigit).take(3)
                    postSend.toIntOrNull()?.takeIf { v -> v >= 1 }?.let { v -> Settings.setDictPostSendSec(ctx, v) }
                }, number = true, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(12.dp))
                Field("LÕPP VAIKUSE KORRAL, S", silence, {
                    silence = it.filter(Char::isDigit).take(3)
                    silence.toIntOrNull()?.takeIf { v -> v >= 3 }?.let { v -> Settings.setDictSilenceSec(ctx, v) }
                }, number = true, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(12.dp))
            Field("PIKIM KESTUS, MIN (taustajutt ei hoia lõputult lahti)", maxMin, {
                maxMin = it.filter(Char::isDigit).take(3)
                maxMin.toIntOrNull()?.takeIf { v -> v >= 1 }?.let { v -> Settings.setDictMaxMin(ctx, v) }
            }, number = true)
            Text(
                "Dikteerimine lõpeb ka siis, kui ekraan kustub. Lõpetada saab ka: ↑+↓, „lõpeta“, rõnga puudutus või teavituse nupp „Lõpeta“.",
                style = K.body.copy(fontSize = 12.sp, lineHeight = 17.sp, color = K.TextFaint)
            )
            Spacer(Modifier.height(22.dp))
            RingSettings(enabled)
            Spacer(Modifier.height(16.dp))
            SwitchRow("Salvesta dikteerimised ka salvestiste nimekirja", save) { save = it; Settings.setSaveDictations(ctx, it) }
            Spacer(Modifier.height(16.dp))
            Text(
                "Salvestamise ajal dikteerida ei saa (ja vastupidi).",
                style = K.body.copy(fontSize = 12.sp, lineHeight = 17.sp, color = K.TextFaint)
            )
        }
    }
}

/** Rõnga asukoht ja suurus pikslite kaupa; iga muudatuse järel on rõngas 4 s nähtav. */
@Composable
private fun RingSettings(serviceOn: Boolean) {
    val ctx = LocalContext.current
    var dx by remember { mutableStateOf(Settings.ringDx(ctx)) }
    var dy by remember { mutableStateOf(Settings.ringDy(ctx)) }
    var size by remember { mutableStateOf(Settings.ringSize(ctx)) }
    var touched by remember { mutableStateOf(0) }
    LaunchedEffect(touched) {
        if (touched == 0) return@LaunchedEffect
        KirjutaAccessibility.previewRing(true)
        delay(4000)
        KirjutaAccessibility.previewRing(false)
    }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { KirjutaAccessibility.previewRing(false) } }
    fun save(nx: Int, ny: Int, ns: Int) {
        dx = nx.coerceIn(-200, 200); dy = ny.coerceIn(-200, 200); size = ns.coerceIn(-60, 100)
        Settings.setRing(ctx, dx, dy, size)
        touched++
    }

    Text("RÕNGAS ÜMBER KAAMERA", style = K.label.copy(fontSize = 10.sp))
    Spacer(Modifier.height(4.dp))
    Text(
        if (serviceOn) "Nupud liigutavad 1 piksli kaupa. Rõngas on pärast vajutust 4 s nähtav."
        else "Eelvaate jaoks peab hõlbustusteenus sees olema.",
        style = K.body.copy(fontSize = 12.sp, lineHeight = 17.sp, color = if (serviceOn) K.TextFaint else K.Rec)
    )
    Spacer(Modifier.height(8.dp))
    StepRow("PAREMALE", dx, { save(dx - 1, dy, size) }, { save(dx + 1, dy, size) }, "←", "→")
    Spacer(Modifier.height(6.dp))
    StepRow("ALLA", dy, { save(dx, dy - 1, size) }, { save(dx, dy + 1, size) }, "↑", "↓")
    Spacer(Modifier.height(6.dp))
    StepRow("SUURUS", size, { save(dx, dy, size - 1) }, { save(dx, dy, size + 1) }, "−", "+")
    Spacer(Modifier.height(8.dp))
    Row {
        ActionChip("NÄITA") { touched++ }
        Spacer(Modifier.width(8.dp))
        ActionChip("TAASTA VAIKIMISI") { save(0, 0, 0) }
    }
}

@Composable
private fun StepRow(label: String, value: Int, onMinus: () -> Unit, onPlus: () -> Unit, minus: String, plus: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = K.label.copy(color = K.Text), modifier = Modifier.weight(1f))
        ActionChip(minus, onClick = onMinus)
        Text(
            (if (value > 0) "+" else "") + "$value px",
            style = K.body.copy(fontSize = 15.sp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.width(76.dp)
        )
        ActionChip(plus, onClick = onPlus)
    }
}

@Composable
private fun SwitchRow(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = K.body.copy(fontSize = 15.sp), modifier = Modifier.weight(1f))
        Switch(
            checked = value, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = K.Accent, checkedThumbColor = K.Bg, uncheckedTrackColor = K.Line)
        )
    }
}

@Composable
private fun Field(
    label: String, value: String, onChange: (String) -> Unit,
    number: Boolean = false, singleLine: Boolean = true, modifier: Modifier = Modifier.fillMaxWidth(),
) {
    Column(modifier) {
        Text(label, style = K.label.copy(fontSize = 10.sp))
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = value, onValueChange = onChange, singleLine = singleLine,
            minLines = if (singleLine) 1 else 3,
            textStyle = K.body.copy(fontSize = 16.sp),
            keyboardOptions = if (number) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
            modifier = Modifier.fillMaxWidth().background(K.Bg),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = K.Bg, unfocusedContainerColor = K.Bg,
                focusedBorderColor = K.Accent, unfocusedBorderColor = K.Line, cursorColor = K.Accent,
            )
        )
    }
}
