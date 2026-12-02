package ee.kirjuta.offline.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ee.kirjuta.offline.data.Settings

/** Kõnelejate arvu valik enne TÄPSUSTA / faili importi / KÕNELEJAD. */
@Composable
fun SpeakerChoiceDialog(
    title: String,
    note: String,
    confirmLabel: String,
    allowOff: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
    /** „1“ = kõik üks kõneleja (KÕNELEJAD uuesti jagamisel). */
    allowOne: Boolean = false,
) {
    val ctx = LocalContext.current
    val initial = Settings.speakers(ctx).let { if (!allowOff && it == 0) -1 else it }
    var choice by remember { mutableIntStateOf(initial) }
    val options = buildList {
        if (allowOff) add(0 to "EI ERISTA")
        add(-1 to "AUTOMAATNE")
        if (allowOne) add(1 to "1")
        (2..5).forEach { add(it to "$it") }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = K.Surface,
        title = { Text(title, style = K.label.copy(color = K.Text, fontSize = 13.sp, letterSpacing = 3.sp)) },
        text = {
            Column {
                Text("KÕNELEJAID", style = K.label.copy(fontSize = 10.sp))
                Spacer(Modifier.height(10.dp))
                options.chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 8.dp)) {
                        row.forEach { (value, label) ->
                            val sel = value == choice
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (sel) K.Accent.copy(alpha = 0.14f) else K.Bg)
                                    .border(1.dp, if (sel) K.Accent.copy(alpha = 0.6f) else K.Line, RoundedCornerShape(10.dp))
                                    .clickable { choice = value }
                                    .padding(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Text(label, style = K.label.copy(color = if (sel) K.Accent else K.Text, letterSpacing = 1.sp))
                            }
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(note, style = K.body.copy(fontSize = 13.sp, lineHeight = 18.sp, color = K.TextDim))
            }
        },
        confirmButton = {
            TextButton(onClick = { if (choice != 1) Settings.setSpeakers(ctx, choice); onConfirm(choice) }) {
                Text(confirmLabel, color = K.Accent)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("LOOBU", color = K.TextDim) } }
    )
}

@Composable
fun RenameSpeakerDialog(current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = K.Surface,
        title = { Text("NIMETA KÕNELEJA", style = K.label.copy(color = K.Text, fontSize = 13.sp, letterSpacing = 3.sp)) },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { text = it.take(40) }, singleLine = true,
                textStyle = K.body,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = K.Bg, unfocusedContainerColor = K.Bg,
                    focusedBorderColor = K.Accent, unfocusedBorderColor = K.Line, cursorColor = K.Accent,
                )
            )
        },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text("SALVESTA", color = K.Accent) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("LOOBU", color = K.TextDim) } }
    )
}

/** Ekspordi: vorming → jagamine. */
@Composable
fun ExportDialog(onDismiss: () -> Unit, onPick: (ee.kirjuta.offline.data.Export.Format) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = K.Surface,
        title = { Text("EKSPORDI TEKST", style = K.label.copy(color = K.Text, fontSize = 13.sp, letterSpacing = 3.sp)) },
        text = {
            Column {
                ee.kirjuta.offline.data.Export.Format.values().forEach { f ->
                    Text(
                        f.label, style = K.body.copy(fontSize = 15.sp),
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { onPick(f) }
                            .padding(vertical = 12.dp, horizontal = 6.dp)
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("LOOBU", color = K.TextDim) } }
    )
}
