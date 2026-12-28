# Data formats

This file describes the data that Zirmeto for Android 0.2 keeps and writes. It has two parts:

- The internal data: the files in the private storage of the app, the Room catalogue and the settings. These formats are not a contract. A later version can change them.
- The output: the portable `.opus` document and the exports. The portable document is a contract with other Zirmeto software. The exports are copies for people.

Only the sealed `.opus` document is a complete portable Zirmeto artifact. It holds the audio, the timed words, the speakers, the provenance and the integrity data. TXT, Markdown, SRT and VTT exports and the `*.words.json` files of the device tests are word-body derivatives. They hold the words without audio and without integrity data, and Zirmeto cannot read them back.

0.2 starts with a new storage layout. It does not read the app data of 0.1.x. Exported `.opus` documents of 0.1.x open as before.

[`architecture.md`](architecture.md), sections 3 and 4, gives the full rules. This file gives the contracts that a contributor must know.

## Storage layout

`filesDir` is the private files directory of the app. Android transfer can include the catalogue, canonical note files and committed saved voices according to the choice in Settings. Cloud backup is disabled by its build flag. Models and device-local choices are excluded. See [Transfer and backup](backup.md).

```
zirmeto.db, zirmeto.db-wal, zirmeto.db-shm   Room catalogue
settings.preferences_pb                      DataStore settings
notes/<noteId>/                              one directory for each note; <noteId> is a UUID v4
    capture.opus | capture.m4a               microphone capture
    source.<ext>                             imported audio that is not a Zirmeto document
    document.opus                            the sealed Zirmeto document; when it exists, it is the audio of the note
    document.opus.tmp, source.tmp            temporary writes
    work/                                    transcription state, only while a job is not finished
        checkpoint.json (+.bak)              the checkpoint, version 2
        words.log                            the settled words of the checkpoint
        names.json (+.bak)                   the draft speaker names
        audio.opus.part                      libopus output for a source that is not Opus
        clips.pcm                            voice clips, raw 16 kHz f32le audio
        sealed.opus                          the finished document
        sealed                               the marker: sealed.opus is complete and correct
voices/                                      all voiceprints and voice matches, and nothing else
    people.json                              saved people (VoiceCodec version 1)
    generation                               an integer; "Forget everyone" increases it
    notes/<noteId>.json                      voiceprints and matches of a sealed note (NoteVoiceCodec version 2)
    pending/<noteId>.json                    voiceprints and matches of a sealed job before adopt
models/<id>/<sourceSha256>/                  one directory for each model (the model host's pair, as on the desktop), with its files and the marker `verified`
```

`cacheDir/exports/` holds temporary export files. The app deletes them after each write and at each start.

These rules apply to a note directory:

- A note has one current audio file. The column `notes.audio_file` names it.
- An import keeps an extension of 1 to 5 characters `[a-z0-9]`. If the extension is not known, the file name is `source.bin`.
- For a source that is not Opus, the document holds a 24 kb/s libopus encode. After adopt, the app deletes its copy of the original file.
- An edit outside a job (rename of a speaker, title, merge, the choice of a version) writes `document.opus.tmp`, syncs it to the disk and renames it over `document.opus`.
- The lock of the note in `NoteLocks` serializes all writes to one note.

## What is authoritative where

| Data | Authoritative source | Copy |
|---|---|---|
| Audio of a note | The file in `notes/<id>/` | `notes.audio_file`, `notes.duration_ms` |
| Transcript versions, speaker labels, meeting ID, provenance | The sealed `document.opus` | The tables `variants`, `speakers`, `note_text` |
| Title | Room `notes.title` | `meeting.title` and the `TITLE` tag of the document |
| A start the person set ("Set date and time", D112) | Room `notes.started_at` | `meeting.startedAt`, `recordedAtUtc`, `recordedAtLocal` and the `DATE` tag of an OK document |
| Selected version | The default version of an OK `document.opus` (coordination D53) | `notes.selected_variant` |
| Trash state, playback position, preview | Room `notes` | None |
| Transcription queue | Room `jobs` | None |
| Unfinished transcription | `notes/<id>/work/` | `jobs.done_ms` |
| Saved people | `voices/people.json` | None |
| Voiceprints and matches of a note | `voices/notes/<id>.json`, `voices/pending/<id>.json` | `note_voice_links`, without embeddings |
| Consent, estimates, notices, queue hold | DataStore | None |

