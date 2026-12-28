# Recorder sync

This document describes how Zirmeto for Android works with the Zirmeto voice recorder (open firmware, Bluetooth phone
mode). Zirmeto copies the recordings from the recorder into new notes, transcribes them on the phone, and sends each
transcript back to the recorder. The recorder shows the transcript during playback.

The user interface is plain for now. Its strings are in English only (`app/src/main/res/values/recorder.xml`,
`TODO(i18n)`).

## Where the code is

| Module | Package or file | Content |
|---|---|---|
| `:core` | `core.recorder` | The XREC protocol: CRC, HMAC authentication, the line codec, lossless `XREZ` decompression (`XrecZCodec`), the blocking `XrecClient`, `StreamXrecInput` and the CWX1 encoder. |
| `:core` | `src/testFixtures` | `FakeRecorder` (the recorder's XREC state machine behind pipes), `XrecZTestEncoder` (`XREZ` test encoder), and `CwxReader` (the checks of the recorder's CWX reader). The `:core` and `:app` tests use them. |
| `:app-logic` | `recorder/SyncPlanner.kt`, `recorder/RecorderPolicies.kt` | What a sync downloads and uploads, the clock tolerance, the "Auto sync" waits, the 2-minute poll while the recorder records, and the waits of a transcript that goes at once. |
| `:data` | `data.recorder.RecorderStore` | The binding and the sync state, in `recorder/recorder.json` under the app root. |
| `:app` | `recorder/` | `RecorderSync` (the engine), its ports, the Bluetooth, Keystore and library adapters, `RecorderRunner`, `RecorderAutoSync`, `RecorderTranscriptPush`, `RecorderSyncService`, and the Recorder screen. |

`AppGraph.recorder` makes the parts. The app makes it when it is visible for the first time, and "Auto sync" and the
transcript push start then, but only while "Voice recorder" is on (see below).

## Experimental features (D-1178)

The recorder integration is an experimental feature. Settings shows neither "Experimental features" nor the Recorder
row until the version line in Settings › About has been tapped eight times in a row (each tap within 3 s of the last;
taps 5 to 7 count down, the eighth unlocks). Settings › Experimental features then has:

- **Voice recorder**, off after the unlock. On, the page shows the Recorder row, which opens the Recorder screen.
- **Experimental features**, which turns every experimental feature off and hides the page from the map again.

The two choices are `experimental.unlocked` and `experimental.voiceRecorder` in `settings.preferences_pb`
(`SettingsRepository.experimentalChoices`). While "Voice recorder" is off (`AppGraph.recorderEnabled` false):

- the Library and Settings never read `AppGraph.recorder`, so the feature is not created, and the Library shows no
  recorder banner;
- `RecorderBluetoothReceiver` and `RecorderCompanionService` ignore their wakeups (`AppGraph.enabledRecorder`);
- turning it off while the app runs calls `RecorderFeature.stop`: "Auto sync" and the transcript push end and the
  companion presence observation stops. `recorder/recorder.json` (binding, sync history) and the imported notes stay,
  and turning it on again resumes them. A sync already running finishes.

Upgrade: once per install, before the first read of the switch, an install whose `recorder/recorder.json` has a
binding gets both choices on (`experimental.recorderMigrated` records that the check ran), so a paired recorder keeps
syncing after the update.

## The recorder

- The recorder's radio is on only while the user has it in Bluetooth phone mode (Home, BT, ENTER; on some builds a
  choice screen follows: select Phone). In other modes, a connection fails. The app expects this and stays quiet.
- Existing firmware advertises `Cassini_XX`. Future firmware can advertise `Zirmeto_XX`.
  The XREC server is the Serial Port Profile service (UUID
  `00001101-0000-1000-8000-00805F9B34FB`, RFCOMM channel 1). It accepts only a secure link with an authenticated
  (MITM) bond.
- ENTER on the Bluetooth screen opens a pairing window of 60 seconds. The recorder then shows a 6-digit PIN.
- The recorder accepts one link at a time. It does not disconnect an idle link.

