# Changelog

This file records the changes in each release of Zirmeto for Android. The format follows [Keep a Changelog 1.1.0](https://keepachangelog.com/en/1.1.0/). The version numbers follow [Semantic Versioning 2.0.0](https://semver.org/spec/v2.0.0.html).

Up to 0.4.2, the app was called Cassini (Cassini talk from 0.4.0). The entries of these versions keep their package names and file names, and otherwise say Zirmeto.

We made the entries for 0.0.1-beta to 0.1.0 again from the release notes of these versions and from the git history.

## [Unreleased]

### Changed

- Transcripts with speakers are ready sooner on most phones. The app now recognizes words and finds speakers at the same time, instead of in turns.
- On most phones, the first words of an imported file or a saved recording appear sooner with Cohere Transcribe 2 Nano. The app no longer reads the whole recording before it starts to transcribe.
- Imported m4a files are read much faster on phones with Android 11 or later that use Google's AAC decoder.
- Imported MP3 files go to the decoder in larger parts on phones with Android 12 or later that use Google's MP3 decoder. This can make the import faster. We have not measured the time on a phone yet.
- On Android 11 and later, Zirmeto now reads many mono Ogg Opus voice messages directly. On Android 8 through 10 it keeps the previous reader for most messages to preserve word times and speaker labels. It still reads messages directly when Android would miscount their samples. Paused imports keep their progress and use the same decoder as before the update.
- On long recordings, Parakeet can spend less time joining sections with no words in common.
- The first new words in an open note can appear before the next progress update, including when you resume transcription.
- Saving a transcript for a long recording can finish a little sooner. Zirmeto now writes the audio in the note with fewer temporary allocations.
- When you transcribe with speakers, Zirmeto can spend less time saving your progress. Paused notes keep the same format.
- On Android 8 through 10, Zirmeto can read imported MP3 files in larger groups on phones that use Google's MP3 decoder.
- Parakeet can spend less time checking the size of long transcripts as new words arrive.
- If you have many recordings, a waiting transcription can start sooner when you open Zirmeto.

## [1.0.1] - 2026-12-28

Stable release, version code 91. The universal APK is `zirmeto-android-1.0.1.apk`; smaller packages end in `-arm64-v8a.apk` or `-x86_64.apk`. Requires Android 8.0 or later and a 64-bit device. Install over an earlier Zirmeto (`io.codemyriad.zirmeto`) build to keep your notes, saved voices, downloaded models and settings. Models download separately after consent. Native sources (`zirmeto-native-sources.tar`), notices and SHA-256 checksums accompany the APKs.

### Before you update

- Zirmeto uses the package name `io.codemyriad.zirmeto`. It installs separately beside the previous stable release, 0.4.2 (`io.codemyriad.cassini.talk`), and cannot inherit its recordings, notes, saved voices, downloaded models or settings. Uninstalling the previous app removes its data permanently. Before you uninstall Cassini talk 0.4.2, export each note you want to keep as a `.opus` document, open it in Zirmeto and verify that it imported cleanly. Download optional models again in Zirmeto. Earlier `io.codemyriad.zirmeto` builds update in place and keep their data.

### Added

- **Zirmeto identity and design:** The app is now **Zirmeto** (`io.codemyriad.zirmeto`), with updated branding, cool palette, native Roboto typography, six stable speaker colours and consistent status badges in light and dark mode.
- **Cohere Transcribe 2 Nano default and two-model setup:** Cohere Transcribe 2 Nano is now the default speech model across 14 languages alongside Parakeet Ultra, streamlining Settings › Transcription to a two-model setup.
- **Automatic titles:** An optional on-phone model download automatically titles new meetings after transcription. Titles you edit are kept, and optional models can be removed at any time.

### Changed

- **Galaxy OpenCL acceleration:** Supported Galaxy phones accelerate speech encoding with OpenCL on the Adreno GPU. Long recordings finish sooner with Cohere Transcribe 2 Nano on a charging Galaxy S25 Ultra, S26 or S26 Ultra that is warm, keeping the GPU active unless the phone gets critically hot.
- **Faster Stop-time transcription:** Stopping a recording with Cohere Transcribe 2 Nano reuses live words and speakers already on screen instead of re-processing the whole meeting, seeds Stop-time ETA estimates from persisted per-model processing speed, and caps Sortformer speaker windows at 27 s while keeping read compatibility with earlier 28 s checkpoints.
- **Faster Parakeet Ultra on multi-core phones:** Parakeet Ultra now uses one thread for each fast core, up to four, instead of always two, speeding up transcription on phones with three or more fast cores such as the Galaxy A54 and Pixel 6 to 10.

### Fixed

- **Wake-lock and long-recording reliability:** Hardened wake-lock handling and long-recording finalization so long meetings finish cleanly, Stop is honoured during resumed prefix replay, and final playback timestamps stay aligned with the captured audio.
- **Hardened recorder checkpoint I/O:** Improved durability and recovery of recorder checkpoint writes so interrupted recordings are preserved safely.

## [0.4.2] - 2026-12-10

Stable release, version code 60. The universal APK is `cassini-android-0.4.2.apk`; smaller packages end in `-arm64-v8a.apk` or `-x86_64.apk`. Requires Android 8.0 or later and a 64-bit device. The APKs use the existing release signing identity. Native sources, notices and checksums accompany them.

### Before you update

- This app uses `io.codemyriad.cassini.talk`, introduced in 0.4.2-beta.2. It installs beside 0.4.1 (`io.codemyriad.cassini`) and does not take over its notes, saved voices, models or settings. Before you uninstall 0.4.1, save each note that you want to keep as a Zirmeto document (`.opus`) and open it in the new app. Download optional models again in the new app. Installations of 0.4.2-beta.2 and later update in place and keep their data.
- Whistle is included without a speech-model download on compatible Android 10+ arm64 devices with CPU dot-product support. Other devices need an optional speech model. Parakeet Ultra remains the recommended choice.

### Added

- Settings › Transcription offers Cohere Transcribe 2 Nano as an optional speech model on arm64 devices, alongside Whistle and Parakeet Ultra. It supports 14 languages and transcribes after recording stops.
- On supported phones with Parakeet Ultra and the speaker models installed, words and speaker labels appear while you record on the phone. Live work yields when resources are constrained; final transcription completes after you stop.
- Star meetings and filter Notes by Starred or year. Imported audio gets an Importing… card and keeps a Needs attention card if import fails.
- Mark a speaker as a background voice to fold their words out of the transcript, search and exports. Set date and time corrects a meeting’s date and keeps it in the shared Zirmeto document.
- Settings › Moving and backup controls phone cloud backup, transfer to a new phone and inclusion of saved voices.
- Experimental voice recorder integration imports recordings, sends transcripts back and offers Live transcript on supported recorder firmware.

### Fixed

- Settings downloads and retries the model named by the tapped row. Speaker and saved-voice downloads work independently of the speech model; consent applies to each model and Cancel stops active and queued downloads.
- A note that needs speaker models offers their download and automatically retries speaker identification after installation.
- Model downloads validate complete responses and preserve cancellation, connection and storage errors. Settings can remove individual downloaded models to free space.
- Queued and paused meetings keep their chosen speech model through Settings changes and Trash restore. Stop preserves progress during Whistle resume replay.
- Cohere transcription uses the shared audio resampling, speech detection and language identification path. Earlier saved Cohere progress offers Start over; the recording stays.

### Changed

- The voice recorder integration is now an experimental feature. Settings shows it only after eight taps on the version in Settings › About unlock Experimental features and "Voice recorder" is turned on there. Installs with a bound recorder keep it on after the update.
- The app icon is now the Saturn of cassini.talk on a dark background, the same icon as the other Cassini talk apps. Themed icons on Android 13 and later show its flat outline.
- Speech detection uses Silero VAD v6.3, the model of the desktop app. Parakeet's detector is the 1.9 MB `silero-vad-6.3` download at threshold 0.30 (the v4 detector at 0.18 missed much quiet speech); an installed v4 detector is removed once v6.3 verifies. Whistle bundles the same v6.3 file and keeps its 0.50/0.35 thresholds. A Whistle transcription paused by an earlier build shows "Saved progress no longer matches" with Start over; queued Whistle notes run as before.
- The APK bundles zstd-jni 1.5.7-26 (was 1.5.7-25). The build uses Gradle 9.9.1, Robolectric 4.18 and Roborazzi 1.79.0.
- The APK bundles kotlinx-serialization 1.13.0 (was 1.12.0). The build uses KSP 2.3.14 (was 2.3.13).

## [0.4.2-beta.3] - 2026-11-11

Google Play test build, version code 18.

### Fixed

- Settings downloads and retries the model named by the tapped row. The speaker and saved-voice model rows no longer start the Parakeet download. A saved-voice model download also works before the diarizer is installed. Consent applies to each model shown, and Cancel stops both active and queued downloads.
- When a note needs the model that tells speakers apart, the note offers the download with its size and automatically reprocesses the note after installation. If the speech model is also needed, the dialog shows it with its own download size before you approve.

## [0.4.2-beta.2] - 2026-11-10

First Google Play test build, version code 17. Whistle is included on compatible Android 10+ arm64 devices with CPU dot-product support. For more accurate transcription, Parakeet Ultra is available as an optional 465 MB model download. This build installs beside earlier Zirmeto 0.4.x installations and does not update or replace them.

### Changed

- The package name is now `io.codemyriad.cassini.talk`, the package name of Cassini talk on Google Play, instead of `io.codemyriad.cassini`. This version installs as a new app beside 0.4.x: it does not update it, and it does not take over its notes, voices, models or settings. Before you uninstall 0.4.x, save each note that you want to keep as a Zirmeto document (`.opus`) and open it in the new app. The new app downloads the models again.

## [0.4.2-beta.1] - 2026-11-08

Test build 16 from reviewed `main`, distributed as a GitHub prerelease. The universal APK is `cassini-android-0.4.2-beta.1.apk`; smaller packages end in `-arm64-v8a.apk` or `-x86_64.apk`. Requires Android 8.0 or later and a 64-bit device. The APKs use the existing release signing identity; native sources, notices and checksums accompany them.

### Added

- Whistle is Included and available immediately without a speech-model download on eligible devices: Android 10 or later, arm64, and CPU dot-product support. It runs in a restricted worker. Other devices show Whistle as unavailable and retain Parakeet.
- A calm, dismissible suggestion offers the more accurate Parakeet Ultra in Settings and after the first Whistle transcription, with its download size. It appears only where Whistle is available and the runtime, memory and storage checks pass, including at least 6 GB of OS-reported total RAM.
- Once Parakeet is installed and verified, new meetings use it by default. A later explicit Whistle choice is kept.

### Fixed

- Queued and paused meetings keep their chosen speech model through Settings changes and Trash restore.
- Speech-only and optional speaker/voice download permissions stay separate. Speech-only Parakeet jobs complete without asking again for optional models. Failed optional downloads can be retried without fetching Parakeet unexpectedly, including from Settings after an offline attempt.
- Stop works during Whistle resume replay and preserves saved progress.
- Devices without Whistle do not show a false notice that new meetings changed from Whistle to Parakeet.

### Changed

- ABI-specific APKs and Play bundle splits keep the arm64 Whistle payload out of x86_64 packages.
- CI uses pinned, checksum-verified Gradle distribution caching.

## [0.4.1] - 2026-11-05

The APK file of this release is `cassini-android-0.4.1.apk`. It operates on Android 8.0 or later, on a 64-bit ARM phone (`arm64-v8a`). The APK also has `x86_64` for emulators. It updates Cassini talk 0.4.0 (`io.codemyriad.cassini`) and keeps your notes, voices, models and settings. Testers get it from the internal testing track of Google Play, signed with the same key as this APK. The release also has the native sources (`cassini-native-sources.tar`) and the notices.

### Changed

- The build retries the download of Gradle: up to four attempts, 2, 4 and 8 s apart, with 30 s for the connection and each read. One slow answer of the download server no longer fails a build.

### Fixed

- After a phone call, one push on **Resume** continues the recording. Before, the recording could pause again at once with "Paused — another app is using audio", and only a second push continued it.
- A note that plays, also in the background, goes on after a short sound of another app, for example a notification sound. Before, the note paused and did not play on. A pause, a seek or leaving the note in the meantime keeps it paused, and when another app takes the audio for good, the note still pauses.

## [0.4.0] - 2026-11-05

The APK file of this release is `cassini-android-0.4.0.apk`. It operates on Android 8.0 or later, on a 64-bit ARM phone (`arm64-v8a`). The APK also has `x86_64` for emulators. Cassini talk 0.4.0 is a new app, `io.codemyriad.cassini`. It installs beside 0.3.0 (`org.cassini.android`) and does not update it. To keep a note of 0.3.0, save it there as a Zirmeto document (`.opus`) and open the file in the new app. Your saved voices and settings do not move. The new app downloads the models again (about 530 MB). Testers get the new app from the internal testing track of Google Play, signed with the same key as this APK. The release also has the native sources (`cassini-native-sources.tar`) and the notices. The APK has no models. After you agree, the app downloads them separately.

### Added

- "Open with" offers Zirmeto for any audio file, for example an MP3, M4A or WAV from a file manager or a chat app, not only for Ogg and Opus files. The file is imported as from the Library.
- Share an audio file to Zirmeto from another app, for example a voice message from a chat app or a recording from a recorder app: it is imported and its note opens. The import keeps working if you go back to the other app right away.
- Zirmeto is in French, Spanish, Brazilian Portuguese and European Portuguese, besides English and Italian. The app follows the phone language, or the language you set for it in the system settings (Android 13 or later). Dates follow each language, and French writes sizes in Mo and Go.
- Share a note with another app, for example mail or a chat app: each "Save a copy" row of the note menu has a Share button, for the Zirmeto document (or the audio), the transcript as text and the subtitles.
- Model downloads name the app and its version to the model host: `CassiniTalk/0.4.0 (Android 15; build 14)`, with your Android release. They send nothing that identifies your phone or you.
- The Licenses screen shows the notices of the Zirmeto model host (`NOTICE.txt` of dist.gocassini.com) under "Model notices".
- Playback speed: the speed button of the player goes through 0.75×, 1×, 1.25×, 1.5×, 1.75× and 2×, keeps the pitch, and stays for the next notes.
- Lock screen, notification and headset controls for playback, which also goes on when you leave the app. Leaving the note still stops it.

### Changed

- The package name is now `io.codemyriad.cassini`, as for Cassini on the Mac and the iPhone, instead of `org.cassini.android`. This version installs as a new app beside the old one: it does not update it, and it does not take over the old app's notes, voices, models or settings. Before you uninstall the old app, save each note that you want to keep as a Zirmeto document (`.opus`) and open it in the new app. The new app downloads the models again. Google Play lists the new app separately.
- Settings › App language offers all six languages of the app: English, Italiano, Français, Español, Português (Brasil) and Português (Portugal), besides Phone. The row opens a list, and each language is named in its own language. This works on every supported Android version, also below Android 13, which has no language setting for each app.
- A few Italian labels now use the words of the other Zirmeto apps: "Ferma" in the transcription notification, "Cestino" with a capital, and "fin qui".
- The app is called Cassini talk. The launcher, the About card, the Licenses screen and the store title show the new name. Sentences in the app still say "Cassini".
- An unnamed speaker shows with the label that the file stores, in the language that wrote it, on screen and in TXT, SRT and VTT exports. A file transcribed in Italian keeps "Voce 2" under an English phone, as in the other Zirmeto apps. A speaker that has no label in the file shows as "Speaker N" in the app language, numbered in the order the speakers first talk, and never as its internal id.
- A new transcript records its language as `und` ("undetermined") instead of an empty value, in the transcript, its description and its provenance, as the other Zirmeto apps do. Parakeet recognizes the language without saying which one it is.
- The version you choose in Versions, for example to undo a merge of speakers, is now saved in the note's file. A saved copy and the other Zirmeto apps open the note on that version. Before, only this phone remembered the choice.
- Transcribe again on a note whose audio no longer matches its transcript keeps the extra data that other Zirmeto apps stored in the file, such as desktop notes.
- zstd-jni 1.5.7-25, AndroidX DataStore 1.3.0 and kotlinx.serialization 1.12.0. The build uses Gradle 9.8.2 and AGP 9.4.1.
- Zirmeto downloads all its models from dist.gocassini.com, the model host that Zirmeto for the desktop also uses. Before a download, the app checks that the host still offers the exact models of this version, with the same files. If it does not, the app downloads nothing and shows "Model not available", which asks you to update the app. A fresh install reads the host's list of models once, not once for each model. The app never takes a newer model by itself.
- The download is smaller: about 530 MB in all, instead of about 730 MB, because each file comes compressed. While the models install, the app needs about 1230 MB of free storage.
- The speech model is the Parakeet Ultra INT8 conversion of the Zirmeto model host, made from the same Moondream model. The speaker model is its new export for the updated runtime.
- The models install in `models/`. This version does not read or delete the `parakeet-ultra/`, `vad/` and `speaker-models/` directories of 0.3.0, so it downloads the models again. Your saved voices stay valid, because the voice model is the same file.
- A transcription that you stopped with an earlier version does not continue with the new models. Zirmeto shows "Saved progress no longer matches", and your recording stays. Start the transcription again.

### Removed

- "Open with" no longer accepts a file path (`file://`) from another app, only a shared file (`content://`). Another app could otherwise make Zirmeto read a file that only Zirmeto may read.
- Support for data of development builds before 0.3.0: a saved transcription progress file in the 0.1.0 format (every word inline) no longer resumes, and Document info shows the id of the old speech model instead of its name.

### Fixed

- Audio with a DC offset, from some microphones, in imported files and in recordings made on Android 8 and 9, no longer hides quiet speech from the speech detector, which could leave such a recording without a transcript. The detector's input goes through the same 100 Hz high-pass as the other Zirmeto apps (WebRTC's capture filter); the recognizer and the saved audio are unchanged. The recording level meter now ignores a DC offset.
- An import or a transcription no longer fails with "Not enough memory" only because of memory that the app no longer used. Zirmeto now frees that memory and checks again before it refuses the audio.