If `zirmeto.db` is lost, the app makes the catalogue again from the note directories. It gets the transcripts and the titles back from the documents. It loses these data:

- The trash state. Notes in the trash come back as live notes.
- The playback positions and the queue.
- A rename that the app did not write into the document yet.
- The titles of the notes that have no document. The title of such a note becomes "Recovered recording" and the date.
- A start set in "Set date and time" that the app did not write into the document yet, and every such start of a note without a document.

A note with a valid checkpoint comes back paused.

## Room catalogue

The database is `io.codemyriad.zirmeto.data.db.ZirmetoDatabase`, version 6. The schemas are in `data/schemas/`. Room stores the enums as `TEXT` with stable names, never as ordinals.

| Table | Key | Content |
|---|---|---|
| `notes` | `id` | Title, `title_dirty`, dates, origin, audio file and kind, duration, SHA-256 of an import, document state and signature, meeting ID, selected version, position, preview, trust acknowledgement, trash time and the job state at trash time |
| `variants` | `note_id`, `variant_id` | One row for each transcript version: order, default, language (`und` for a Parakeet run, `""` in older files), kind (`TRANSCRIBED` or `MERGED`), word count, speaker count, inference time, errors |
| `speakers` | `note_id`, `variant_id`, `speaker_id` | Label, placeholder flag and number, file-derived colour index, speaking time, word and turn counts, the sample window |
| `note_text` | `rowid` | The title and the words of the selected version, for search |
| `note_fts` | | An FTS4 table over `note_text` with `tokenizer = unicode61` and `remove_diacritics=1` |
| `jobs` | `note_id` | The queue: order, kind, state, pause reason, failure, progress, attempts |
| `note_voice_links` | `note_id`, `variant_id`, `speaker_id` | A copy of the matches in `voices/notes/<id>.json`: voice ID, state, score, seconds. No embeddings. |
| `note_stars` | `note_id` | A starred note and when it was starred (L-34). Per-device Library state only: never in a Zirmeto file, an export or a ZIP archive. |

Schema 2 added recording-time metadata. Schema 3 adds the derived `speakers.colour_index` column. Its explicit migration preserves notes and jobs, invalidating document signatures so startup re-derives the speaker cache from files. Variant-specific display ordinals remain separate from stored colour indices. Schema 4 adds the empty `note_stars` table and changes no existing row. Schema 5 adds two nullable `notes` columns and changes no existing row: `started_at`, the start a person set in "Set date and time" (D112, below), and `source_modified_at`, an import's last-saved time as its provider reported it, which only prefills that sheet. Schema 6 adds the derived `speakers.background` column (background voices, below); its migration starts it false and clears the document signatures, so startup derives the speakers, the searchable body and the preview from the files again.

The tables `variants`, `speakers`, `note_text`, `jobs`, `note_voice_links` and `note_stars` cascade from `notes`. A catalogue rebuilt from the files has no stars. Each later schema version needs a written `Migration` and a `MigrationTestHelper` test. The code does not use `fallbackToDestructiveMigration`. If the database does not open, the app renames it `zirmeto.db.corrupt-<epoch>` and makes the catalogue again.

## Settings

DataStore keeps the settings in `settings.preferences_pb`:

| Key | Type | Meaning |
|---|---|---|
| `models.consentAt` | Long | The user agreed to the model download |
| `models.declinedAt` | Long | The user pushed "Not now — keep the audio" |
| `processing.finalizationMs` | Long | The estimate of the matching and saving time |
| `queue.hold` | String | `USER`, `SYSTEM` or no value |
| `recording.lastFormat` | String | The last capture format |
| `notices.recoveredAck` | Long | The latest recovered recording that the user saw |
| `notices.opusNativeAck` | Boolean | The user dismissed "This phone can't create Zirmeto files" |
| `notifications.asked` | Boolean | The app asked for `POST_NOTIFICATIONS` one time |
| `trash.lastPurgeAt` | Long | The last trash purge |