## Binding

1. The user opens Settings, Recorder, and pushes "Bind recorder". The screen tells the user to press ENTER on the
   recorder.
2. "Find recorder" opens the companion device chooser of Android (`CompanionDeviceManager`). The
   chooser needs no scan permission and no location permission. Without the chooser, the screen lists the bonded
   devices. Both paths accept the same names (`(?:Cassini|Zirmeto)_.*`). The user can pair the recorder in the
   Bluetooth settings of Android first.
3. If the phone has no bond with the recorder, the app calls `createBond()`. Android shows its pairing dialog, and the
   user pushes Pair. The recorder accepts inside its pairing window. The app follows `ACTION_BOND_STATE_CHANGED`: a
   refusal ends the wait at once, and a bond that does not start within 5 seconds is a failure. The wait ends after 60
   seconds.
   If the phone had a bond already and the recorder refuses the link, the recorder lost its side of the bond (a reset,
   new firmware). The screen then tells the user to forget the recorder in the Bluetooth settings of Android and to
   bind again, with a button to these settings.
4. The app opens the secure RFCOMM socket and sends `PING`. The reply must have `pair=1` (the window is open).
5. The user types the PIN. The app makes a random 32-byte key (`SecureRandom`) and sends `PAIR,<pin>,<key>`. After a
   wrong PIN, the app asks again. After five wrong PINs, the recorder closes the window.
6. The app encrypts the key with an AES-256-GCM key of the Android Keystore (on the IO dispatcher) and stores only the
   encrypted form. The app never logs a key. A new binding also clears an earlier "firmware too old" result. Then it
   starts a sync.
7. A binding on a phone that has no record of the recorder (a new phone, a new install, cleared app data: the record
   is not in backups) does not copy the recordings that already have their transcript (`.cwx`) on the recorder. The
   first sync after it records each listed `.wav` that has its sidecar next to it as synced, without a note
   (`SyncBaseline.baseline`, D-1248), and downloads only the others; the recorder's firmware counts the same files as
   synced. These records are not rows of the Recorder screen. A recording made later syncs as usual, and a record
   whose sidecar leaves the recorder (deleted, or a wiped card that reuses the name) no longer holds that file back.
   There is no way yet to fetch these older recordings on request.

"Forget recorder" removes the binding and the key, deletes the Keystore key that wraps it and the `.part` files of
stopped downloads (cache `recorder/`), and ends the companion association. The record of the copied recordings stays,
so a recorder that is bound again does not give the same notes again. A Keystore key that can no longer encrypt
(invalidated) is replaced at the next binding.

## A sync

One sync runs at a time (a `Mutex`). A sync does these steps:

1. Connect, then `CHAL` and `AUTH` with the stored key. If the recorder replies `ERR,AUTH` or `ERR,UNBOUND` (for
   example, a different phone bound it), the app shows "Bind again" and stops all syncs until the user binds again.
2. `STAT`, `LS`, `STAT`. A recording that starts during `LS` is in the second `STAT`, so its growing file is never
   planned. A recording that stops or splits during `LS` (the two `STAT`s differ: it ran at the first and not at the
   second, or with another `rec_idx`) can leave its file in the listing with a size that is not its final one: the app
   lists again (at most 3 times; a recording that still keeps changing is planned as if the setting were off). While the recorder records (media 33), no download starts, unless "Sync while the recorder
   records" is on and the firmware can do it (see "While the recorder records" below). Before each download after the
   first, the app sends `STAT` again, and stops the downloads if a recording started; it does not when the setting is
   on and the firmware names its active file.
3. `RTC`. If the recorder's clock is more than 5 seconds from the phone's local time, the app sets it. While the
   recorder records, the app neither reads nor sets the clock (the firmware would not apply it); the next sync does.
