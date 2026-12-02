# Kirjuta Offline (Android)

Eesti ja inglise kõne tekstiks **täiesti võrguühenduseta**, otse telefonis. TalTechi eesti keele Whisperi mudel
(whisper.cpp) jookseb telefoni protsessoril, internetti ei kasutata kunagi. Mõeldud olukordadeks, kus võrku pole
(nt laeval merel), ja intervjuudeks või koosolekuteks, mille heli ei tohi kuhugi pilve minna.

Maci versioon: [kirjuta-mac](https://github.com/jonzethan/kirjuta-mac). Salvestiste vorming on mõlemas sama.

## Mida see teeb

- **Salvesta**: koosolek, intervjuu või kõne. Tekst ilmub lause haaval ja salvestamine töötab ka lukus ekraaniga.
- **Helifail**: impordi WAV, MP3, M4A vms ja see kirjutatakse taustal üles.
- **TÄPSUSTA**: kogu salvestis kirjutatakse kõnelõikude kaupa täpsemalt üle. **TÄPSUSTA KÕIK** paneb kõik
  täpsustamata salvestised järjekorda. **AUTO-TÄPSUSTUS** teeb seda pärast igat salvestist ise.
  Salvestamine või dikteerimine katkestab töö ja see jätkub hiljem.
- **Kõnelejad**: eristatakse hääle järgi, automaatselt või etteantud arvuga (1–5). Kõnelejaid saab nimetada ja
  nimed lähevad eksporti kaasa.
- **Keel**: AUTO (eesti/inglise tuvastatakse lõigu kaupa), EST või ENG.
- **Dikteeri ükskõik millisesse äppi**: vajuta helitugevus **↑ ja ↓ korraga** ja räägi, tekst läheb aktiivsesse
  tekstilahtrisse. Eraldi öeldud **„saada“** / „send it“ vajutab saatmisnuppu, **„lõpeta“** / „stop dictation“ lõpetab.
  Arvsõnad muutuvad numbriteks. Kaamera ava ümber vilkuv rõngas näitab, et dikteerimine käib.
- **Otsing** kõigist salvestistest (suur- ja täpitähti arvestamata), vasted on tekstis esile tõstetud.
- **Mängija**: lõigu puudutus hüppab sinna, kiirus 0,5× kuni 2×.
- **Eksport**: tekst (ajatemplitega või ilma), Markdown, subtiitrid SRT / WebVTT, heli WAV-ina, kopeeri.

## Nõuded

- **Snapdragon 8 Gen 2 või uuem** (ARMv8.2 + i8mm), nt Xiaomi 13. Vanematel telefonidel äpp ei käivitu.
  Arendatud ja testitud Xiaomi 13 (HyperOS) peal.
- Android 10+ ja umbes 1 GB vaba ruumi (mudel ~474 MB).

## Paigaldamine

1. [Releases](../../releases) lehelt lae telefoni **`Kirjuta-….apk`** ja **`taltech-et-turbo-q4_0.bin`** (474 MB, mudel).
2. Ava APK ja luba paigaldamine („Tundmatud allikad“ / „Install unknown apps“).
3. Ava Kirjuta → **VALI MUDELIFAIL** → vali allalaaditud `taltech-et-turbo-q4_0.bin` (kopeeritakse äpi sisse, seda
   tehakse ainult üks kord; pärast võib allalaaditud faili kustutada).
4. Luba mikrofon ja teavitused.
5. Dikteerimiseks: **Seaded → Hõlbustus → Kirjuta → sees**. Seaded on avaekraanil nupu **DIKTEERI** all.

Arvutist: `adb install -r Kirjuta-….apk` ja
`adb push taltech-et-turbo-q4_0.bin /sdcard/Android/data/ee.kirjuta.offline/files/models/`.

### Mudel

TalTech [whisper-large-v3-turbo-et-verbatim](https://huggingface.co/TalTechNLP/whisper-large-v3-turbo-et-verbatim-2604),
GGML-vormingus ja q4_0-ks kvantiseeritud (telefonis ~3× kiirem kui q5_0, kvaliteet sama). Valmis fail on
[Releases](../../releases) lehel; ise saab selle teha whisper.cpp tööriistaga:

```sh
whisper-quantize ggml-model.bin taltech-et-turbo-q4_0.bin q4_0
```

Kõnelejate eristamise mudelid (pyannote segmentation 3.0, WeSpeaker ResNet34) on APK sees.

## Ehitamine

```sh
git clone --recursive https://github.com/jonzethan/kirjuta-android && cd kirjuta-android
./scripts/fetch-deps.sh     # whisper.cpp (482279b) + paik, sherpa-onnx 2.0.1 AAR, kõnelejate mudelid
./gradlew assembleRelease
```

Vaja: JDK 17, Android SDK, NDK 25.2.9519653, CMake 3.22.1.
Tehnilised otsused, mõõtmised ja HyperOS-i eripärad on failis [docs/ARENDUS.md](docs/ARENDUS.md).

## Kui dikteerimine (↑+↓) ei tööta

HyperOS / MIUI peal:
- Hõlbustuse **otsetee** ei tohi olla Kirjutale seatud, sest muidu võtab Android ↑+↓ endale. Kirjuta püüab seda ise
  parandada, kui talle on antud `adb shell pm grant ee.kirjuta.offline android.permission.WRITE_SECURE_SETTINGS`.
- **Seaded → Rakendused → Kirjuta → Automaatne käivitus: SEES** ja aku piirangud välja. Muidu ei käivita süsteem
  teenust pärast taustal sulgemist uuesti.
- Pärast äpi uuendust lülita vajadusel hõlbustusteenus korra välja ja uuesti sisse.

Logi: `/sdcard/Android/data/ee.kirjuta.offline/files/kirjuta.log`.

## Litsentsid

Keelemudel: [TalTechNLP](https://huggingface.co/TalTechNLP) (vt mudeli lehte). Kõnetuvastus:
[whisper.cpp](https://github.com/ggml-org/whisper.cpp) (MIT). Kõnelejad: [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)
(Apache-2.0), pyannote segmentation 3.0 (MIT), WeSpeaker.
