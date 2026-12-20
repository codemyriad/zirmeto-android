# Privacy

Zirmeto for Android processes and stores your recordings, transcripts and voiceprints on your phone. Zirmeto does not upload them to its servers. Android can include them in your encrypted cloud backup and copy them directly to a new phone, as described below. Zirmeto has no accounts, no advertising, no analytics and no crash reports. The app connects to the internet only to download speech, speaker and optional models, and only after you agree. If you bind your own Zirmeto recorder, the app also exchanges recordings and transcripts with that recorder over Bluetooth, and with no other device (see "Your Zirmeto recorder"). You can record, save and play audio offline before downloading any model; downloaded weights stay on your phone across app updates.

This file applies to Zirmeto for Android 0.2 and later. The app shows the same text on its Licenses screen.

## The data that Zirmeto keeps

Zirmeto keeps your data in its private app storage (the `filesDir` directory of the app). Other apps cannot read this storage. Each note has its own directory, `notes/<noteId>/`. The `<noteId>` is a random identifier.

- Audio: your recordings and the audio files that you import or open with Zirmeto. Location: `notes/<noteId>/`. A recording is `capture.opus` or `capture.m4a`. Imported audio is `source.<ext>`. An imported Zirmeto document, or a note after transcription, is `document.opus`.
- Transcripts: the words and their times, the speaker labels, the speaker names that you give, and the title. Location: `notes/<noteId>/document.opus`. The catalogue database `zirmeto.db` keeps a copy of the text for the library and for search.
- Unfinished transcription: the progress of a transcription, the words found so far, the draft speaker names, the matches between speakers and saved voices, short audio clips of each speaker (at most 45 seconds for each speaker), and the state of the speaker model. This state is a list of numbers that the speaker model calculates from the voices in the note, so that the transcription can continue later. It is not a voiceprint, and Zirmeto does not use it to recognize people. A match is the ID of a saved voice and a score. It is not a voiceprint. Location: `notes/<noteId>/work/`. Zirmeto deletes this directory when the transcription ends, when you start again, or when it deletes the note.
- Voiceprints: a voiceprint is a list of numbers that Zirmeto calculates from the voice of one speaker. Zirmeto uses voiceprints to recognize the people that you name. Location: `voices/` only. The section "Voiceprints" gives the details.
- Settings and state: your selected speech model, the pinned model of each queued transcription, your model download decisions and their times, the queue of transcriptions, the trash state of notes, the playback position, and some one-time notices. Location: `settings.preferences_pb` and `zirmeto.db`. On Android 13 and later, Android keeps the app language. On earlier versions, Zirmeto keeps the app language in a small file in its private storage.
- Your Zirmeto recorder: the Bluetooth name and address of the bound recorder, its binding key in encrypted form, the "Auto sync" choice, the names and sizes of the recordings that Zirmeto copied from it with their notes and a hash of their first 4 KiB, and the result of the last sync. Location: `recorder/recorder.json` (if this file cannot be read, Zirmeto keeps it as `recorder/recorder.json.bad` and starts a new one). A download that stopped is in the cache (`recorder/`) until the next sync finishes it. The section "Your Zirmeto recorder" gives the details.
- Models: the downloaded speech, speaker, semantic search and title models. They contain no personal data. Location: `models/`. Zirmeto 0.3.0 kept them in `parakeet-ultra/`, `vad/` and `speaker-models/`. Later versions do not read these directories and do not delete them.

When you import a file, or open a file with Zirmeto from a different app, Zirmeto copies the file into its storage. The original file stays where it is.

### Voiceprints

Zirmeto 0.2 keeps all voiceprints in the `voices/` directory, and nowhere else:

- `voices/people.json`: the saved voices. Each saved voice has a name, a voiceprint and its counts.
- `voices/notes/<noteId>.json`: the voiceprints of the speakers in one note, and their matches with the saved voices.
- `voices/pending/<noteId>.json`: the voiceprints of a finished transcription, before Zirmeto installs the result in the note. When Zirmeto installs the result, it moves them into `voices/notes/<noteId>.json`.
- `voices/generation`: a number that changes when you push "Forget everyone". It contains no voice data.

The database `zirmeto.db` also keeps the matches between speakers and saved voices: the ID of the saved voice and the score. An unfinished transcription keeps its matches in `notes/<noteId>/work/`. These matches are not voiceprints.

If you installed Zirmeto 0.2 over Zirmeto 0.1.x, all the files of 0.1.x stay in the app storage. Zirmeto 0.2 does not read these files and does not delete them. They include these files:

- `documents/`: the recordings and the documents of 0.1.x.
- `library.json` and `session.json`: the list of the 0.1.x notes, with their titles and transcripts.
- `voices.json` and `voices.generation`: the saved voices of 0.1.x, with their voiceprints.
- `voiceprints/<id>.json`: the voiceprints of the speakers in each 0.1.x note.
- `processing-checkpoints/`: the unfinished transcriptions of 0.1.x, with short audio clips of each speaker, partial audio and words.
- `latest.words.json` and `latest.processing.json`: the last transcript that 0.1.x made.

"Forget everyone" does not delete these files. Only "Clear storage" in the Android app settings, or an uninstall, deletes them.

Zirmeto never writes voiceprints into a Zirmeto document or into an export. Only the names that you give go into these files.

### Audio that is not Opus

A Zirmeto document keeps its audio in the Opus format. Some audio is in a different format: for example an imported MP3, M4A or WAV file, or a recording in AAC format (`capture.m4a`). For this audio, the transcription encodes the audio again as Opus at 24 kb/s and puts it into the document. Then Zirmeto deletes its copy of the original file. Thus, the quality of the audio in Zirmeto can be lower than the quality of the original file. Your original file outside Zirmeto does not change.

## Network

Zirmeto connects to the internet only to download models. It sends no audio, transcripts, voiceprints, names or settings.

Zirmeto downloads no model before you agree. The "Transcribe on this phone" screen shows the size of each model. The first download starts only when you push "Download and transcribe" or "Download". If you push "Not now — keep the audio", Zirmeto downloads nothing. After you agree, Zirmeto downloads a missing model, or a model that it did not download fully, when you start a transcription.

Zirmeto downloads all models from one host, `dist.gocassini.com`, the model host of Zirmeto:

- Recommended speech recognition (Cohere Transcribe 2 Nano, Q4_K_M)
- Speech detection (Silero VAD)
- Telling speakers apart (NVIDIA Nemotron-3-Diarization, INT8)
- Recognising saved voices (3D-Speaker CAM++)
- Optional speech recognition (Parakeet Ultra, INT8)
- Optional semantic search (EmbeddingGemma 2, INT8), only when you push "Download" on its row under On-device models
- Optional meeting titles (Qwen3.5 0.8B, Q4_K_M), only when you push "Download" on its row in Settings › Transcription

Before a download, Zirmeto reads the list of models on this host (`https://dist.gocassini.com/manifest.json`). Zirmeto uses this list only to find the files. The app contains the exact version of each model and the hash of each file. If the list does not give these versions and these files, Zirmeto downloads nothing. Zirmeto never downloads a newer version of a model that it does not know.

A host can send the download to a different host (a redirect). Zirmeto follows a redirect only to an HTTPS host in its allow-list (a list of permitted hosts). This allow-list is the list in `ModelCatalog.DOWNLOAD_HOSTS`, and it has one host:

- `dist.gocassini.com`

If the list of models or a redirect gives a different host, Zirmeto stops the download of that model.

The host receives the IP address of your phone and the name of the file. Zirmeto sends the user agent `CassiniTalk/<version> (Android <release>; build <code>)`: the app version, the Android release and the app build number. It contains nothing that names you or your phone. The privacy policy of the host applies to these data. Zirmeto sends no cookies and no account data.

Before Zirmeto uses a downloaded file, it makes sure that the size and the SHA-256 hash of the file are correct. The security policy of Zirmeto gives the details: https://github.com/codemyriad/zirmeto-android/blob/main/SECURITY.md

## Your Zirmeto recorder

You can bind your own Zirmeto voice recorder in Settings, Recorder. Zirmeto then talks only to that recorder, over Bluetooth, and only while the recorder is in its Bluetooth phone mode. Zirmeto does not use the internet for it.

- Binding: you press ENTER on the recorder, select the recorder in the Android device chooser, accept the Android pairing request, and type the PIN that the recorder shows. Zirmeto then makes a random 32-byte key and sends it to the recorder. Zirmeto keeps this key only in encrypted form, with a key of the Android Keystore that never leaves your phone. The key is not in backups. A recorder keeps the key of one phone: if you bind a different phone, the first phone must bind the recorder again.
- From the recorder to Zirmeto: right after you bind the recorder, when you push "Sync now", or every few minutes while "Auto sync" is on and Zirmeto runs, Zirmeto copies the new recordings of the recorder into new notes. Then it transcribes them on your phone as for any other note, if you agreed to the model download.
- From Zirmeto to the recorder: Zirmeto sends back the transcript of each copied recording (the title, the words with their times, and the speaker names and colours), so that the recorder can show it during playback. Zirmeto sends no voiceprints, and no other notes.
- Zirmeto also sets the clock of the recorder to the time of your phone.
- Zirmeto does not delete recordings from the recorder.