4. `SyncPlanner` decides. The sync identity of a recording is its name and size. A recording with the same
   name and a different size is a new recording (the recorder numbers from 1 again after a card format). The app also
   keeps the SHA-256 of the first 4 KiB of each recording. When the listing has a copied recording but not its
   sidecar, although the app sent one or has one to send, the app downloads the first 4 KiB again and compares them.
   A different file (a new recording with the same name and size after a card format) is a new recording: the app
   copies it, and does not send the old transcript to it. When those 4 KiB cannot be read now (for example
   `ERR,SDIO`), no transcript goes to that recording in this sync; the next sync compares again.
5. For each new `.wav` file larger than 44 bytes: when `PONG` advertises `getz=1`, `+XREC:GETZ` downloads it in 256 KiB logical windows (`XrecLimits.GETZ_WINDOW`, 1024-byte `XREZ` v1 blocks, lossless DPCM+Golomb-Rice / `CONST` for 16-bit PCM WAV data) and decodes each frame back to standard 16-bit PCM after checking both the wire CRC-16 and uncompressed PCM CRC-16 (`XrecZCodec`), writing exact `.wav` bytes into the cache (`recorder/<address>/<name>.part`). Otherwise `GETS` asks for a 64 KiB window (open_fw takes any total and paces the frames through its TX ring), so the link does not wait for a round trip every 3840 bytes. The stock firmware (`pen133` in the `PONG` firmware field) keeps the 3840-byte window; repeated failures on two consecutive windows fall back from `GETZ` to `64 KiB` `GETS` (and from `64 KiB` `GETS` to `3840 B`). The client checks the offset, request ID/mode, and CRC of each frame, and asks again from the last good offset after an error: for `GETZ` it sends `+XREC:GETZ,STOP,<reqId>` before draining, otherwise it drains the rest of the failed window until the link is quiet (at most `drainMillis` plus the window drain time at 8 KiB/s), then skips frames of the old window that still arrive after the next request. A short frame is not the end (the device clips frames to its MTU, and `GETZ` emits a zero-length `END` frame at EOF); the end is the listed size, and an empty frame at the expected offset means the file is shorter than listed. Each finished download logs its bytes, time, KB/s, retries, request count, and (for compressed `GETZ`) wire bytes/ratio/rate at INFO with the tag `Recorder`; the Recorder screen shows the speed of the last sync ("Downloaded: 2 (102 KB/s)").
   The `.part` file is written through a 64 KiB buffer, flushed before `fd.sync()` and before a stopped download
   stores its length. A download that stops (a lost link, process death) continues from the length of the `.part`
   file at the next sync. Then the app imports the file (`ImportRepository.import`, title = the file name without `.wav`) and asks
   for a transcription (`ProcessingCoordinator.transcribe`, origin AUTOMATIC). Without model consent, the note waits
   for consent, as a recording does. The app asks for the transcription before it writes the state. If the sync stopped
   between the import and that request, the next import finds the note (same bytes), and the app asks then, when the
   note has no transcript and no job. The app writes the state after each file.
   - A lost link or a timeout ends the sync. Another download failure (a card error, bad frames after all retries)
     skips the file: the other files and the transcripts still go, and the next sync tries the file again.
   - A file that changed or went after `LS` is skipped; the next `LS` decides.
   - `PING` and `STAT` do not end a `GETS` window that still streams (only `LS`, `PUT` or another `GETS` do). After
     a download that needed retries, and before a download failure after all retries, the app sends a 1-byte `GETS`
     at the end of the file (which replaces the window and answers one empty frame) and then `PING`, so no frame of
     the old window reaches the next command or file.
   - Names on the card are case-insensitive (exFAT): the app matches a listed recording, a record and a stopped
     download by name without case.
   - An import refused for lack of space or a save error keeps the downloaded file, and the next sync imports it
     again without a download. Another refusal (for example a WAV that is not 16-bit PCM) is final.
   - At the end of a sync, the app deletes the `.part` files that no stopped download continues.