The app language is not in DataStore. AppCompat keeps it as a per-app locale. On Android 13 (API 33) and later, Android keeps it. On earlier versions, AppCompat keeps it in a file in `filesDir` (`autoStoreLocales`).

## The work directory

`notes/<id>/work/` holds the state of an unfinished transcription. The app makes it after the job row, and it deletes it at the end of adopt, at "Start over" and at purge. At start, the app deletes a work directory that has no job row and no marker.

### checkpoint.json

`checkpoint.json` version 1 has the keys of 0.1.0. They are `version`, `source`, `signature`, `model`, `speakers`, `recognition`, `encoder`, `diarizer`, `speakerPrefix`, `speakerFailure`, `clipSamples`, `voiceClips`, `positionSamples`, `doneMs`, `durationMs` and `elapsedMs`.

The app writes version 2. Version 2 adds one key, `wordLog`, with `count` and `bytes`. The first `count` words of the transcript are in the first `bytes` bytes of `work/words.log`, and `recognition.chunks.words` holds only the words after them. `words.log` has one word on each line, as a compact JSON array: `["<speaker>",<startMs>,<endMs>,"<text>"]`. The app appends a word to the log when the word is settled: when it ends 10 s or more before the start of the open window. Thus the words do not make `checkpoint.json` larger as the recording continues. The speaker turns of the diarizer stay in `checkpoint.json`, at about 22 bytes for each turn, so the file still increases slowly. The app reads only version 2: version 1 came from 0.1.0 and early 0.2 development builds (coordination decision D51), and such a checkpoint does not resume. architecture.md section 3.5 gives the rules for a crash.

- `source` is the name of the audio file of the note, for example `capture.opus` or `document.opus`.
- `signature` is `length:mtime` of that file.
- `model` is the Hugging Face revision of the Parakeet export, and `speakers` is the SHA-256 of the diarizer model. A checkpoint of Parakeet TDT 0.6B v3 (0.2.0 and earlier) has another revision, so it does not resume with Parakeet Ultra.
- `diarizer.cache` holds at most 200000 floats.
- `diarizer.trackSamples` is optional. It is the end of the 16 kHz audio that the speaker cache has followed. The speakers can be ahead of the words, so a resumed job does not process that audio again. If the key is absent, the cache ends with the last completed speech window.
- `diarizer.speechWindows` is optional. It is `true` when `trackSamples` is present but a live recording found the first speakers with one call for each speech window. The provenance of the transcript then names both methods.

`CheckpointState.validate` compares these values with the note row. It also makes sure that `words.log` holds at least `wordLog.bytes` bytes. If a value is different, the job fails with `CHECKPOINT_MISMATCH` ("Saved progress no longer matches"). A golden `checkpoint.json` from a 0.1.0 device run is in `core/src/test/resources/checkpoint/`.

### names.json

`names.json` holds the draft speaker state of a running or paused job. The members of 0.1.0 are `labels`, `merges`, `remembered`, `automatic` and `generation`. 0.2 adds two optional members:

```json
"live":     { "<speakerId>": { "voice": "<voiceId>", "score": 0.61, "state": "SUGGESTED" } },
"rejected": { "<speakerId>": ["<voiceId>", "..."] }
```

`live` is the latest live match for each speaker. `rejected` lists the voices that the user answered "Not X" to. The codec reads a missing member as empty. It writes a member only when it is not empty. The file is internal, and the app never exports it.

### sealed.opus and the marker

The job never writes `document.opus`. At the end, it seals the document into `work/sealed.opus`, reads it again to make sure that it is correct, and then writes the marker `work/sealed`.

Adopt installs the sealed document in this order:

1. It renames `work/sealed.opus` over `document.opus` and syncs the directory.
2. It updates the note row and the cache rows in one Room transaction.
3. It deletes the previous `capture.*` or `source.*` file.
4. It deletes `work/`.

If the process stops before the marker exists, the old audio stays as it was. If the marker exists, the next start finishes adopt. If `sealed.opus` does not read correctly, the next start deletes the marker and the file.