"Forget recorder" removes the binding and its key from Zirmeto, with the Android Keystore key that encrypted it and any download that stopped before it finished. The notes stay. The recorder keeps the key until a phone binds it again.

## Permissions

- Microphone: Zirmeto uses the microphone only while you record. Zirmeto shows a notification during the recording.
- Notifications: Zirmeto shows the progress of recordings, downloads and transcriptions. If you set Android to hide sensitive notification content on the lock screen, these notifications do not show the title of the note on a secure lock screen.
- Internet: Zirmeto uses the internet only for the model downloads.
- Nearby devices (Bluetooth, Android 12 and later): Zirmeto uses Bluetooth only to bind and sync your own Zirmeto recorder. Zirmeto does not scan for other devices and does not use your location. The Android device chooser finds the recorder.

## Backup and device transfer

On Android 9 or later, Zirmeto offers two automatic copies, both on by default, which you can turn off separately in Settings, Moving and backup:

- Encrypted cloud backup: Android Backup (Google or Seedvault) includes your notes, the catalogue and, if “Include saved voices in backups” is on, your saved voices. Zirmeto adds them only when the backup is encrypted on the phone (for example with a screen lock set). The backup follows your phone’s encryption and backup provider settings. Android limits an app’s cloud backup to 25 MB; when your library is larger, Android refuses it and Settings says so. Turning cloud backup off stops future backups; it does not delete backups already stored in your cloud account.
- Move to a new phone: direct device-to-device transfer during a new phone’s setup copies the same data. It is not sent to a cloud account.

“Include saved voices in backups” is on by default. When it is off, no saved voiceprints are included in either copy. The first time cloud backup is on, the Library offers “Keep on this phone only”, which turns off both copies. Downloaded models, settings and unfinished work are never copied. Zirmeto itself uploads nothing: the copies are made by Android.

On Android 8, Android cannot tell these copies apart, so neither is made. Turning a choice on does not confirm that a backup or transfer has completed. If you lose the phone or remove the app before keeping a copy elsewhere, you can lose your notes. To keep a complete copy, use Export All as ZIP or save a copy of each note.

## Copies that you save

Zirmeto writes a file outside its storage only when you tell it to. On the "Save a copy" menu of a note, you select the format. Then Android asks you for the location. With the Share button of a format, you send the same file to an app that you choose instead (for example mail or a chat app): Zirmeto puts it in its cache, and only that app gets permission to read it. Zirmeto deletes such a file from its cache a day later. The formats are:

- Zirmeto document (`.opus`): the audio, all transcripts, the speaker names, the title, the recording time, and the names of the models that made each transcript.
- Audio file: the audio of a note that has no transcript.
- Transcript as text (`.txt`) and subtitles (`.srt`, `.vtt`): the words, their times and the speaker names.

These files contain no voiceprints. Zirmeto cannot delete a copy that you saved or sent to somebody.

## Deletion

### Notes

When you move a note to the trash, Zirmeto keeps it for 30 days. You can restore it during this time. Zirmeto deletes a note in Trash the first time that Zirmeto starts on or after the 30th day.

On the Trash screen, "Delete now" deletes one note immediately. "Empty" deletes all notes in the trash immediately.

When Zirmeto deletes a note, it deletes all of these:

- The audio and the Zirmeto document of the note
- The unfinished transcription and its audio clips
- The voiceprints of the note, in `voices/notes/` and in `voices/pending/`
- The database records of the note

A saved voice can come from a note that you delete. The deletion of the note does not remove the saved voice. To remove a saved voice, use "Forget".

### Saved voices

Open Settings, then "Saved voices":

- "Forget" removes one saved voice. Zirmeto also removes the matches with this voice from all notes.
- "Forget everyone" deletes all voiceprints of Zirmeto 0.2: the saved voices and the voiceprints of all notes. It does not delete the files of 0.1.x (see "Voiceprints").

After you forget a voice, the speaker names in your notes stay. To change a name in a note, give the speaker a different name.

### Everything

If you uninstall Zirmeto, Android deletes all Zirmeto data, including the models. "Clear storage" in the Android app settings has the same result.

## Questions and problems

If Zirmeto does not do what this file says, tell us. The security policy of Zirmeto tells you how to send a private report: https://github.com/codemyriad/zirmeto-android/blob/main/SECURITY.md