6. Starting with the newest copied recording, for each one that is still on the recorder and whose note has a finished transcript: the app makes the
   CWX1 sidecar from the shown variant (the words, the note title, the audio duration, and the speaker labels and
   colours as the Note screen shows them, in the colours of the dark theme). It uploads the sidecar with
   `PUT ...,REC,<stem>.cwx:` and commits it with `PUTEND`. The first chunk is 64 bytes (the CWX header), the others
   600 bytes. The version includes the variant ID and a hash of the CWX1 bytes.
   - With `cwr=1` in PONG, the phone appends a CWR1 rendering to nonempty transcripts. Android lays out and
     rasterizes the original words as antialiased 150 × 16 rows. The recorder applies its colours and word highlights.
     Each row has timed visual spans, a compressed 2-bit mask and a seek index entry. The firmware repository
     documents the wire format in `docs/CWR1.md`. Only actual uploads run the renderer. The version hash includes
     the format marker and original text because CWX1 shortens long tokens and normalizes punctuation.
     The last negotiated capability is saved for offline pending-upload checks. A firmware capability change
     refreshes eligible linked transcripts on the next sync. Empty transcripts and older recorders keep plain CWX1.
   - After a lost reply or a refused header, the app sends `\r+XREC:PING\r` and drops all replies up to the `PONG`.
     Old firmware reads the payload of a refused header as command lines; the short first chunk keeps that payload
     small.
   - A lost `PUTEND` reply: the app sends `PUTEND` again (the new firmware answers it again). An answer `ERR,NOPUT`
     (older firmware) is checked with `LS`: the sidecar must be there with its size.
   - `ERR,NOENT` (the recording went), `ERR,NAME`, `ERR,SDIO` or `ERR,NOSD` skip this sidecar; the others still go.
     The app does not send a version again that the recorder refused with `ERR,NAME`.
7. If the recorder refuses the `REC` target (`ERR,ARG` or `ERR,UNSUP`), its firmware is too old. The app tells it,
   and asks again after one day, or at once when the firmware name in `PING` changes. The new firmware keeps the name
   `openfw_v5`, so the daily try is what finds it.

A call to the recorder that makes no progress for 60 seconds closes the link (a watchdog): reads time out by
themselves, but a blocked socket write does not. A cancelled sync closes the link too.

The app does not delete recordings from the recorder (`TODO(recorder-sync)` in `RecorderSync`).

## While the recorder records

The recorder firmware of branch `feat/bt-sync-rec-hardening` (open_fw, `docs/XREC_PROTOCOL.md` section 5.5 in the
firmware repository, design `docs/BT_SYNC_SPEED_AND_RECORDING.md` stage S4) can move finished recordings while it
records. The recording always wins: the firmware paces the transfers and refuses what could disturb it. The app's side:

- **Detection.** Such a firmware appends two numeric fields to `STAT`: `rec_idx` (the `NNNN` of the `REC_NNNN.wav` it
  records, 0 = none) and `pace_ms` (0 when it does not record; about 342 ms during a mono recording; 30000 during a
  stereo recording). The app reads the first 8 fields as numbers and fields 9 and 10 when they are numbers
  (`XrecReply.Status.recordingIndex`, `paceMillis`). Without field 9 (older open_fw), nothing changes: every download
  waits while `media` is 33.
- **The setting.** "Sync while the recorder records" on the Recorder screen, **off by default**
  (`RecorderSettings.syncWhileRecording`). Off: the old rule (no download while the recorder records). On: the
  firmware decides whether it can.
- **Downloads.** With the setting on, a recording in progress (`media` 33), `rec_idx` > 0 and `pace_ms` up to 10 s,
  `SyncPlanner` downloads the finished recordings and skips only `REC_<rec_idx>.wav` (`SkipReason.ACTIVE`). Only that
  file: the listing lies between two `STAT`s with the same `rec_idx`, so no other listed file grows, and after
  `REC_9999.wav` the firmware numbers a new recording from the lowest free number, so finished recordings can have
  higher numbers. A stereo recording (`pace_ms` 30000) allows no transfer (mono only, decision 5
  of the design): all downloads wait, as before. While the recorder records, each `GETS` asks for 16 KiB
  (`XrecLimits.RECORDING_GETS_WINDOW`), and `pace_ms` is the shortest interval between the starts of two windows: the
  firmware paces the frames itself (about 48 KB/s), so the client sends the next `GETS` as soon as a window is complete
  when it took that long, and adds no pause after a window (the firmware's burst allowance is only 2 KiB: a pause after
  each window would halve the rate, below the 32 KB/s that a mono recording makes).
