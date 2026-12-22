<div align="center">

<img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" alt="WisprBoard" width="140" />

# WisprBoard

### An open-source keyboard with AI superpowers, built for people who care about privacy.

An open-source Android keyboard with **AI Voice-to-Text** and **AI Text Fix**. Bring your own [OpenRouter](https://openrouter.ai/) or [PayPerQ](https://ppq.ai/) key; OpenRouter users can keep **zero data retention on by default**.

[<img src="https://user-images.githubusercontent.com/663460/26973090-f8fdc986-4d14-11e7-995a-e7c5e79ed925.png" alt="Get APK from GitHub" height="64">](https://github.com/Turtlecute33/WisprBoard/releases/latest)

</div>

<br>

## Why I built this

I tried Wispr Flow, the trendy dictation app everyone talks about. The Android version is rough: slow, account-locked, and with a very clunky and low-quality user experience. I wanted the same idea (talk, get clean text) but with a better UX and more customization.

So I forked [HeliBoard](https://github.com/Helium314/HeliBoard) and added two AI buttons. You choose OpenRouter or PayPerQ, paste your own API key, and pick the speech or text model you want. WisprBoard asks OpenRouter for zero-data-retention endpoints by default, so nothing about you is logged or trained on when that route is available. I also polished and optimized other minor flaws and bugs of the HeliBoard codebase, offering a smoother experience and more secure and private backup and restore handling.

No subscription. No account. No telemetry. Just a keyboard.

<br>

## Voice-to-Text

**For when you'd rather talk than type, but still want to send text.**

You're walking down the street. You're somewhere a voice note would be rude or out of place. Long-press Return, tap the mic, speak. Your words land in the chat as polished text. The recipient gets a normal message. You didn't thumb-type a paragraph.

- Pick OpenRouter chat audio models or PayPerQ speech models such as Nova
- Add a custom prompt or vocabulary so it nails names and jargon
- The local recording is deleted the moment it's sent

<br>

## AI Text Fix

**For when you're writing in a language that isn't yours, or just typed too fast.**

You're chatting in English, Italian, German, whatever isn't your strongest. You hammered out a rough draft. Select it, long-press Return, hit Fix. It comes back as a clean, well-formatted message in the same language. Typos gone. Grammar tidy. Tone intact.

- Works in every language your model supports
- Good for typos, clumsy phrasing, or shifting tone (formal ↔ casual)
- No selection? The first Fix selects the full text of the field, and the second Fix sends it. Nothing goes out before you see the selection
- Review the message and decide if you want to replace the original one. Tap the proposal to read the full text

<br>

## Offline speech recognition

Prefer that your voice never leaves the phone? *WisprBoard Settings → AI → Speech engine* has two offline engines. With each of them, dictation needs no API key, no connection and no request, and auto-polish is skipped, because that would send the transcript to an LLM.

**Parakeet v3** runs in the keyboard. It is the open model [Parakeet TDT 0.6B v3](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3) from NVIDIA (int8, CC BY 4.0) with the [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) runtime. It knows 25 European languages, finds the language itself, and writes punctuation and capital letters.

- The model is not in the APK. Select the engine, then tap **Download** (672 MB in 5 files, one time, from huggingface.co). You can pause and continue the download, and you can delete the model later.
- WisprBoard compares each file with a SHA-256 that is in the app. A file that is not the published file is deleted and never opened.
- Needs a 64-bit ARM phone with 6 GB of memory or more. The loaded model uses about 1.2 GB of memory (estimate, measured on an emulator). WisprBoard loads it when a recording starts and releases it 2 minutes after the last dictation.
- A clip of 4 to 8 seconds became text in less than 0.5 seconds on an Apple Silicon emulator (estimate). A phone is slower.
- Parakeet also works in incognito mode and in fields where the app asks the keyboard not to learn (for example Molly), because the audio stays in the keyboard. The other two engines do not. Password fields are blocked for each engine.
- **Parakeet dictionary**: a list of your names, brands and technical words, written as they must show. The recognizer prefers these words, and then the keyboard writes them with your spelling: words that are the entry when you ignore case, spaces and hyphens ("BTC Pay" becomes "BTCPay"), and a name that is almost the entry ("Whisperboard" becomes "WisprBoard"). A common word in lower case does not change. All of this is on the phone. With a dictionary the transcription is about 1.5 to 2.5 times slower (estimate from the emulator).

**Android recognition** uses the speech service of the phone, for example the one from Google. Accuracy is below a cloud model. It needs Android 12 or newer and the offline language pack for the language you dictate in. On Android 13 or newer, dictation continues across pauses until you tap Stop or the maximum length is reached, if your recogniser supports it. On Android 12, it stops at the first pause. If your device has no offline recogniser, the engine cannot be selected, and WisprBoard shows you how to install one.

WisprBoard does not select an engine for you: a new user sees the three engines with the same facts for each one, and selects. Text Fix is unaffected either way.

<br>

## Zero Data Retention

OpenRouter is the default provider, and WisprBoard asks OpenRouter for **zero-data-retention endpoints by default**. When your model offers a [ZDR route](https://openrouter.ai/docs/use-cases/zero-data-retention), your audio and text aren't logged, stored, or used for training. If a model doesn't offer one, WisprBoard tells you on each request and sends it only to providers that do not collect your data. If the model has no such provider, the request fails. You can turn the setting off if you'd rather.

PayPerQ support uses PayPerQ's own API endpoints and policies. Your provider API keys are encrypted with the Android Keystore, excluded from cloud backups, and never written to logs. AI is opt-in: both features stay off until you paste a key in.

<br>

## WisprBoard vs HeliBoard

|                                         | HeliBoard | WisprBoard |
| --------------------------------------- | :-------: | :--------: |
| HeliBoard features up to 2 April 2026   |     ✅     |     ✅      |
| Load an external glide-typing library   |     ✅     |     —      |
| Installs alongside HeliBoard            |     —     |     ✅      |
| Voice-to-text via OpenRouter or PayPerQ |     —     |     ✅      |
| Offline on-device voice-to-text         |     —     |     ✅      |
| Offline voice-to-text with the Parakeet v3 model (25 European languages) |     —     |     ✅      |
| Text Fix (rewrite selected text)        |     —     |     ✅      |
| Zero Data Retention requested by default where supported |     —     |     ✅      |
| API key encrypted on-device             |     —     |     ✅      |
| Multilingual typing as the first entry of the language list |     —     |     ✅      |
| Settings with 7 entries, and the options that few users need under "More options" |     —     |     ✅      |
| Emoji suggestions and emoji search with no download (English, Italian) |     —     |     ✅      |

WisprBoard is based on HeliBoard commit `b742d69e` (2 April 2026). HeliBoard changes after that commit are not in WisprBoard.

Release builds of WisprBoard do not load an external glide-typing library. This is a security choice: the keyboard does not run native code from a file that you supply. Thus, on most devices, release builds have no glide typing.

If you don't want AI features, stay on HeliBoard. It's wonderful as-is.

<br>

## Privacy footnote

WisprBoard has no backend, no analytics, no tracking. Once your audio or selected text reaches OpenRouter, PayPerQ, or the underlying model provider, their policies apply. Read [OpenRouter's policy](https://openrouter.ai/privacy) and [PayPerQ's terms](https://ppq.ai/terms) before pointing this at anything sensitive.

Requests to OpenRouter include three [app attribution](https://openrouter.ai/docs/app-attribution) headers: the app name, the URL of this repository and the category `writing-assistant`. These headers contain no user data. OpenRouter uses them to show the total use of all WisprBoard users in its public app rankings. Requests to PayPerQ do not include these headers.

The keyboard connects to these hosts only: `openrouter.ai` or `api.ppq.ai` for the AI features that you turn on, and `huggingface.co` with its file servers (`*.hf.co`) when you tap **Download** for the Parakeet model. The download request contains no user data and no phone model.

*WisprBoard Settings → Backup & about → Support* has links to donate and to the developer on X and Nostr. They open in your browser. The app itself does not connect to these hosts.

A small donation card shows when you open WisprBoard Settings from the launcher: first 7 days after the install, then at most once each 3 months. It never shows in the keyboard, sends no notification and makes no request.


<br>

## Get started

1. **Download** the APK from [Releases](https://github.com/Turtlecute33/WisprBoard/releases/latest).
2. **Enable** WisprBoard in *Settings → System → Keyboards*.
3. **Pick a speech engine** in *WisprBoard Settings → AI*. Parakeet v3 needs one model download, Android recognition needs the speech service of the phone, and Cloud AI needs an OpenRouter or PayPerQ API key. The screen shows the next step for the engine that you select.
4. **Long-press Return**, tap the mic, start talking.

WisprBoard installs side-by-side with HeliBoard, so you can keep both.

<br>

## Build from source

```bash
git clone https://github.com/Turtlecute33/WisprBoard.git
cd WisprBoard
./gradlew assembleDebug
```

Needs JDK 21, Android SDK 35, NDK `28.0.13004108`. APK lands in `app/build/outputs/apk/debug/`.

<details>
<summary>Dependency verification</summary>

Gradle checks each dependency and plugin against the sha256 values in `gradle/verification-metadata.xml`, and the wrapper checks the Gradle download against `distributionSha256Sum`. `google()` serves only the `com.android`, `com.google` and `androidx` groups. After each dependency or plugin change, make the file again from an empty Gradle home, one command for each variant:

```bash
export GRADLE_USER_HOME=$(mktemp -d)
./gradlew --write-verification-metadata sha256 help :app:testDebugNoMinifyUnitTest :app:assembleDebugNoMinify
./gradlew --write-verification-metadata sha256 :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
./gradlew --write-verification-metadata sha256 :app:assembleRelease -PunsignedRelease=true
JAVA_HOME=<JDK 21> ./gradlew --write-verification-metadata sha256 :tools:make-emoji-keys:jar
```

The sherpa-onnx runtime is not on Maven Central. Gradle gets the AAR from the GitHub release of `k2-fsa/sherpa-onnx`, and the sha256 in the file is the asset digest that GitHub shows for that release. For a new version, compare the two values before you change the file.

Gradle records only the `aapt2` jar of the host OS, and CI runs on Linux. For a new `aapt2` version, download the `linux`, `osx` and `windows` jars from Google Maven, compare each sha1 with the published `.sha1` file, and add each sha256 to the `aapt2` component.

</details>

<br>

## Open source, top to bottom

WisprBoard stands on the shoulders of giants:

- [**HeliBoard**](https://github.com/Helium314/HeliBoard), the keyboard this fork is built on.
- [**OpenBoard**](https://github.com/openboard-team/openboard) and [**AOSP LatinIME**](https://android.googlesource.com/platform/packages/inputmethods/LatinIME/), the foundation of both.

<br>

## License

[GPL v3](/LICENSE). AOSP-derived portions are also available under [Apache 2.0](LICENSE-Apache-2.0).

Bundled dictionaries come from [Helium314/aosp-dictionaries](https://codeberg.org/Helium314/aosp-dictionaries); the expanded Italian word list is built from sources licensed under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). The English (US) dictionary is the AOSP one: in the typing benchmark it corrects better and predicts the next word about two times as frequently as the expanded English list.

The Parakeet engine uses [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) ([Apache 2.0](https://www.apache.org/licenses/LICENSE-2.0)) with [ONNX Runtime](https://github.com/microsoft/onnxruntime) (MIT) linked in. The APK has this runtime for 64-bit ARM only. The model is not in the APK: the user downloads the [sherpa-onnx conversion](https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8) of Parakeet TDT 0.6B v3 by NVIDIA ([CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)).

The APK has emoji dictionaries for English and Italian from the same repository (`emoji_cldr_signal_dictionaries`). Their sources are the Unicode CLDR annotations ([Unicode License V3](https://www.unicode.org/license.txt)) and the emoji search data of Signal ([AGPL-3.0](https://www.gnu.org/licenses/agpl-3.0.html)). Section 13 of GPL v3 and of AGPL v3 permits this combination. The word lists are in that repository.

<div align="center">
<br>
<sub>Code changes are AI-assisted but human-reviewed and tested before release; product and architecture decisions are mine. Even with Zero Data Retention, always minimize sensitive data disclosure to 3rd parties.</sub>
</div>