### Known limitations

- After a phone call, the first **Resume** can pause the recording again at once, with "Paused — another app is using audio". Push **Resume** again to continue. Nothing is lost.

## [0.3.0] - 2026-10-17

The APK file of this release is `cassini-android-0.3.0.apk`. It operates on Android 8.0 or later, on a 64-bit ARM phone (`arm64-v8a`). The APK also has `x86_64` for emulators. This release has a new signing key, so it does not install over 0.1.x or an earlier beta. Before you uninstall the earlier version, save your notes as Zirmeto documents (`.opus`). The uninstall erases the notes and the downloaded models, so Zirmeto downloads the models again (about 730 MB). Testers can also get Zirmeto from Google Play, with the same key. The release also has the native sources (`cassini-native-sources.tar`) and the notices. The APK has no models. After you agree, the app downloads them separately.

Version 0.3.0 has all the changes of 0.2.0, which was not published.

### Changed

- The screens are smoother. Transcript words are drawn without one link per word, so long notes scroll and play without stutter. Opening and closing a note no longer stalls for about 100 ms. The Library stays ready under an open note. The recording waveform scrolls at the display rate, and the transcription progress bar moves between decoding windows. The app ships a Baseline Profile, so its code is compiled at install.
- The highlighted word changes at the start of the word that you hear. Before, it was 100 to 200 ms late.
- TalkBack reads each turn as one paragraph with "Play from start of turn". The words are no longer links.
- A new release key signs Zirmeto. Google Play does not accept the beta key of 0.0.1-beta to 0.1.0, and the same key now signs the APK on GitHub and the app on Google Play. Android does not install this version over 0.1.x. Save your notes as Zirmeto documents (`.opus`), uninstall 0.1.x and then install this version. The uninstall erases the notes and the downloaded models of 0.1.x. [SECURITY.md](SECURITY.md) gives the digest of the new certificate.
- Zirmeto recognizes speech with Parakeet Ultra INT8. Moondream made this model with more training of NVIDIA Parakeet TDT 0.6B v3. It makes fewer errors in the 25 languages of v3. Earlier versions used Parakeet TDT 0.6B v3.
- Parakeet Ultra installs in `parakeet-ultra/`. This version does not read or delete the `parakeet-v3/` directory of earlier versions.
- The documents that you made before keep the name of their model. Document info shows "Parakeet TDT 0.6B v3, INT8" for them and "Parakeet Ultra, INT8" for new versions.
- A transcription that you stopped with an earlier version does not continue with Parakeet Ultra. Zirmeto shows "Saved progress no longer matches", and your recording stays. Start the transcription again.
- The sherpa-onnx runtime has the feature extraction of NVIDIA NeMo for Parakeet, from upstream pull request [k2-fsa/sherpa-onnx#4024](https://github.com/k2-fsa/sherpa-onnx/pull/4024).
- zstd-jni 1.5.7-23 and AndroidX Annotation 1.11.0.

### Fixed

- Quiet audio gives a transcript. Before, the transcript of a very quiet recording could be empty.

## [0.2.0] - 2026-10-12

Not published: the tag build failed in lint, so there is no GitHub release of 0.2.0. Version 0.3.0 has these changes.

Version 0.2.0 is a new build of the app. It keeps the speech engine and the portable Zirmeto document format of 0.1.0.

### Added

- A transcription queue. You can start transcriptions for many notes, and Zirmeto does them one after the other.
- A trash. A deleted note stays in the trash for 30 days, and you can restore it.
- Export of a transcript as text (`.txt`) or as subtitles (`.srt`, `.vtt`), in "Save a copy". The copy of the Zirmeto document stays as before.
- Rename of a note.
- Search in the titles and the words of all notes, with highlighted results. The search ignores upper and lower case and accents.
- "Stop" in the transcription notification pauses the transcription and holds the queue. "Continue" in the list of notes starts the queue again.
- If Zirmeto cannot open its list of notes, it shows an error and not an empty list.
- [PRIVACY.md](PRIVACY.md), [CONTRIBUTING.md](CONTRIBUTING.md), [SECURITY.md](SECURITY.md) and [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).

### Changed

- 0.2 is a new app with a new storage layout. It does not read the app data of 0.1.x. Thus the notes, the unfinished transcriptions and the saved voices of 0.1.x do not show in 0.2. The Zirmeto documents (`.opus`) that you saved from 0.1.x open in 0.2 as before. The downloaded models of 0.1.x stay, and 0.2 uses them.
- If 0.2 installs over 0.1.x, it does not delete the files of 0.1.x. [PRIVACY.md](PRIVACY.md) gives the list of these files and tells how to delete them.
- If 0.2 installs over 0.1.x, Android can reset the app language to the language of the phone. If this occurs, select the app language again in Settings. This reset comes from Android, not from 0.2.
- A new user interface, made with Jetpack Compose, replaces all screens. It uses the Instrument Sans and IBM Plex Mono fonts and has a light theme and a dark theme.
- One "Name a speaker" sheet replaces the chain of dialogs. The "Versions" sheet replaces "Choose transcript".
- If the voice of a speaker is similar to a saved voice, the transcript asks a question at that speaker, for example "Is this Anna?". You can answer yes or no there.
- A recording has no time limit. It continues until you push Finish. Before, a recording stopped at 2 hours. If the free storage gets to 200 MB, Zirmeto stops the recording and saves it. On Android 8 and 9, and on phones without an Opus encoder, Zirmeto ends an M4A recording at 1 GB (about 74 hours) and saves it. A warning shows 15 minutes before.
- The Recording screen shows the space for the recording with no upper limit ("Space for about 31 h more.").
- A transcription accepts up to 36 hours of audio. Before, the limit was 2 hours. If a recording is too long, the message "This recording is too long to transcribe" shows when Zirmeto finds the problem, not at the end. This message has no "Try again", because a new try fails at the same point. The audio stays, and Save a copy exports it.
- The message for a file that is too large gives the limit of 4 GB. Before, the limit was 2 GB.
- Transcription runs in a foreground service, so it continues when you leave the app. If Android or you stop a transcription, it continues later from the last saved point.
- On Android 15 and later, the transcription service has the Android type for media processing (`mediaProcessing`). On Android 10 to 14, it has the type for data sync.
- The notifications use the app language, also when the app language is different from the language of the phone.
- An unfinished transcription writes much less data to the phone storage. In a test of 10 hours, the writes decreased from 8.5 GB to 1.7 GB. The processor time to save the progress decreased from 37 minutes to less than 2 minutes.
- The "People" screen has the new name "Saved voices". It shows the number of notes and the minutes of confirmed speech for each saved voice.
- The model download is a full screen. It shows the size of each model and the free space that the installation needs. An interrupted model download continues from where it stopped.
- The audio of a non-Opus source (an imported MP3, M4A or WAV file, or an AAC recording) goes into the Zirmeto document as Opus at 24 kb/s. In 0.1.0, some imports used a 48 kb/s platform encoder. After the transcription, Zirmeto deletes its copy of the original file. [PRIVACY.md](PRIVACY.md) gives the details.
- The time to open a note does not increase with the length of the audio. The Note screen shows the first words first. Then it loads the other words and the player.
- If you turn the phone, or if Android makes the screen again, the open sheets, the dialogs and the player stay.
- At the Android font size 200 %, and in Italian, the screens show all of their text.
- "Transcribe again" is not available for a document with the state "Not verified" or "Newer format". These documents get a message and no "Try again".
- "Document info" shows the name of the speech model.
- The app targets Android 16 (targetSdk 36) and compiles against compileSdk 37. The minimum is still Android 8 (minSdk 26).

### Fixed

- The word times of an imported MP3 file agree with the audio on each Android version that we tested. Before, Android 8 and 10 kept the silence that the MP3 encoder adds, and Android 14 added 72 ms of silence. Zirmeto reads the delay and the padding from the LAME tag of the file and removes them.
- A new transcript does not give Italian as its language. Parakeet does not identify the language, so the language of a new transcript is empty.

### Security

- Zirmeto follows a download redirect only to a host in its allow-list. [PRIVACY.md](PRIVACY.md) gives the list.
- Zirmeto downloads no model before you agree. The transcription service also makes sure of this.

### Known limitations

- One transcript holds about 11 hours of continuous speech (about 110,000 words). If a recording has more speech, the transcription stops with "This recording is too long to transcribe". The audio stays.
- On Android 15 and later, Android permits about 6 hours of background transcription in each 24 hours. Then Android pauses the transcription, and the note and the notification tell you. Resume continues from where it stopped.
- If a transcription of an MP3 file continues from a saved point, the words after that point are about 37 ms early.
- Zirmeto is not on F-Droid at this time. Two native libraries (ONNX Runtime and zstd-jni) come as prebuilt files, and F-Droid builds native code from source. [docs/release.md](docs/release.md#f-droid-draft) gives the open problems.

## [0.1.0] - 2026-10-09

### Added

- One "Transcribe" action recognizes the words and labels each speaker. The first time, the app asks one time to download the models (about 730 MiB: Parakeet v3, the speaker model and the voice model).
- Speaker names. Tap a speaker label, or use "⋯ → Speakers…", to give it a name. Zirmeto writes the name into the Zirmeto document. The words, the times and the audio do not change.
- Saved voices. When you name a speaker, Zirmeto can keep a voiceprint on the phone. Later transcriptions apply the name automatically when the match is strong, and suggest it when the match is weaker. "Not this person" removes a wrong match. "Settings → People" renames or forgets saved voices.
- "Resume processing" continues an interrupted transcription from where it stopped.
- Recording in a foreground service, with streaming Opus and no 2:59 limit.
- Recovery of recordings that stopped before their end, at the next start of the app.
- Imports and recordings of up to 2 hours.

### Changed

- NVIDIA Nemotron-3-Diarization replaces the earlier speaker models.
- Transcribe again, the transcript selection, Save Cassini, Info and Settings are in the "⋯" menu.
- Zirmeto writes Zirmeto documents as a stream, and does not keep a full file in memory.

### Removed

- The FP32 speech model. Only the INT8 model remains.
- Transcription during recording.

## [0.0.6-beta] - 2026-10-04

### Added

- Optional anonymous speaker labels for a completed transcript, also for older notes. "Identify speakers" uses automatic detection or a known number of speakers (1–8).
- The speaker models download one time, after you agree (about 40 MiB).
- The result is a new transcript variant. The original transcript, the audio and the imported speaker names stay available under "Choose transcript".

## [0.0.5-beta] - 2026-10-04

### Added

- The "Transcribe while recording" setting (off by default). It shows the words while you record.
- Draft words during a batch transcription, after each decoded chunk.

### Changed

- "Done" saves the recording first and then completes the transcription in the same note.

## [0.0.4-beta] - 2026-10-04

### Added

- Progress, speed and time left during a transcription. Words show when Zirmeto decodes each part of the speech.
- Silero VAD finds the speech parts, with the settings of the desktop pipeline. The small Silero model (about 630 KB) downloads separately.

### Changed

- Zirmeto merges the words of windows that overlap. The padding and the filter for quiet audio are the same as in the desktop pipeline.

## [0.0.3-beta] - 2026-10-04

### Fixed

- A note that you left before its first playback can play its audio again.
- When you open a note, the keyboard stays closed. On older Android versions, the search field took the focus.

### Added

- CI tests the built APK on Android 8, 10 and 14 before each release.

## [0.0.2-beta] - 2026-10-02

### Fixed

- Microphone recordings lost one sample every 64 ms. The decoder gives the audio without gaps. Documents from 0.0.1-beta keep the audio that they have.
- A file that you opened from a different app made a new note each time that Android made the screen again. It opens the same note.
- Long transcripts play without stops. Only the highlight moves.
- "Cancel" on "Import audio" goes back to the notes.

## [0.0.1-beta] - 2026-10-01

### Added

- The first beta. You can record a voice note and find it again in a searchable library.
- Transcription on the phone with Parakeet v3. The words link to the audio.
- Save a complete Zirmeto `.opus` document with the audio and the transcript.
- A one-time model download in Settings: INT8 (about 640 MiB) or FP32 (about 2.37 GiB).
- Recordings of up to 2:59 and imports of up to 3 minutes.

[Unreleased]: https://github.com/codemyriad/zirmeto-android/compare/v1.0.1...HEAD
[1.0.1]: https://github.com/codemyriad/zirmeto-android/compare/v0.4.2...v1.0.1
[0.4.2]: https://github.com/codemyriad/zirmeto-android/compare/v0.4.1...v0.4.2
[0.4.2-beta.3]: https://github.com/codemyriad/zirmeto-android/compare/v0.4.2-beta.2...v0.4.2-beta.3
[0.4.2-beta.2]: https://github.com/codemyriad/zirmeto-android/compare/v0.4.2-beta.1...v0.4.2-beta.2
[0.4.2-beta.1]: https://github.com/codemyriad/zirmeto-android/compare/v0.4.1...v0.4.2-beta.1
[0.4.1]: https://github.com/codemyriad/zirmeto-android/compare/v0.4.0...v0.4.1
[0.4.0]: https://github.com/codemyriad/zirmeto-android/compare/v0.3.0...v0.4.0
[0.3.0]: https://github.com/codemyriad/zirmeto-android/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/codemyriad/zirmeto-android/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/codemyriad/zirmeto-android/compare/v0.0.6-beta...v0.1.0
[0.0.6-beta]: https://github.com/codemyriad/zirmeto-android/compare/v0.0.5-beta...v0.0.6-beta
[0.0.5-beta]: https://github.com/codemyriad/zirmeto-android/compare/v0.0.4-beta...v0.0.5-beta
[0.0.4-beta]: https://github.com/codemyriad/zirmeto-android/compare/v0.0.3-beta...v0.0.4-beta
[0.0.3-beta]: https://github.com/codemyriad/zirmeto-android/compare/v0.0.2-beta...v0.0.3-beta
[0.0.2-beta]: https://github.com/codemyriad/zirmeto-android/compare/v0.0.1-beta...v0.0.2-beta
[0.0.1-beta]: https://github.com/codemyriad/zirmeto-android/releases/tag/v0.0.1-beta
