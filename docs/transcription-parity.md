# Cross-app transcription parity (D-1357)

This document audits Android against zirmeto-ux [`contract/TRANSCRIPTION-PARITY.md`](../third_party/zirmeto-ux/contract/TRANSCRIPTION-PARITY.md) (D-1353, vendored at the vectors' commit). The goal is that the same recording, with the same model and settings, gives the same saved `cassini.words.v1` items, document `language` and `recordingDetails.writingDown` as the other Zirmeto apps.

## Vectors and tests

`third_party/zirmeto-ux/vectors/transcription-parity/` vendors the shared vectors byte for byte. `third_party/zirmeto-ux/UPSTREAM.json` pins each file to its zirmeto-ux commit and SHA-256, and `scripts/check-ux-pin.py` checks the pins in CI. The copy replaces the earlier ad hoc `third_party/zirmeto-gnome/cohere-final-v1` pin. Those three files were promoted into zirmeto-ux unchanged, so their SHA-256 values are the same.

| Test | What it runs |
|---|---|
| `core` `TranscriptionParityVectorTest` | `SHA256SUMS`; every SpeechGate case through `WhistleSpeechGate`; every Whistle placement case, cold and warm, through `TrackPlacement`; the malformed-cache words against `WhistleSegmentCache`; the Parakeet D16 token cases through `TokenWords` and `WordGate`'s placement; the 28 s window seam cases through `SeamMerge.merge`; Cohere profile selection (the retired `cohere-final-v1` now selects `cohere-vad-final-v1`, D-1394); `lid.176.ftz` tokenization, blocking, aggregation and missing or corrupt asset degradation through `CohereLanguage`; D47 quotes and turn grouping through `QuotePairing` |
| `core` `CohereFinalTest` | `cohere-final-v1/policy.json` language labels and the fixture pins |
| `data` `EmptyResultImportTest` | All 17 `emptyResultCases` through verified Opus import, version selection and reopen, plus checks for stale exports, previous caches and local job results |
| `engine` `CohereGoldenParityTest` | `cohere-final-v1/italian.wav` through `CohereFinalPipeline` (`cohere-vad-final-v1`) against `italian-final.json` |
| `app` `CohereFinalParityDeviceTest` | The same golden's language and words on a device, using the real `transcribe.cpp` and Silero |

Two vector groups are not run. `cohere-policy-vectors.json` `repetitionAndRateCases` and `extraGroupCases`, and the `policy.json` `groups` and `candidate` cases, belong to the retired `cohere-final-v1` selective context joining (D-1394) and are no longer run either. `silentTrackD56Cases`: see "Remaining deltas" below. `divergenceTraceCases`: these pin the zirmeto-ux `diff_stages` tool, not app output.

## Divergences found and fixed

Each entry gives the first stage where Android differed (`PCM → VAD → raw decode → placement → label → formatting`).

1. **Stage 1, Cohere PCM.** Cohere Transcribe 2 Nano read audio through Parakeet's decoder, so 48 kHz recordings were resampled with the legacy sinc kernel instead of `zirmeto-fir-48k-16k-v1`. Every later stage then saw different samples from the desktop. Cohere uses the same canonical PCM as Whistle. Compressed streams decode from the origin. A resumed PCM WAV can seek to an earlier block with the full filter history. At 48 kHz that block must also start on an output centre. The reader keeps the same output positions, samples and block boundaries.
2. **Stage 3b, Parakeet window seams.** `SeamMerge.merge` collapsed two copies of a word that started within 200 ms of each other, even when they shared no time. A real "yes" / "yes" repetition across the 28 s window seam therefore lost one word (`parakeet-window-overlap-preserves-repetitions`). A lone duplicate now also needs temporal overlap (`SeamMerge.temporallyAligned`). An adjacent run of matches with a consistent shift still counts as alignment evidence, so a phrase that two decodes timed about 300 ms apart is still merged once. Merged words are now ordered by `(startMs, endMs)`, not by start alone.
3. **Stage 3b, Parakeet D16 end.** `TokenWords` used `Char.isLetterOrDigit` to decide whether a piece extends a word's end. That misses `Nl` and `No` numbers (`²`, `½`, `Ⅷ`) and supplementary-plane letters. It now tests Unicode `L*` and `N*` per code point (`TokenWords.speechBearing`).
4. **Stage 4, presence filter.** `CohereFinal.presentWords` compared the session-clock midpoint `8 * (startMs + endMs)` with presence ranges given in track samples. For a track with a non-zero offset, that kept or dropped the wrong words. `TrackPlacement.keepWords` subtracts the track origin, as `reference.py` does.
5. **Stage 4, ownership filter.** Final Cohere words were never filtered by source ownership windows; only the context grouping used them. `TrackPlacement.keepWords` now drops words outside the windows.
6. **Stage 4, shared placement.** Whistle and Cohere now share `TrackPlacement.placeWords`: D55 origin, floor-ms session time, clamping to the segment and the recording end, edge whitespace trimmed and empty words dropped. Whistle's output is unchanged: its words were already clamped to the segment.
7. **Stage 6, D47 quotes.** Android never paired straight double quotes. `QuotePairing` now runs at write time in `TranscriptionJob.attribute`, after speaker merges and after the recognizer's language label. Within each consecutive speaker run, quotes become `“` / `”`. A final orphan quote is removed, and a word left empty is dropped.

Also aligned:
- `CohereFinalProfile.select` maps an absent or unknown stored profile to `cohere-vad-final-v1`, which is how the settings store already behaved.
- `CohereLanguage.Evidence` takes a `BlockLabeler`, so the vectors can drive aggregation with scripted block predictions. A byte-changed `lid.176.ftz` still fails the SHA-256 pin and labels `und`.

## Matched without changes

- **Stage 1.** Whistle's `zirmeto-fir-48k-16k-v1` decimation (`WhistleFirConformanceTest`, `whistleFirConformance`) and 16 kHz pass-through.
- **Stage 2.** `WhistleSpeechGate` matches all six SpeechGate cases: 2-of-3 onset, 0.50 / 0.35 hysteresis, the 10-frame preroll, 19-frame silence, `durationPause`, `durationLimit`, `flush`. `SileroInputFilter` is the D26.1 high-pass, applied only to the VAD input.
- **Stage 3c.** Cohere groups, candidate gates (empty output, more than 8 words/s, gap midpoint, periodic runs) and profile handling. The Italian golden matches exactly for both profiles.
- **Stage 5.** The `lid.176.ftz` pin, FNV-1a, 32-token blocks with remainder ≥ 4, filtering of `</s>`, `__label__` and tokens over 128 scalars, and `und` abstention.
- **Section 5 (cold versus warm).** The Whistle and Cohere raw caches replace inference only. Placement, filtering, Cohere acceptance, labeling and quote pairing always run when the transcript is finalized.

## Remaining deltas

Each of these needs a follow-up decision or ticket; none is a silent relaxation.

1. **Parakeet segmentation (Stage 2).** Parakeet still uses `SpeechFeed`, the sherpa-onnx VAD at threshold 0.30, over 28 s incremental windows, not SpeechGate. The contract allows mobile windowing (section 3.2), but section 2.3 asks the mobile tickets to converge on SpeechGate spans. Moving Parakeet onto SpeechGate changes every Parakeet transcript and its live and checkpoint behavior, so it needs its own ticket.
2. **Parakeet `WordGate` (Stage 4).** Android drops words whose audio is silence or a click, and extends a word's end over its speaker's continuing audio up to the punctuation-inclusive cap. This 0.1.0 behavior is intentional on the phone, but the contract has no such stage.
3. **Forced-cut splice (Stage 3b).** `SeamMerge.splice`, which joins two decodes of one span forced to a cut, does not require temporal overlap for candidate anchors (`requireTemporalOverlap = false`) and still falls back to `aligned` when nothing firmer exists. This avoids dropping intervening words on a shifted cut-side anchor or doubling a word that two decodes timed 220 to 240 ms apart, as measured on the phone. A real quick repetition at a forced cut can therefore still collapse.
4. **Document language for Whistle and Parakeet (Stage 5).** Only Cohere runs `lid.176.ftz`. Whistle and Parakeet write `und`.
5. **`writingDown` and D56 (Stages 1.4 and 6).** Android writes `recordingDetails.writingDown` only for Cohere, and does not implement D56 silent-track exclusion or `silentTracks`. A phone note has one physical microphone track; a silent one gives no words either way, but the metadata differs.
6. **Cache file formats.** Android's work-directory caches (`zirmeto.whistle-segment-cache.v1` and the Cohere raw segment cache) are not `zirmeto.recognition-cache.v2` files. They never leave the device and use the same `(model, pcmF32Sha256, sampleCount)` identity, so the saved transcript is unaffected.
7. **Cross-architecture.** Cohere runs only on arm64-v8a. The JVM golden uses the recorded raw decode, so the section 6 tolerance of 10 ms on raw word boundaries between arm64 and x86_64 has not yet been exercised on Android.

## Cohere transcript style (D127)

Android takes the explicit style from Settings, or Clean on first use. Phone capture stores the style with the recording ID before starting the microphone. The follower and the automatic handoff at Stop read this snapshot. Manual Transcribe and Transcribe again use the current preference, including after cancellation or an audio-only Stop. The queue and Trash store the style suffix with the job identity. A Cohere row without a suffix predates this choice and runs as Verbatim.

The model pin and recognition profile stay unchanged. Each checkpoint stores the style separately. A mismatch or missing style restarts recognition. Disk cache keys use the Android runtime and weights identity, the PCM hash, the sample count and the style. Both native modes request word timestamps. The old Italian device golden explicitly uses Verbatim.

The portable Opus writer binds each style to its transcript ID and payload SHA-256. Before a native write-down it uses the shared `gocassini.com` extension. A native write-down moves all known styles to `codemyriad.io`. The default comes only from the selected domain’s `writingDown` record. Older unbound Library records retain the original default and alternate lookup rules for files with words. Document info reads the selected version. A missing style stays unspecified. Word-body JSON carries no meeting metadata.

When every verified body is empty, the [D127 empty result rule](../third_party/zirmeto-ux/contract/library-v2/MAPPING.md#empty-results-and-recordings-awaiting-transcription) requires the selected version’s exact binding and known style. An existing Library record must use integer schema 1 and report `done`. Without that evidence an imported recording shows Audio only, keeps version selection and manual transcription, and sends no recorder sidecar. Opening a document starts no job. Save a copy and Share clear stale default style claims in the exported document and retain alternate versions. Bulk backups and the read-only DocumentsProvider continue to expose stored bytes.