## Voices

`voices/` holds voiceprints and voice matches. A voiceprint is biometric data. It never goes into a shared document or export. Committed saved voices travel with enabled Android transfer; temporary voiceprint updates are excluded.

- `people.json` holds the saved people: their names, embeddings, counts and optional save-order `colourIndex`. New people get a stored slot; existing slots survive edits and sorting. An optional top-level `nextColourIndex` counter advances for each new saved person, survives deletion (including removing a final print), and resets only with Forget everyone. Older files initialise missing slots from `createdAt`, with file order breaking equal-clock ties, and persist those slots at the next explicit write.
- `generation` holds an integer. "Forget everyone" first increases it, then deletes all other files under `voices/`.
- `notes/<id>.json` holds the voiceprints and matches of a sealed note. Its keys are `<variantId>/<speakerId>`.
- `pending/<id>.json` holds the final voiceprints and matches of a sealed job before adopt. It has the same codec and the generation of the time when the job sealed.

At adopt, the app compares the generation in the pending file with the current value. If they are equal, it merges the file into `notes/<id>.json` and drops the matches to voices that no longer exist. If they are different, it deletes the pending file and does not merge it. Thus a job that ends after "Forget" or "Forget everyone" cannot bring a voice back.

A voice file can have a `version` that is newer than the codec. The app then reads the file but does not change it. Only a file that is not valid JSON gets the name `.corrupt-<epoch>`.

## The portable document

The specification of the format is `SPEC.md` and the `spec/` directory in the `third_party/zirmeto-format` submodule. The submodule is pinned to the revision that this app conforms to. The [zirmeto-format repository](https://github.com/codemyriad/zirmeto-format) and a sibling `../zirmeto-format` checkout can hold a newer revision.

A Zirmeto document is an Ogg Opus file at 48 kHz. Any audio player plays it. The OpusTags header holds two layers of metadata:

- Plain tags, for example `TITLE`, `CASSINI_SPEAKER_COUNT` and `CASSINI_MEETING_ID`.
- A JSON manifest (`application/vnd.cassini.portable-meeting+json`) and the transcript bodies (`application/vnd.cassini.transcript-words+json`, format `cassini.words.v1`). They are compressed and split across numbered tags.

Speaker records can carry the optional `colourIndex` hint (L-41): a zero-based safe JSON integer (`0..9007199254740991`) in original first-speech order, including speakers not named yet. First speech means the earliest start time per speaker, with word-file order breaking ties; transcript items themselves keep their canonical turn order. New seals store it, draft merges keep the target's original slot, and later naming, merging or transcript variants retain valid stored slots. Missing legacy slots come from the first readable variant, with manifest order as a fallback when no body can be read. Reads and imports never rewrite a file; a later explicit document edit persists missing slots. Malformed hints are nonfatal: strings, fractions and out-of-range values use a derived fallback and are repaired on a later explicit speaker/transcript write. Valid slots retain their full precision. Fresh-run speaker IDs carry a known note-local or unambiguous saved-voice identity’s slot; a first separation of an undifferentiated transcript starts at zero, and unmatched speakers otherwise append slots before draft merges. This metadata is independent of the renderer's palette and assignment policy.

### Background voices

A speaker can be marked as a background voice: a voice the microphone picked up that is not part of the conversation (zirmeto-ux D112 / L-86, `meeting.schema.json` `speakers[].background`). The flag is `background: true`; absent means not a background voice, and switching it off removes the key, never `false`. The label, `colourIndex`, the merges and the transcript bodies stay as they are, so switching back restores the speaker as it was. The Name a speaker sheet writes the flag, with the names, in one document edit (`ZirmetoDocument.relabel`); no voiceprint is enrolled for a background voice.

Android stores the flag on the manifest speaker record, beside `colourIndex`. This differs from the desktop and the other apps, which read it from `x["codemyriad.io"].meeting.speakers` (`library-v2/MAPPING.md`): Android has no `meeting.json` and never creates `x["codemyriad.io"]`, because the desktop validates that object against `x-schema.json` before an edit and a partial one would break it. When a file already carries `x["codemyriad.io"]` at schema 1 and lists the speaker there, Android writes the flag in both places, and on reading that shared copy wins for every speaker it lists (`SpeakerBackground`). The zirmeto-ux round-trip vector `background-voice.opus` is in `core/src/test/resources/cross-app/`.

A background voice stays in the manifest `speakers[]` with its label, and `CASSINI_SPEAKER_COUNT` does not change. Android leaves it out of the names under the meeting title, the speaker count of the Library row, the speaker filter, Library search, find in the transcript, the preview and the TXT, Markdown, SRT and VTT exports. Its turns fold into "{n} background voices hidden" in the transcript. Playback, the timeline, the audio and the `.opus` copy keep everything.

Each transcription adds a transcript version (a variant). The document keeps the earlier versions. "Save a copy" copies the document byte for byte, together with the versions, extensions and attachments that Android does not use.

The version you choose in the Versions sheet, a merge undone included, is written into the document: its descriptor gets `default: true`, the earlier default gets `false`, and `CASSINI_TRANSCRIPT_DEFAULT` names it (`ZirmetoDocument.setDefault`). The versions keep their order and their bodies, and the manifest is re-encoded with everything else unchanged, `x` included. Every Zirmeto reader opens the file, and any copy of it, on that version (coordination D53.3; the shared vector `two-versions-default-switched.opus` in `core/src/test/resources/cross-app/`). iOS instead appends the chosen version again as a new last version at export; both follow the selection rule of the format. Two cases keep the choice in Room only, as the version this phone shows: a document that is not OK, which Android never rewrites, and a note with a job row, whose document is the job's audio source (the job's new version becomes the default when it is adopted).

