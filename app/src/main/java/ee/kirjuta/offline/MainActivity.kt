package ee.kirjuta.offline

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import ee.kirjuta.offline.data.AppState
import ee.kirjuta.offline.data.ModelStore
import ee.kirjuta.offline.engine.Engine
import ee.kirjuta.offline.ui.K
import ee.kirjuta.offline.ui.KirjutaTheme
import ee.kirjuta.offline.ui.HomeScreen
import ee.kirjuta.offline.ui.LiveScreen
import ee.kirjuta.offline.ui.ModelMissingScreen
import ee.kirjuta.offline.ui.SessionDetailScreen
import androidx.compose.ui.graphics.toArgb
import java.io.File

class MainActivity : ComponentActivity() {
    companion object {
        /** Kas äpi aken on ees (siis mudelit mälust ei vabastata). */
        @Volatile var visible = false
    }

    override fun onStart() {
        super.onStart(); visible = true
        RefineQueue.startNext(applicationContext) // taustalt alustamata jäänud järjekorra töö
    }
    override fun onStop() { super.onStop(); visible = false }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        intent?.getStringExtra("dict_test")?.let { ee.kirjuta.offline.dictation.Dictation.start(this, File(it)) }
    }

    /** Tühjenda eelmise salvestise tekst kohe, et uus ekraan oleks puhas. */
    private fun startRecording() {
        AppState.update { it.copy(recording = true, finishing = false, segments = emptyList(), elapsedMs = 0, sessionDir = null, error = null) }
        RecordingService.start(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ee.kirjuta.offline.data.AppLog.init(applicationContext)
        // eelmisel korral kustutatud salvestised lõplikult minema (kui praegu midagi ei tööta)
        if (savedInstanceState == null && AppState.state.value.job == null) {
            Thread { ee.kirjuta.offline.data.Sessions.emptyTrash(applicationContext) }.start()
        }
        // test: adb shell am start -n ee.kirjuta.offline/.MainActivity --es dict_test /sdcard/.../fail.wav
        intent?.getStringExtra("dict_test")?.let { ee.kirjuta.offline.dictation.Dictation.start(this, File(it)) }
        window.statusBarColor = K.Bg.toArgb()
        window.navigationBarColor = K.Bg.toArgb()

        setContent {
            KirjutaTheme {
                val s by AppState.state.collectAsState()
                var modelCheck by remember { mutableIntStateOf(0) }
                var query by remember { mutableStateOf("") }
                // "home" | "live" | File (vana salvestis). Salvestamise ajal avaneb kohe "live".
                var screen by remember { mutableStateOf<Any>(if (AppState.state.value.recording) "live" else "home") }

                LaunchedEffect(modelCheck) {
                    val m = ModelStore.find(this@MainActivity)
                    AppState.update { it.copy(modelFile = m) }
                    if (m != null && Engine.modelName != m.name) {
                        AppState.update { it.copy(modelLoading = true) }
                        val ok = Engine.ensureLoaded(m)
                        AppState.update { it.copy(modelLoading = false, modelError = if (ok) null else "Mudelit ei saanud laadida") }
                    }
                }

                val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
                    if (res[Manifest.permission.RECORD_AUDIO] == true) {
                        startRecording(); screen = "live"
                    }
                    else Toast.makeText(this, "Mikrofoni luba on vajalik", Toast.LENGTH_LONG).show()
                }

                val toggle = {
                    if (AppState.state.value.recording) {
                        RecordingService.stop(this)
                    } else {
                        val perms = buildList {
                            add(Manifest.permission.RECORD_AUDIO)
                            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        val missing = perms.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
                        if (missing.isEmpty()) {
                            startRecording(); screen = "live"
                        } else permLauncher.launch(missing.toTypedArray())
                    }
                }

                when {
                    s.modelFile == null && !s.recording -> ModelMissingScreen(onImported = { modelCheck++ })
                    screen == "live" -> LiveScreen(onStop = toggle, onBack = { screen = "home" }, onOpen = { screen = it })
                    screen is File -> SessionDetailScreen(screen as File, onBack = { screen = "home" }, query = query)
                    screen == "dict" -> ee.kirjuta.offline.ui.DictationScreen(onBack = { screen = "home" })
                    else -> HomeScreen(onRecord = toggle, onOpen = { screen = it }, onOpenLive = { screen = "live" }, onDictation = { screen = "dict" },
                        query = query, onQuery = { query = it })
                }
            }
        }
    }
}
