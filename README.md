# Kirjuta Offline – projekti seis (3.11.2026)

Võrguühenduseta eestikeelne (ja inglise) kõnetuvastuse äpp Xiaomi 13 jaoks. TalTechi Whisper töötab otse telefonis.
Teostatavuskatse tulemused: `TULEMUSED.md`.

## Kaustad
| Kaust | Sisu |
|---|---|
| `kirjuta-app/` | **Päris äpp** (Kotlin + Compose + JNI). Git-repo (ainult kohalik, ilma push'ita). |
| `whisper.cpp/` | whisper.cpp kloon (commit `482279b`). Äpp ehitab selle lähtekoodi otse (`../whisper.cpp`). Näidisäpi muudatused katse jaoks on siin commitimata. |
| `models/` | TalTech turbo-et: f16, q8_0, q5_0, **q4_0 (kasutusel)** – ei ole git'is. |
| `third_party/` | sherpa-onnx AAR + kõnelejate mudelid (allalaetud). |
| `audio/` | Testsalvestised. |

## Ehitamine ja paigaldus
```sh
cd ~/whisper-android/kirjuta-app
./scripts/fetch-deps.sh            # ainult värskes kloonis: sherpa-onnx AAR + diar mudelid
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
./gradlew assembleRelease
~/Library/Android/sdk/platform-tools/adb install -r app/build/outputs/apk/release/app-release.apk
# mudel (üks kord, pärast äpi esimest käivitust):
adb push ~/whisper-android/models/taltech-et-turbo-q4_0.bin /sdcard/Android/data/ee.kirjuta.offline/files/models/
```
Tööriistad: JDK 17 (Homebrew `openjdk@17`), Android SDK, NDK 25.2.9519653, CMake 3.22.1, Gradle 8.2 / AGP 8.1.1.
Xiaomi: uue paketi esmapaigaldus vajab telefonis kinnitust („Install via USB“); uuendused lähevad adb-ga läbi.

## Funktsioonid (valmis)
- Salvestamine esiplaaniteenusena (töötab lukus ekraaniga), tekst ilmub lause haaval, heli salvestatakse WAV-ina.
- EST | ENG keelevalik (sama mudel).
- Avaekraan: salvestised päevade kaupa; libista vasakule = kustuta (VÕTA TAGASI 5 s), paremale = kinnita üles.
- Salvestis: helimängija, lõigu puudutus = hüppa sinna, eksport TEKST / HELI / KOPEERI.
- **+ HELIFAIL**: WAV/MP3/M4A jne import ja transkribeerimine taustal.
- **TÄPSUSTA**: kogu heli uuesti täis 30 s akende + beam 2 (intervjuude jaoks).
- **KÕNELEJAD**: sherpa-onnx (pyannote + wespeaker), automaatne või 2–5, värvilised sildid, ümbernimetamine, eksport nimedega.
- Logifail telefonis: `/sdcard/Android/data/ee.kirjuta.offline/files/kirjuta.log`.

## Olulised tehnilised otsused
- q4_0 + `GGML_CPU_ARM_ARCH=armv8.2-a+fp16+dotprod+i8mm`, 6 lõime → ~3× kiirem kui q5_0. Töötab ainult SD 8 Gen 2+ telefonidel.
- Reaalajas: energiapõhine VAD (paus 0,42 s, tükk max 12 s), `audio_ctx` tüki pikkuse järgi (min 640), greedy,
  **ajatemplid sees** (ilma nendeta hakkab mudel kordama), temperatuuri-kordused väljas, TextCleaner koristab kordused ja vaikuse-„Aitäh“.
- Mahajäämisel liidetakse järjekorras tükid (kuni 28 s).
- Kõnelejad: auto lävi 0,8 (valitud ühe 2 kõnelejaga salvestise põhjal); `processWithCallback` jookseb kokku → kasutusel `process()`.
- Diariseerimine hoiab kogu heli mälus → piir 90 min.

## Mõõdetud kiirused (Xiaomi 13)
- Reaalajas lühike tükk (~5 s): ~4,5 s töötlust.
- TÄPSUSTA enne viimast parandust: 100 s → 83 s (beam 4, ebaühtlased tükid). Pärast (võrdsed tükid, beam 2): mõõtmata, oodatav ~50–60 s.
- Kõnelejad: 100 s → 5–6 s.

## Järgmised ideed / lahtised asjad
- Mõõta uus TÄPSUSTA kiirus; proovida + HELIFAIL `kirjuta-test.mp3`-ga (telefonis Download kaustas).
- Masinaruumi müra: energiapõhine VAD võib pause mitte leida → kaaluda Silero VAD-i.
- Kõnelejate täpsus keset lauset vahetumisel (sõnataseme ajatemplid).
- Telefonis on veel testkaust `/data/local/tmp/w` (~1,9 GB): `adb shell rm -rf /data/local/tmp/w`.
- Vana katseäpp `com.whispercppdemo` on telefonis – võib eemaldada: `adb uninstall com.whispercppdemo`.

## Vestluse jätkamine
Claude Code salvestab vestluse ise. Jätkamiseks: `cd ~/whisper-android && claude --continue` (või `claude --resume` ja vali see sessioon).