`core/src/test/resources/cross-app/android-written-v1.opus` is the shared cross-app vector of a note as Android writes it (coordination `ux-draft/cross-app-vectors`, with `expected.json`). The engine test `AndroidWrittenVectorTest` made it once with the app's own writers, over the CC0 conformance audio `002-plain-audio.opus` with its tags removed: a transcription with two diarized speakers labelled "Voce 1" and "Voce 2", a speaker merge as the default version, and a rename to "Anna". It runs again only with `ZIRMETO_WRITE_VECTOR=<file>`, and each run gives other bytes (a fresh meeting id, version id and times). It carries the deviations the other apps must accept: indented JSON bodies, no DATE tag, `und` on every version, run-scoped speaker ids, and float-widened numbers in the diarization provenance. `core/.../AndroidWrittenVectorTest` pins its SHA-256 and facts, so Android keeps reading what it wrote.

Transcribe again on a document with stale audio, invalid metadata or an unreadable file seals a fresh document. The fresh manifest carries the `x` of the old one verbatim when the old manifest can be read, notes from the desktop included (coordination D53.2). The old versions do not carry over, because they belong to other audio.

The recognition step of the provenance names the speech model as `<id> <precision>`. The `model` of a new version is `moondream/parakeet-ultra INT8`. A version of 0.2.0 or earlier (development builds only) has `nvidia/parakeet-tdt-0.6b-v3 INT8`. Document info shows "Parakeet Ultra, INT8" for this build's id and any other id as it is. The `engine` stays `Parakeet TDT` (the architecture of both models). The `version` gives `sherpa-onnx 1.13.7; model revision <revision>`. From the version that downloads its models from `dist.gocassini.com`, the revision is the source SHA-256 of `parakeet-ultra-0.6b-int8-v2` on that host (`50c15b94…`); 0.3.0 wrote the Hugging Face revision of the tpmaerk conversion (`b86784a3…`). The `model` stays `moondream/parakeet-ultra INT8`: it is the same model in another conversion. The format does not restrict these strings. The desktop app writes its own ids, for example `parakeet-tdt-0.6b-v3-int8`.

