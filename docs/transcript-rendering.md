# Reading turns

`ReadingTurns.of` is the pure JVM display projection pinned by D84 to the gocassini viewer at
`1111155cb0017b47c072a8662c54f28ad7c44223`. The shared vector lives in
`core/src/test/resources/interjections/`; its README records the source and regeneration procedure.
The expected JSON is copied without edits, and tests compare every normative row/member field.

The pipeline mirrors `portable.ts` readable grouping and small-block merging, followed by
`meetingExport.ts` display-only timing repair, then `overlap.ts` run assembly, nesting, competing
speech and paragraph layout. Continuation matches `MeetingView.svelte` (same speaker within 60 s).

The canonical word list is never sorted or changed. Every member names canonical word indices;
only a separate display word list may have repaired ends. Grouping uses file order, then blocks
are stably ordered by start. Seeking always uses unchanged word starts. Pass `endsBoundedByAudio`
only for an artifact whose provenance explicitly sets that flag; measured ends then remain intact.
`lowConfidenceWords` can carry canonical confidence flags without changing the portable word schema.

A terminal word can include punctuation stored in later tokens of the same block.
Classify the word starts once. A letter or digit establishes a word, and the original
Unicode expression covers the remaining cases, including fractions. A token ending
in a letter or digit cannot end with terminal punctuation. For other endings use
the full punctuation rule, including closing quotes and final line breaks.

The display budget is at least one second. If no terminal word spans more than
that, keep the separate display list and skip the meeting and speaker medians.
Measure each span from the earliest start to the latest end among its tokens,
since file order can differ from time order. When a budget is needed, exclude
every terminal word from the sample, including the short ones. Each candidate
has exactly one word start, so excluding its first index suffices.

Rows are reading paragraphs, with inline interjection members and competing speaker IDs in `over`.
Runs include the chip speakers as well as the host speakers, for statistics without paragraph-count
inflation. All indices remain usable even when a row owns nonconsecutive canonical words.

A short reply can follow only the last host block whose audible start is strictly earlier
than the reply. A block starting at the same instant belongs on the far side of the reply.
A silent first word can put audible starts in a different order from block starts. Walk the
host blocks backwards and keep the earliest audible start of all later blocks. These two
bounds give the part of the sorted reply list to check.

Apply the same gap and overlap rules within that range. A later preceding end wins, then a
longer host, then the first host in run order. A reply whose chosen host is also a candidate
stays separate. Group accepted replies once by the preceding block's canonical key and keep
equal-time replies in their original order.

This model is introduced separately from its consumers so the shared-vector port can be reviewed
on its own. Subsequent changes replace the existing export/statistics/preview and Note builders.

TXT, SpeakerStats and Library previews consume the shared model. SpeakerStats uses
`ReadingTurns.wholeRuns`: the same grouping, timing repair and run assembly, with no unused row
layout, nesting or competing-speech label work. Statistics count whole runs, including inline speakers, rather than
paragraphs. TXT keeps the reader's continuation and overlap labels. Excerpts follow reading order
and paragraph ends, keep chips inline, and preserve stored punctuation and whole oversized atoms;
ellipses indicate omitted words separately. Subtitle cue segmentation remains time-based.

## Previews of marked moments

A note usually shows and previews the same words. `NoteTranscripts` gives its existing
`ReadingTranscript` to `MomentPreviewIndex` so both use the same paragraph boundaries and
inline replies. The index selects words at the marked time using `canonicalWords`, which
keeps the original end times even if the display shortened a word.

The preview index snapshots references to the words in reading order and marks
the start of each paragraph with a bit. Only a short reply needs a separate
description of its bounds and label. A preview that starts inside that reply
still opens with the speaker’s name. If the character budget cuts the reply
short, the preview still closes its parenthesis.

When a background speaker must be omitted from previews, removing those words can change
both the indices and the paragraphs. Build the preview from the filtered list with the same
`endsBoundedByAudio` setting. The paragraphs on screen keep all speakers.

## Surface audit (D84)

| Surface | Reading path |
| --- | --- |
| Sealed Note / Read & listen | `NoteTranscripts.sealed` -> `ReadingTurns` -> `TurnUi` -> `ReadAndListen` |
| Processing / paused / failed draft | `NoteTranscripts.draft` -> the same rows -> `NoteModes.DraftTurn` |
| Queued or failed job over a document | `NoteModes.DocumentBelow` delegates to the same Read & listen transcript |
| Normal and voice-suggestion headers | Both use `TurnHeaderLine`, including continuation, competing speech and crosstalk; naming controls do not replace the reading metadata |
| In-note search | `TranscriptSearch` indexes `turnText`, including the same inline labels and word offsets |
| Library search excerpts | `DocumentDerivation` and variant selection index `ReadingText.body`; SQLite FTS snippets select from that body |
| Library playback-position preview | `PreviewText` uses reading rows and canonical playback anchors; clipped chip wrappers stay balanced |
| TXT / speaker statistics | `ReadingTurns` / `ReadingTurns.wholeRuns` |

### Draft words and suggested names

The draft marks a word as unsettled when its original end is later than the start of the
tentative range. This happens while building the display word, before any shorter display
time could affect that decision. Each turn keeps the index of its first unsettled word.

If a name is suggested, find the latest word for that speaker, including any inline reply.
Break ties by keeping the first occurrence in display order. Only turns containing a possible
offer need another pass. With no offers, the initial turns already carry the rename controls
and the automatic speaker labels.

One transcript build can show a speaker’s placeholder in many short replies,
suggestions and bookmark previews. Reuse the localized text for each placeholder
number within that build. A new build reads the current app language again.
Stored and edited speaker names keep their own text.

`SubtitleCues` is called only by `SrtWriter` and `VttWriter`. It is a timed caption
projection with cue duration, line-length and speaker-overlap constraints, not a reader turn
assembler. Its canonical words and subtitle timings stay intact; it is not used by any Note
or search surface. The D84 audit explicitly leaves subtitle cue segmentation unchanged.

The browser companion at protocol main `77b2c62` displays capture/admission/transport status
and diagnostics, not transcript words. It has no transcript renderer to port. Its popup CSS
`subtitle` class labels the companion itself and is unrelated to timed captions.

The Note/cache integrations are supplied by the separately reviewed #95/#97 changes. This
follow-up closes the remaining suggestion-header branch in both reading and draft modes.

## Playback and speaker order

The playback index uses the starts of the original words. Words already in time order keep
their file positions. A backwards step triggers a stable sort of the indices. Words starting
together stay in file order. While building the paragraphs, the app puts each displayed word's
turn and position into its playback slot. This includes replies inside a host paragraph.

Moment previews use the same ordering. They skip silent words unless the entire transcript is
silent. Speaker names follow first appearance in the displayed text, including inline replies.
Each name uses the earliest start time for that speaker, even if a later paragraph contains it.
