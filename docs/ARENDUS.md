# Kirjuta Offline – arendusmärkmed

Võrguühenduseta eestikeelne (ja inglise) kõnetuvastuse äpp Xiaomi 13 jaoks. TalTechi Whisper töötab otse telefonis.
Kasutaja jaoks vt [README](../README.md). Siin on ehitamine, tehnilised otsused ja mõõtmised.

## Ehitamine ja paigaldus
```sh
./scripts/fetch-deps.sh            # värskes kloonis: whisper.cpp alammoodul + paik, sherpa-onnx AAR, diar mudelid
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
./gradlew assembleRelease
~/Library/Android/sdk/platform-tools/adb install -r app/build/outputs/apk/release/app-release.apk
# mudel (üks kord, pärast äpi esimest käivitust):
adb push taltech-et-turbo-q4_0.bin /sdcard/Android/data/ee.kirjuta.offline/files/models/
```
Tööriistad: JDK 17 (Homebrew `openjdk@17`), Android SDK, NDK 25.2.9519653, CMake 3.22.1, Gradle 8.2 / AGP 8.1.1.
Xiaomi: uue paketi esmapaigaldus vajab telefonis kinnitust („Install via USB“); uuendused lähevad adb-ga läbi.

## Funktsioonid (valmis)
- Salvestamine esiplaaniteenusena (töötab lukus ekraaniga), tekst ilmub lause haaval, heli salvestatakse WAV-ina.
- EST | ENG keelevalik (sama mudel).
- Avaekraan: salvestised päevade kaupa; libista vasakule = kustuta (VÕTA TAGASI 5 s), paremale = kinnita üles.
- Salvestis: helimängija, lõigu puudutus = hüppa sinna, eksport TEKST / HELI / KOPEERI.
- **+ HELIFAIL**: WAV/MP3/M4A jne import ja transkribeerimine taustal.
- **TÄPSUSTA** (Maci port, 12/2026): kõnelõigud (VAD, lävi 40) rühmitatakse ≤ 20 s akendeks, üks kodeerija käivitus
  akna kohta, greedy + temperature 0.2, no_speech_thold 2, tokenite eelarve; hõreda tulemuse korral lõigud ükshaaval.
  Katkestatav (salvestamine/dikteerimine) → reaalaja-tekst taastatakse ja töö läheb järjekorda tagasi.
- **TÄPSUSTA KÕIK** järjekord (töötab ühe esiplaaniteenuse sees), AUTO-TÄPSUSTUS lüliti (vaikimisi väljas).
- **AUTO keel**: `nativeDetect` (eraldi whisperi olek, audio_ctx 300 = 6 s), `LangTracker` (en/(et+en) > 0,6 / < 0,4).
  Reaalajas jäetakse tuvastus vahele, kui järjekorras on > 3 s heli.
- **Otsing**, **taasesituse kiirus**, **eksport** TXT / MD / SRT / VTT.
- **KÕNELEJAD**: sherpa-onnx (pyannote + wespeaker). Automaatne: pöörded → lause kaupa kattumine → hääle sõrmejälje
  k-keskmised; < 8 % rühmad liidetakse. Täpne arv: lausete keskmise sidemega rühmitus (≥ 1,5 s laused), siis k-keskmised.
  „1“ = kõik üks kõneleja. Värvilised sildid, ümbernimetamine, eksport nimedega.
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
- TÄPSUSTA (vana 30 s akende + beam 2 meetod, 5.11): 48 min heli → 38 min. Uus kõnelõikude meetod: mõõtmata.
- Kõnelejad: 100 s → 5–6 s.

## Järgmised ideed / lahtised asjad
- Masinaruumi müra: energiapõhine VAD võib pause mitte leida → kaaluda Silero VAD-i.
- Kõnelejate täpsus keset lauset vahetumisel (sõnataseme ajatemplid).