- **`ERR,BUSY`.** The firmware refuses the file it records. A download that gets `BUSY` (a recording started after
  `STAT`) is skipped for this sync; its `.part` file goes, and the next sync lists it again.
- **`ERR,LATER,<ms>`** to a `GETS` or in place of a frame means a stereo recording, which allows no transfer until it
  ends: the bytes so far stay in the `.part` file, and the file and the rest of the downloads wait for a later sync
  (`skipped`, not `failed`) at once. The app does not wait on the open link: a connected link polls the radio all the
  time, next to the recording microphone. The stopped download resumes from the `.part` file.
- **Transcripts.** The firmware takes no card write while it records: `PUT` and `PUTEND` answer `ERR,LATER` (the
  payload of a refused chunk is discarded, not read as commands). When `STAT` shows a recording and names its file, the
  app does not try: the transcripts wait (`SyncOutcome.Done.deferredUploads`). A `LATER` during an upload (a recording
  that started meanwhile) ends the uploads of this sync the same way. A waiting transcript is not a failure: its record
  keeps no failure. With "Sync while the recorder records" on, the transcript push tries again after 2 minutes, at most
  60 times in a row (about 2 hours), unless "Auto sync" is on: then its syncs send the transcript, and the push stops,
  so that no second loop calls the recorder. With the setting off, the push ends: no sync calls the recorder while it
  records for a transcript, which goes with the next sync or the next transcript.
- **Poll.** With "Auto sync" on, a sync that ran during a recording with the setting on and ended with files waiting
  for it (the active file, a deferred download or transcript) sets `SyncOutcome.Done.recordingPoll`. The next attempt
  then comes after a fixed 2 minutes (`RecordingPoll`), without the idle doubling, for at most 60 attempts in a row
  (about 2 hours); then the usual waits of `AutoSyncBackoff` apply. A failed attempt keeps the failure waits. The sync
  disconnects when it is done, as always: no link stays open between polls.

Stage S5 ("just works" background sync): when automatic sync is enabled on the recorder, finishing a recording brings
up Bluetooth in the background and sends an outbound SDP poke to the bonded phone. Android wakes
`RecorderCompanionService` (or `RecorderBluetoothReceiver` on `ACTION_ACL_CONNECTED`), which starts a sync, imports and
transcribes the new recordings (including 0-word `"No speech"` sidecars), pushes their `.cwx` sidecars back, and ends
with `+XREC:SYNC,0` so the recorder shuts down Bluetooth and powers off cleanly when idle. Binding enables "Auto sync"
by default and registers companion device presence observation (`REQUEST_COMPANION_RUN_IN_BACKGROUND`).

### Live transcript (D-1275)

While a `live=1` firmware records and the app streams the recording (`RecorderLiveTailer`), the Recorder screen shows
**Live transcript**. It opens `RecorderLiveKey`, a screen laid out as the meeting while it is transcribed: the live
status and the recorder's time in the header, "From {recorder}", then the draft turns (the last 2 s of words lighter,
as the job's draft draws them), following the newest words while the end is on screen. It has no Pause or Stop: the
recorder records, and the hint says to stop it there. The screen is reached only from the Recorder screen, so "Voice
recorder" (D-1178) gates it.

- `RecorderLiveBoard` (in `RecorderSync.Parts.live`, read as `RecorderSync.live`) holds the live recording:
  `RECORDING` (with the recorder's `STAT` time and `linked` false while the link is down), `SAVING` (the recorder
  stopped: the rest is copied and imported) and `SAVED` (with the note). The tailer writes the phases; the live
  precompute writes the words through `RecorderLibrary.openLivePrecompute(onWords)`, from the provisional words of
  each `Parakeet.Progress`. A precompute that restarts from its checkpoint reports less first: the board ignores words
  older than those it has, so the transcript never shrinks on screen.