Parakeet does not identify the language, so the Android producer writes `language: "und"` (BCP 47 "undetermined"), the same in the word body, the descriptor and the provenance, as the other Zirmeto apps do for a run that does not identify the language (coordination D53.2). Files from earlier versions have `""`, or no `language` key in the body; they still open. Document info and the Versions sheet show no language for `und` or `""`. The Android producer also writes these extension keys in the provenance of a version: `x-inferenceMs`, `x-segmentation`, `x-resumedFromMs`, `x-speakerDiarization`, `x-incrementalDiarization`, `x-speakerMerges`, `x-speakerAssignmentEditedBy` (the value `"user"`, written together with `x-speakerMerges`), `x-speakerIdentification`, `x-derivedFromTranscript` and `x-sourceAttribution`. `x-inferenceMs` is the wall time of recognition. With Parakeet the speakers may be found during that time and share its cores, so it can be longer although the whole job is shorter. Do not add it to the time in `x-speakerDiarization`.

The format code keeps four known differences from the specification, because the pinned vectors and gocassini agree with the current behavior:

- A warning makes a document unverified.
- The transcript bodies are JSON with indentation.
- The document has no `DATE` tag.
- The signature of a source that is not a file is `null:null`.

## A start the person set (D112)

"Set date and time" (zirmeto-ux D112, L-87) gives a meeting the start the person chose, RFC 3339 with their UTC
offset on that day, seconds floored (`2026-11-23T14:36:00+01:00`). It wins over every other start (zirmeto-ux
`LIBRARY-RULES` R6.2): Library day groups and order, the line under the title, Search date filters and the TXT and
Markdown exports all use it. The import or copy time is never stored as the start; the imported file's last-saved
time only prefills the sheet.

Room `notes.started_at` holds it at once and orders the note by it (`created_at`). An OK document with no job row
gets it in the same pass as a rename (`DocumentRepository.writeStart`); otherwise the adopt after the job, the startup
pass beside `retitleDirty` or "Save a copy" writes it. The write (`ZirmetoDocument.withStartedAt`) sets these, and
keeps `createdAtUtc`, the meeting id, the title, the audio and every transcript body:

- manifest `meeting.startedAt` (format amendment A4) and the `DATE` tag: the start with its offset;
- manifest `meeting.recordedAtUtc` and `CASSINI_RECORDED_AT_UTC`: the same instant, which the pinned reader takes first;
- manifest `meeting.recordedAtLocal` and `CASSINI_RECORDED_AT_LOCAL`: its wall-clock part (the person knows the zone);
- `x["codemyriad.io"].meeting.startedAt` and `startedAtSource: "user"` when the file already carries that Library v2
  object (a file from GNOME, the Mac or iOS). Android keeps no Library v2 session, so it never creates the object;
  the other apps read `meeting.startedAt` from an Android file (MAPPING.md reader order). This is a known
  difference from the desktop writer.

The file is never renamed. A document that is not OK keeps the start in Room only, like a title. Reading, Android
takes a user `startedAt` in `x["codemyriad.io"]` first, then `meeting.startedAt`, then the D95 order
([`recorded-at.md`](recorded-at.md)); a file whose `x["codemyriad.io"].namePrefixSource` is `import-time` has no
known start unless the person set one, so its legacy publish-time `DATE`, `meeting.startedAt` and `recordedAtLocal`
are ignored. `third_party/zirmeto-ux/vectors/library-vectors/round-trip/` pins the shared vectors of D-1171.

## Exports

The Note actions sheet has three export rows. Each export uses the selected version and the labels that the file stores, verbatim, whatever language wrote them (D47): an Italian "Voce 2" stays "Voce 2" under an English UI. Only a speaker with no stored label (missing, blank or the raw id) gets "Speaker N" in the UI language, numbered by first-speaking order (D53.3); the raw id is never written. A text file is UTF-8 without a BOM, with `\n` line ends and one `\n` at the end.

| Export | Extension and type | Content |
|---|---|---|
| Zirmeto document | `.opus`, `audio/ogg` | The sealed document, byte for byte |
| Audio file | `.opus`, `.m4a` or the import extension | The audio of a note without a transcript, byte for byte |
| Transcript as text | `.txt`, `text/plain` | The title, a subtitle and the turns |
| Markdown | `.md`, `text/markdown` | S-5 localized headings/date, D84 reading turns and D13 personal notes |
| Subtitles | `.srt` (`application/x-subrip`) or `.vtt` (`text/vtt`) | Timed cues |

