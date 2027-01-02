# MKV ASS/SSA extraction

The native JEBML and FFmpeg demuxers reconstruct standalone UTF-8 ASS/SSA scripts,
not a raw concatenation of Matroska subtitle blocks. Matroska normally retains
script information and styles in `CodecPrivate`, while omitting the rebuildable
event header and moving event timing into block timestamps and durations.

Extraction writes one `[Events]` section with the correct `Format:` definition.
ASS layers, styles, actor names, margins, effects, Unicode, text commas, whitespace,
and override/line-break escapes are preserved. Events are restored to numeric
`ReadOrder`, with stable ordering for ties; duplicate events are retained. SSA
scripts retain their v4 dialect and use `Marked=0` rather than ASS layers.
Terminal NUL padding is removed; malformed UTF-8, embedded NUL, malformed numeric
fields, or incomplete packets cause a contextual extraction error.

Native timing uses the segment timestamp scale (and nanoseconds for track default
duration). FFmpeg timing uses each stream's rational time base. Standalone times
are rounded to centiseconds; genuine overlaps are not truncated. Negative starts
are clipped at zero without shifting the absolute end time, with a warning.

## Missing metadata

Missing information cannot be restored exactly. Extraction logs warnings and uses
these defaults so that the resulting script remains usable:

- Missing styles: an opaque white Arial 20 style with black outline, bottom-center
  alignment, and ten-pixel margins. Referenced undefined styles receive a default
  definition under their original name.
- Missing both script resolution values: `PlayResX: 384`, `PlayResY: 288`.
  When only one dimension is present, derive the missing dimension using the
  conventional renderer aspect ratio. Existing script settings and styles are preserved.
- Missing timestamp: zero, with a warning (FFmpeg's missing timestamp sentinel).
- Missing/nonpositive duration: the native track's default duration when available;
  otherwise two seconds, capped at the next strictly later cue start. Equal-start
  events do not prematurely terminate each other. Rounded events have at least
  one centisecond of display time.

The `brts.mkv.demuxer.ass.crlf` configuration value selects CRLF (`true`) or LF
(`false`, default) in ASS output from both internal backends. It follows normal
`BrtsFileConfig` precedence and does not affect SSA, SRT, binary streams, or the
external tsMuxeR backend.


References: [Matroska subtitle mapping](https://www.matroska.org/technical/subtitles.html)
and [libass ASS file format guide](https://github.com/libass/libass/wiki/ASS-File-Format-Guide).