- The Bluetooth and phone mic previews share `LivePrecomputePipeline` in `:engine`. On API 29+ in the foreground, CAM++ can name a speaker after 4 seconds of clean clips when automatic naming is enabled and at least 384 MiB is available. The preview updates earlier turns with the name. Below 384 MiB it keeps speaker numbers, and below 320 MiB it keeps only speech recognition. The existing low-memory, thermal and Battery Saver guards stop inference. At Stop the job resumes the last complete speaker checkpoint and checks current enrolments. It reuses an embedding only when its input clips match.
- The Bluetooth worker keeps one read-only handle on the growing WAV until the worker stops. It reads only complete
  PCM frames. It saves progress in `<file>.part.precompute/` and checks the WAV format and PCM slices before reuse.
  At import it prepares each work file in the destination directory, trims it to the checkpoint length when needed,
  syncs it and renames it atomically. The note gets its checkpoint only after all the files are in place.
- Each live recording has an id, and the board matches the recorder's address and the file name: the tailer writes by
  id, so a late word of a replaced recording changes nothing. The tailer starts a new id whenever it copies the file
  from its first byte (a new recording, or a reused `REC_NNNN.wav` whose bytes no longer match), and so does a later
  sync whose resume check finds the file replaced: its words and time start again.
- A dropped link or a temporary import failure keeps the words (`linked` false). A recording deleted on the recorder
  or refused by the import for good clears the board. A sync that finds the recorder not recording, while the board
  still shows the recording, keeps it as `SAVING` while its file waits on the recorder (listed, with its partial
  kept: a temporary import failure or a download not done), else clears it. The later sync that imports the rest
  marks it `SAVED`, so the meeting still opens.
- `RecorderLiveViewModel` builds the turns off the main thread with `NoteTranscripts.draft`, again only when the words
  or their labels or settled range change (not for each second of the timer), and keeps them when the recording ends. When the
  board says `SAVED`, it opens the note once; the meeting replaces the live screen, and its job continues from the
  installed `PRECOMPUTE` checkpoint, so the transcript does not start again from empty.

## What runs when

- "Sync now" (the visible Recorder screen): the app starts `RecorderSyncService` (foreground service type
  `connectedDevice`, notification on the LOW channel `recorder`, `VISIBILITY_PRIVATE`), then the sync runs in the
  application scope. The service starts only when a sync can connect (bound, key accepted, Bluetooth ready). The
  notification changes at most twice a second. The service stops when the sync ends.
- After a successful binding: a sync starts at once.
- "Auto sync": while it is on, a recorder is bound and the process lives, an attempt runs at once and then after a
  wait. The wait is 3 minutes after a sync that copied or sent a file, or 5 seconds when a link dropped mid-transfer
  after moving new bytes. After a sync with nothing to do, it doubles up
  to 15 minutes. After failed attempts without progress, it is 1 minute and doubles up to 15 minutes. An attempt starts the service
  only when the sync has files to move, so failed attempts and checks that find nothing show no notification. A
  failure of an attempt never stops the loop. Wake syncs triggered by companion presence or ACL connect report initial
  `+XREC:SYNC,<pending>` before downloading and resume promptly across transient mid-file link drops while bytes keep advancing.