The `:core` package `io.codemyriad.zirmeto.core.export` writes the text exports. [`design/features.md`](design/features.md), section 9, gives all the rules.

### ZIP transfer

Bulk export writes a stored ZIP, one locked audio snapshot at a time. It copies the complete stored document,
including its transcript, even when a new transcription is queued or failed. Plain notes keep their original
format. Live captures and notes without an audio file are not export choices; a partial encoder output in
`work/` does not replace the stored source.

Import validates and stages every member before it publishes any note. The 2,000-entry, 20 GB expanded-size and
100:1 completed-entry ratio limits also cover unsupported files and AppleDouble sidecars. An archive with no
supported audio is reported as empty only after these checks. Directory entries must have zero size and CRC, and a valid empty stored or deflated stream; corrupt or
trailing data and other methods refuse the archive. The actual ratio is checked on decoder failure too, so a
corrupt tail cannot hide a bomb behind a padded declared size. Unsafe
paths, encryption and differing local/central compression methods refuse the whole archive. Accepted entries
use the same transactional digest deduplication as single-file imports; a refused archive never rolls back notes.

### TXT

```
Title of the note
8 Oct 2026, 15:10 · 23:50 · 3 speakers

[00:00] Anna
Words of the first turn.

[00:12] Luca
Words of the second turn.
```

A turn is a run of words of one speaker. The clock is `mm:ss` for a note of less than 1 hour, else `h:mm:ss`. If the version has only one speaker, the turn line has only the clock. If the version has no words, the file has the title, the subtitle and a blank line. Then a line tells that there are no words.

### SRT and VTT

The app makes the cues from the words. It starts a new cue at these points:

- The speaker changes.
- The gap after the previous word is 1500 ms or more.
- The cue becomes longer than 6000 ms.
- The cue text becomes longer than 84 characters.
- The previous word ends a sentence and the cue is 1500 ms or longer.

A cue lasts at least 1000 ms, but not into the next cue of the same speaker. A line has at most 42 characters, and a cue has at most two lines.

- SRT: the cues are numbered from 1. With two or more speakers, the first cue and each cue after a speaker change start with `Label: `. SRT has no markup.
- VTT: the file starts with `WEBVTT`. With two or more speakers, each cue is `<v Label>text</v>`. The writer escapes `&`, `<` and `>`.

### File names

`ExportNames.file` makes the file name from the title. It replaces `/ \ : * ? " < > |` and control characters with `_`, and it joins runs of white space. Then it removes dots and spaces at the ends and cuts the name at 100 UTF-16 units. If the result is empty, the name is "Zirmeto note".

## Differences from gocassini

| Subject | gocassini | Android |
|---|---|---|
| Speakers | The names come from the call signaling. There is no voice analysis. | Sortformer finds the speakers in the audio. CAM++ voiceprints on the phone give the names. |
| Speaker IDs | Made from the name | `diar_<uuid>_N` |
| Rename of a speaker | No annotation operation | The app seals the document again with the new `label` |
| VTT cues | `WriteCaptionsVTT` writes one cue for each segment, as `<Label> text` | One cue for a short run of words of one speaker, as `<v Label>text</v>` |
| VTT timing | Segment times | Word times, with the break rules of this file |
| Text export | The desktop writes no TXT file. The web viewer gives Markdown: `# Title`, then `**Label** [clock]` and the paragraph for each row. | Plain text with `[clock] Label` lines (see [TXT](#txt)) |
| SRT | No SRT writer | SRT with `Label: ` at a speaker change |

Both programs read and write the same portable document. A word-body export of either program cannot replace the document.

## Recording identity (D124)

For verified imports, try the Zirmeto family first and fall back to the legacy family
as a unit. Never borrow chunks from another family. The v1 schema, MIME identifiers,
hash domain and extension namespaces stay fixed. Edits discard unknown reserved tags
and competing families while retaining ordinary comments and referenced transcript data.
Keep the legacy write prefix until Chris confirms that all readers and writers pass
the shared recordings. The three identity fixtures exercise this transition.