- A new transcript goes to the recorder at once, also when "Auto sync" is off (`RecorderTranscriptPush`). When the
  note of a copied recording gets its finished transcript, an upload-only sync (`SyncMode.UPLOADS`) starts: it
  connects, authenticates, reads `STAT` and `LS`, and sends the sidecars that the recorder does not have. It does not
  download, so a transcript does not wait behind a long download. The next full sync copies the new recordings. The
  same check runs once when the push starts (the first time the app is visible, or after a binding), so a transcript
  that waited before the process ended goes too.
  - A transcript waits when the app has not sent its version, the recorder did not refuse it, its recording was in
    the last `LS` (each sync marks the records whose file is gone as `absent`) and has a sidecar name, and the
    recorder's firmware did not refuse transcripts in the last day (`RecorderSync.pendingUploads`, read without the
    recorder). So a transcript that no sync can send does not start attempts in each new process.
  - If a sync or a binding runs, the push waits for its end and tries again at once, without a failure. A full sync
    reads the transcripts again after its downloads, so a transcript that finished during a long download goes in the
    same session. A full sync ("Sync now", the sync after a binding, "Auto sync") waits for an upload-only sync
    instead of ending as busy.
  - If the recorder does not answer (it is not in Bluetooth phone mode), Bluetooth is off, or the sync stopped, the app
    tries again after 30 seconds. The wait doubles after each failure, up to 5 minutes (`TranscriptPushBackoff`).
  - The tries stop when no transcript waits, when a sync connected (what it did not send cannot go now: the recording
    went, or the recorder refused it), when only the user can make the sync possible (no permission, no Bluetooth,
    a refused key), after 25 failures in a row (about 1 h 50 min), or after 3 failed syncs in a row (a failure that
    comes back each time). A new transcript, a new process or a new binding starts them again; the next sync sends
    what waits. A note that loses its transcript does not stop the tries for the others.
  - The Recorder screen shows "Transcribed. Waiting for the recorder: put it in Bluetooth phone mode." for a transcript
    that waits, "Transcribed. The recording is no longer on the recorder." when its recording is gone, and "Transcript
    sent to the recorder" after the upload.
  - A new variant or a renamed speaker of a note that has a transcript already does not start a push; the next sync
    sends it.
- Android 12 and later refuse a foreground service start from the background. An app with a companion device (and
  `REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND`) is exempt. Without the exemption, the sync continues
  without the service while the process lives. The app does not use WorkManager.

## Permissions

| Permission | Why |
|---|---|
| `BLUETOOTH_CONNECT` (Android 12 and later, at run time) | Bond, connect, read the bonded devices. The Recorder screen asks for it. After a denial, the screen shows "App settings". |
| `BLUETOOTH`, `BLUETOOTH_ADMIN` (`maxSdkVersion 30`) | The same on Android 11 and earlier. |
| `FOREGROUND_SERVICE_CONNECTED_DEVICE` | The type of `RecorderSyncService`. |
| `REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE` | `startObservingDevicePresence` / `stopObservingDevicePresence` for background wakeups. |
| `REQUEST_COMPANION_RUN_IN_BACKGROUND` | Wakes `RecorderCompanionService` when the bound recorder connects over Bluetooth. |
| `REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND` | "Auto sync" with a companion device. |
| `RECEIVE_BOOT_COMPLETED` | Re-registers companion device presence observation after a phone reboot. |

The app does not ask for `BLUETOOTH_SCAN` or a location permission: it does not scan. Bluetooth and the companion
device chooser are optional features (`android:required="false"`).

## Tests

- `:core`: the protocol and the CWX encoder, against `FakeRecorder` and the golden files of the reference encoder.
- `:app-logic`: `SyncPlannerTest`, `RecorderPoliciesTest`.
- `:data`: `RecorderStoreTest`.
- `:core`: `FakeRecorder` models the firmware of branch fix/xrec-cwx-sidecar when `recordTarget` is true (the refused
  payload is discarded, `ERR,NOENT` for a sidecar without its recording, a repeated `PUTEND` is answered again, `DEL`
  of a recording deletes its sidecar, names are case-insensitive), and the older firmware when it is false.
- `:core`: `FakeRecorder` with `syncsWhileRecording` models the firmware of branch feat/bt-sync-rec-hardening while it
  records: `STAT` with `rec_idx` and `pace_ms`, `ERR,BUSY` for the newest `.wav` (the active file), `ERR,LATER,30000`
  for `DEL`, `PUT` and `PUTEND`, `OK,RTC,LATER`, the `GETS` rate cap, a stereo recording that answers `GETS` with
  `LATER`, and `laterAtFrame` (a `LATER` in place of a frame).
- `:app`: `RecorderSyncTest` (a new recording to import, transcription and sidecar upload, also after a speaker
  rename; resume after a lost link and after process death; a recording in progress or one that starts during the
  sync; a refused key; old firmware asked again after a day; a sidecar whose recording went; a refused sidecar name;
  an unreadable recording; a recording removed after `LS`; an import refused for lack of space; a sync that stopped
  before the transcription request; a reused name and size after a card format; a stalled link; a store that cannot
  be written; binding with a wrong PIN; a stale bond; a transcript that finishes during the downloads; a full sync
  that waits for an upload-only one; while the recorder records: the finished recordings go in 16 KiB windows and the
  active file waits, with LS between two STATs and no clock; a recording that stops or splits during LS is listed
  again; an older firmware and the setting off keep skipping everything; a `LATER` defers the downloads to the next
  sync at once, which continues from the `.part` file; a `BUSY` file is skipped; a transcript refused with `LATER`
  waits without a failure),
  `RecorderAutoSyncTest` (the 2-minute poll while the recorder records, and the usual waits with the setting off),
  `RecorderTranscriptPushTest` (a transcript held by a recording is tried every 2 minutes with the setting on and goes
  after it, is not polled with the setting off, or is left to "Auto sync"; a new transcript goes at once with "Auto sync" off and without
  a download; a transcript that waits at the start goes; an unreachable recorder is tried again with growing waits
  until it takes the transcript, and at most 25 times; a sync that fails each time is tried 3 times; a recording that
  left the recorder ends the push after one sync; a busy recorder is no failure and a full sync takes the new
  transcript; a note that loses its transcript does not stop the others; no attempt when no transcript waits), `RecorderLiveStreamingTest` (live chunk tailing while recording, stereo streaming, header refresh and PCM reuse after disconnect or stop, legacy-firmware waiting, and preempting checks or uploads for a new recording), `RecorderLiveRecoveryTest` (short recordings stopping during live locate, back-to-back recordings starting during transcript wait, temporary import failures preserving partials, post-stop transcript waiting, deleted live files clearing stale partials, and newest-first sidecar uploads), `RecorderTranscriptsTest`, `GraphRecorderLibraryTest` and `RecorderViewModelTest`. For the live transcript
  (D-1275): `RecorderLiveStreamingTest` (the board through a live sync: recording, words, a restarted worker's older
  words ignored, saving with the words kept, saved with the note), `RecorderLivePrecomputerTest` (the precompute's
  words reach `onWords`), `RecorderLiveViewModelTest` (turns, unsettled words, no rebuild for the timer, reconnecting,
  saving, the note opened once without an empty frame, an ended recording, the Recorder screen's entry) and
  `RecorderLiveScreenTest` (the screen over the real ViewModel).

## Limits

- Only one recorder is bound at a time.
- The app syncs only while the recorder is in Bluetooth phone mode and the app process lives.
- While the recorder records, only finished recordings of a mono recording move, and only with "Sync while the
  recorder records" on and a recorder firmware that names its active file; transcripts wait for the end of the
  recording.
- The app imports only 16-bit PCM WAV. The importer refuses an IMA-ADPCM WAV; the screen shows "Not imported (WAV)",
  and the app does not download that file again.
- A note that the user deletes stays in the record of the recorder. The app does not copy that recording again.
- If `recorder/recorder.json` cannot be read, the store keeps it as `recorder.json.bad` and starts empty. The user
  must bind again, and the next sync copies the recordings again: a recording whose note is live gives that note, but
  a recording whose note the user deleted comes back as a new note.
- After a 60-second bond wait that timed out, the app does not cancel the bond (the API for it is hidden).
- The Recorder screen is a plain screen in `:app` (an exception to the `:ui` rule, see `architecture.md`).
