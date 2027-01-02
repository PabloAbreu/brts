# CLI Reference

The CLI entry point is `org.brts.cli.BrtsMain`, packaged as a fat jar by
`brts-cli` (`maven-assembly-plugin`) or reachable directly via
`brts_debug_launch.sh` when developping:

```bash
java -jar brts-cli-<classifier>.jar <level> <command> [options]
# or
./brts_debug_launch.sh <level> <command> [options]
```

Run with no arguments, or `<level>` alone, to print the list of commands for
that level. Run `<level> <command> --help` for the option list of a specific
command (options are parsed with args4j).

## M2TS shrinking

`low m2ts-shrink` requires `--disc-root`, a five-digit `--clip-id`, positive `--target-bytes`
and `--output`, a separate destination disc root, for **all planning**. Filtering is supplied
with `--config`. The planner JSON is printed to stdout or written with `--report`;
execution details (bitrate, batch, workspace and output paths) follow on stderr.
Only `VIDEO_CONVERSION_REQUIRED` executes video conversion. Audio-only decisions may execute
audio conversion, while selection-only decisions remain analysis-only. A below-minimum skip
copies the original clip as described below.

### Minimum shrink video bitrate

For whole-M2TS and disc shrinking, `brts.shrink.video.minimum.bitrate.kbps` sets the minimum
calculated video bitrate in kbps. Its default is `1000`; valid values are integers from `1` to
`40000`, inclusive. The minimum itself is inclusive: a calculated rate equal to the minimum is
allowed, while a lower rate skips the entire clip reduction rather than raising the bitrate to
the floor. The original M2TS and CLPI are copied unchanged, without audio conversion, subtitle
removal or other stream reductions. The requested size may therefore not be achieved. This
setting applies only when video conversion is required; audio-only and PID-removal decisions and
direct `convert-video` operations are unaffected.

`BrtsFileConfig` resolves this setting in increasing precedence: the bundled classpath
`brts.conf`, `/etc/default/brts.conf`, `~/.brts/brts.conf`, the file named by the JVM property
`-Dbrts.conf=PATH`, the environment variable `BRTS_SHRINK_VIDEO_MINIMUM_BITRATE_KBPS`, and
finally the JVM property `-Dbrts.shrink.video.minimum.bitrate.kbps=VALUE`. Environment and JVM
property overrides apply to keys registered by a loaded configuration file. The shrink
`--config` JSON selects streams and audio conversions; it does not set this property.

Before deciding whether video conversion is needed, planning extracts the primary video and
selected retained audio/subtitles with timing, counting **every transport PID in that same
full source pass**. This includes removed tracks, PSI, null packets and any Dolby Vision
companion PID, even though those streams are not necessarily extracted. A bounded metadata
probe may precede extraction; “one pass” does not mean a single source open. A valid cache hit
reuses persisted metadata, timing, elementary streams and counts without another metadata probe
or extraction during preparation. Selected LPCM additionally requires source hashing, including
on cache validation; preservation later independently re-extracts it. Strict extraction errors
can therefore fail planning.

Complete immutable extraction caches live at
`OUTPUT/.brts-shrink/cache/CLIP-ID/<cache-key>/`. Default job workspaces live separately at
`OUTPUT/.brts-shrink/CLIP-ID/jobs/<job-key>/`. Keys are deterministic: cache reuse depends on
source/CLPI metadata identity, selected streams and cache/extractor versions, not target bitrate
or engine; job workspaces distinguish encoding plans. `--work-dir` overrides the job workspace
only and must remain inside the canonical output root and on its filesystem. Symlink escapes,
source aliases and cross-filesystem mounts are rejected. All large media, caches, job outputs
and publication staging stay under that root on the same filesystem, not in the source tree
or OS temporary directory. A small `--report` may be written elsewhere.

Immediate execution is the default. Normally, `--defer` prepares the cache and mux/batch descriptors,
including the selected extraction/count pass on a cache miss, but performs no video encoding,
sampling or muxing. For a below-minimum skip, even `--defer` instead copies the original
M2TS/CLPI pair to the output immediately and creates no batch; extraction cache may already exist.
Publishing this unchanged pair requires hard-link support on the output filesystem; if publication
fails, the command reports the error rather than overwriting existing destination files.
Run a generated descriptor with
`low batch-run --descriptor ABSOLUTE-BATCH-PATH`; add `--resume` after a failed batch to keep
its completed ordinary-step prefix. Every initial run and resume first validates the pinned
cache in preflight, then runs the remaining ordinary steps: selected audio conversions, optional
`video-convert`, and `m2ts-create`. Preflight is never skipped as already completed. Video conversion uses
`--overwrite` for safe step retries. Preparation refuses existing workspace descriptors:
execute/resume their batch, or choose a new workspace.

Cache validation checks canonical paths, exact sizes, full-precision modification times and
file keys where available, plus metadata/timing consistency. Without a pinned source digest,
same-size changes that preserve those attributes may go undetected. `--compute-sha256` opts
into source content fingerprinting; selected LPCM automatically pins a source SHA-256 at
extraction and checks it on every cache validation, even without that option. Validation reads
the entire source when a digest is present, but does not parse or extract its transport.
Cached elementary artifacts are still attribute-checked, not content-hashed. For retained LPCM,
the preservation writer independently re-extracts the selected PID from the digest-verified
source into its private attempt and uses those bytes and timings, rather than trusting cached
LPCM for muxing. Older LPCM caches without the required digest must be removed and replanned
once no pending jobs depend on them. A stale deferred or resumed job fails before encoding rather
than silently rebuilding its cache or changing its plan. Complete caches remain after success
and after decisions requiring no video conversion. Cleanup is manual: do not delete caches or
workspaces needed by pending or active jobs, and do not modify cached elementary streams.

Video conversion publishes only `BDMV/STREAM/CLIP-ID.m2ts` and
`BDMV/CLIPINF/CLIP-ID.clpi`. Existing destination files and source-root aliases (including
symlinks) are rejected. Except for the original M2TS/CLPI pair on a below-minimum skip, the
source disc is not copied; source files and playlists are never modified.

`--engine` supports FFMPEG, NVENCC, VCEENCC and QSVENCC; the configured/default engine is used
when omitted. The encoder and tsMuxeR are required only when executing, not while generating
the batch. No Java-mux fallback is allowed for this preservation workflow.

Supported input is one primary AVC/HEVC video (PID `0x1011`), retained LPCM, AC3/E-AC3, Dolby TrueHD,
DTS (including DTS-HD HRA, DTS-HD MA and DTS Express) audio, and PGS subtitles. Retained audio is
copied unchanged unless its PID has an explicit `audioDownconversions` operation in the shrink
config. `AC3_640_KBPS_5_1` and `AC3_192_KBPS_STEREO` always encode to their named profiles at
48 kHz, including for TrueHD; `TRUEHD_AC3_CORE` extracts the embedded AC-3 core, and `DTS` extracts
a DTS-HD HRA/MA core. TrueHD core bitrate and layout vary; missing or invalid cores fail safely
without an encode fallback. Planning estimates that core at 640 kbps. Audio output estimates are
applied before video bitrate allocation. If audio/removal alone is estimated to fit, video is
passed through unchanged; otherwise video is encoded using the remaining budget. Interactive/
unknown streams, secondary video and unsupported retained codecs are rejected. No frame rate,
geometry or playback-speed change is requested. PGS is extracted as timed SUP data while retaining
its usual `.pgs` filename extension. Preservation validation may reject incompatible source layouts.

LPCM retention is implemented with strict validation, not blanket support for every Blu-ray LPCM
format. Public WAV extraction fixtures cover 16- and 24-bit stereo, 5.1(side), and 7.1; shrink
integration fixtures use 16-bit, 48 kHz audio and are conditional on external tools. Successful
extraction or fixture coverage alone does not establish that a source can be retained or converted.
Retained LPCM must have one complete LPCM payload per PES, stable format and a consistent sample
clock: the first PES needs a PTS, later PTS anchors must agree with one clock phase, and any DTS
must equal its PTS. Retention also requires tsMuxeR-compatible 5 ms PES payloads and compatible
CLPI metadata. The writer checks output format, sample count, first PTS and byte-identical LPCM
payloads. Unsupported framing, conflicting metadata or invalid timelines are rejected rather than
silently treated as preserved. The inspector does not decode samples or validate padding-channel
contents, 20-bit padding bits or unused header bits; its 20-bit sample count assumes three-byte
storage and does not prove 20-bit conformance or decodability.

**Blu-ray LPCM-to-AC-3 conversion is supported** for inspected 16/24-bit stereo, 5.1(side), and 7.1
tracks. The exact PID is decoded from the original M2TS, and the output is encoded as 48 kHz AC-3.
The native FFmpeg encoder's approximately 5.3 ms priming and small frame-boundary tail loss are
accepted; BRTS does not compensate for priming. Conversion is lossy. Unsupported/ambiguous LPCM
layouts and malformed timing are rejected. For standalone conversion and extraction details, see
[LPCM operations](#lpcm-extraction-and-audio-conversion).

The calculated video rate is rounded down and capped at 40000 kbps after planner safety, unchanged nonvideo packet
bytes, estimated output bytes for converted audio, a further 2% mux reserve and 192/184 transport
expansion. A rate below the configured minimum,
including when no positive rate is available, skips reduction instead of being clamped upward.
This is a conservative budget, not a size guarantee: oversize converted output fails before
publication, with no automatic bitrate retry.

## Whole-disc shrinking

`high disc-shrink --input SOURCE --output TARGET --target-bytes BYTES` copies a disc-root and
reduces supported main-title M2TS clips to fit the limit. `--output` must be a separate,
nonexistent or empty directory. Every regular file in the final output tree counts toward
`--target-bytes`; the command reports an overrun and keeps the generated output for examination.
After surveying all clips and playlists, the command rejects an unreachable target before copying
or reducing any files if unchanged clips and other reserved disc files exceed the limit, or consume
the entire limit while nonempty reducible clips still need space. The error includes the fixed-byte
budget and reasons for keeping clips unchanged; the output directory may be created but remains
empty. This preflight does not predict minimum encoded video sizes, so final size validation still
applies to conversion failures or reductions that exceed their budgets.
The source is not modified. `--engine` accepts the same engines as `low m2ts-shrink`; when omitted,
the configured `brts.video.converter.engine` is used.

Use `--dry-run` to perform the inventory, safety preflights, allocation and feasibility validation
without copying or reducing disc files. The validated plan is written to
`TARGET/.brts-shrink/disc-shrink-plan.json`; inspect or adjust its per-clip allocations, then invoke
the same command with `--resume` (and without `--dry-run`) to execute that plan. Resume validates the
saved input/output roots, target, engine, descriptor and source-file identities, then skips inventory
and disc-level replanning. The output directory must contain only the saved plan workspace before
resume; this is a plan-to-execution handoff, not recovery from an interrupted copy or conversion.
`--dry-run` and `--resume` cannot be used together. A dry-run does not predict final encoded sizes;
normal final output-size enforcement still applies during resume.

A clip below the configured floor is copied as its
original M2TS/CLPI pair, without audio or subtitle changes or clip/playlist metadata changes for
that skip. Other clips can still be reduced, but budgets are not redistributed. The disc may
therefore exceed the requested target: the hard whole-disc size limit remains enforced, and an
overrun fails after retaining the generated output for examination.

An optional `--descriptor` JSON file selects audio and subtitle languages independently and can
specify global, ordered audio downgrade rules. Global
null lists retain all tracks. For a non-null list, matching ISO 639-2 codes are retained; streams
with missing or `und` language metadata are retained conservatively. Playlist preferences override
the corresponding global list; null override fields inherit and empty lists select no known
language codes. All tracks matching a selected code are retained. For example:

```json
{
	"audioLanguages": ["eng", "jpn"],
	"subtitleLanguages": ["eng"],
	"playlists": {
		"00010": {
			"audioLanguages": ["fra"],
			"subtitleLanguages": []
		}
	}
}
```

After language selection, `audioDowngradeRules` applies the first matching **compatible** rule
to each retained audio track; a matching but incompatible rule falls through to the next one.
Omitting the array, setting it to null, or supplying an empty array leaves retained audio unchanged.
Rules are global, including for playlist overrides; tracks
removed by language filtering are never converted. A shared clip still requires compatible
playlist selections. Reusable rules that match no retained track or have an impossible explicit
source/target combination are allowed. Structurally shadowed rules are rejected even if the
earlier rule's target would be incompatible. Unsupported or unsafe clips remain unchanged.

The four `target` intents are `AC3`, `CORE`, `AC3_STEREO` and `AC3_5_1`; low-level mode names
are not aliases. `CORE` extracts DTS-HD's DTS core or TrueHD's AC-3 core. `AC3` extracts the TrueHD
core regardless of channel count, but selects stereo encoding for other supported sources with 2–5
known channels and 5.1 for 6+; thus 3–5 channels are downmixed to stereo, not upmixed. Mono or
unknown channel counts skip encoding. Explicit stereo and 5.1 encode at 192 and 640 kbps respectively
and require at least 2 and 6 known source channels. Inventory may not provide an exact channel count,
especially for TrueHD or DTS-HD, so even a sufficiently multichannel source can skip an encode;
rule selection does not probe to fill the missing count. Encoding is at 48 kHz, and a known source bitrate
must exceed the selected rate. Unknown bitrate allows non-AC-3 input with a diagnostic and no savings
guarantee, but skips AC-3 input. Core extraction has no fixed-profile bitrate gate and makes no fixed
layout promise. Old persisted descriptors and generated batches have no compatibility or migration guarantee.

For example, [the disc-shrink config](../examples/disc-shrink-config.json) extracts DTS cores
from English DTS-HD, extracts the original AC-3 core from eligible English TrueHD, and requests
AC-3 192 kbps stereo for eligible Spanish E-AC-3. LPCM may be retained or removed by language
selection; its presence alone does not force a whole-clip copy. Only a rule that actually resolves
to an LPCM conversion after selection keeps the entire clip unchanged because sample-delay
alignment is unproven. An inapplicable rule can fall through, and an unselected LPCM track cannot
trigger this fallback. Other unsafe or failed clip reductions retain or restore the original pair.
See the [disc-shrink descriptor](descriptors.md#disc-shrink-descriptor) for the exact JSON shape,
wildcards, ordering, validation and compatibility requirements.

Every MPLS is inventoried, including playlists not referenced by the disc index; unreferenced
clips use global preferences. Conflicting playlist selections for a shared clip fail preflight.
Clips with embedded IGS and unsupported stream topologies are copied unchanged. Type-3 SubPath
IGS assets are preserved, without preventing other clips in the playlist from being reduced.
After execution, temporary extraction and mux workspaces are removed from the target tree. Video
generation and BDMV/MPLS version are preserved; the operation does not convert UHD to FHD.

**Experimental seamless branching:** movie clips with an ATC-delta table, including nonempty
tables, may be reduced when they have one ATC and one STC sequence, both starting at packet zero,
STC ID zero, and a PCR PID matching the transport. The continuation condition value 5 (CC5) and
all original delta records are preserved unchanged; delta values are not recomputed after remuxing.
Remuxing changes the packet arrival schedule, and **cross-clip clock continuity and player playback
are not verified**.
Logs include the original records and actual first/last packet arrival timestamps for source and
output. Other sequence layouts remain unchanged. Test all branch transitions on a player before
relying on the output. The existing HEVC companion heuristic removes PID `0x1015` from reduced
clips; affected playlists have their Dolby Vision references removed, including for unchanged
clips in those playlists. Dolby Vision enhancement is therefore unavailable in those playlists.
Unsupported playlist edits keep affected clips unchanged, and failed conversions restore their
original clip pairs.

### Read-only extraction cache preflight

The generated preflight invokes `low m2ts-extract --cache-reference JOB/cache-reference.json
--validate-cache-only --preserve-timing --input ORIGINAL-M2TS --output CACHE-DIRECTORY`
(with absolute paths in generated descriptors). All three cache-mode flags are required
together. `--input` must identify the cached original source and `--output` the existing cache
directory. This mode reads cache metadata/timing and checks source, CLPI and artifact attributes
and workspace placement; it also reads and hashes the source when the cache has a pinned digest,
as it must for selected LPCM. It performs **no filesystem writes, source transport parsing or
extraction**. It rejects `--pids`, `--igs-demux`, LPCM WAV options and source fingerprint options. Ordinary
`m2ts-extract` behavior is unchanged. See [cache reference schema](descriptors.md#extraction-cache-reference)
and [batch preflight semantics](descriptors.md#batch-run-descriptor).

## Startup banner

An ASCII banner with the version, level and arguments is printed on **stderr**
at startup, so it never interferes with commands that write JSON to stdout.
Disable it by setting `brts.cli.banner=false` through any source supported by
`BrtsFileConfig`:

```bash
java -Dbrts.cli.banner=false -jar brts-cli-<classifier>.jar low clip-parse --input 00001.clpi
BRTS_CLI_BANNER=false ./brts_debug_launch.sh low clip-parse --input 00001.clpi
```

## `low` — low-level binary file operations

| Command | Description |
|---|---|
| `brts-info` | Display information about the BRTS toolkit, such as version and config properties. |
| `mkv-info` | Inspect an MKV file and emit track metadata as JSON |
| `mkv-extract` | Demux elementary streams from an MKV file |
| `mp4-info` | Inspect an MP4/MOV file and emit track metadata as JSON |
| `m2ts-info` | Inspect stream and timing metadata of an M2TS file |
| `m2ts-probe` | Probe M2TS transport and decoded video metadata |
| `m2ts-extract` | Demux elementary streams from an M2TS file, with optional separate LPCM WAV export |
| `audio-convert` | Convert elementary audio or an M2TS audio PID to AC-3, or extract an audio core |
| `m2ts-create` | Mux elementary streams into a new M2TS file with matching CLPI |
| `m2ts-shrink` | Analyze stream selection; execute or defer video-required shrinking into a separate disc root |
| `m2ts-igs-mux` | Mux an IGS stream into a new M2TS file with matching CLPI |
| `m2ts-dump` | Dump M2TS packet information for debugging |
| `clip-parse` | Parse a `.clpi` binary file to JSON |
| `clip-write` | Generate a `.clpi` binary from a JSON descriptor |
| `clip-regen` | Regenerate a CLPI file from an M2TS stream |
| `playlist-parse` | Parse a `.mpls` binary file to JSON |
| `playlist-write` | Generate a `.mpls` binary from a JSON descriptor |
| `find-playlist` | Find playlists referencing a given clip name |
| `playlist-to-mkv` | Extract a Blu-ray playlist to an MKV container |
| `mkv-to-playlist` | Convert an MKV file to Blu-ray M2TS/CLPI/MPLS |
| `index-parse` | Parse a binary `index.bdmv` file to JSON |
| `index-write` | Generate a binary `index.bdmv` from a JSON model |
| `mobj-parse` | Parse a binary `MovieObject.bdmv` file to JSON |
| `mobj-write` | Generate a binary `MovieObject.bdmv` from a JSON model |
| `bdjo-parse` | Parse a binary `.bdjo` file to JSON |
| `bdjo-write` | Generate a binary `.bdjo` from a JSON model |
| `nav-simul` | Simulate HDMV navigation commands with virtual registers |
| `disc-create` | Create a full disc from a descriptor and video files |
| `create-title-menu` | Generate a Blu-ray title selection menu (MPLS + M2TS/CLPI) |
| `video-gen` | Generate a composited M2TS video from an ImagesComposition descriptor |
| `convert-video` | Convert compressed elementary video to AVC/HEVC using FFmpeg or hardware encoders |
| `igs-demux` | Demux a raw IGS elementary stream into resources |
| `igs-mux` | Mux demuxed IGS resources back into an IGS stream |
| `rle-to-png` | Convert IGS RLE bitmaps to PNG images |
| `pgs-create` | Generate a PGS subtitle stream from SRT/SSA/ASS |
| `render-template` | Render an output file from a template and a data model (e.g. JSON) |
| `batch-run` | Run an ordered list of BRTS commands from a JSON descriptor (fail-fast, resumable with `--resume`) |

`convert-video` requires `--input`, `--output` and either `--bitrate-kbps` or a native quality option.
Pass approved encoder options generically by repeating `--engine-option KEY=VALUE`, for example
`--engine-option crf=20 --engine-option preset=slow`. Keys have no leading dashes and must be unique.
`--timeout-seconds` sets a positive whole-second time limit; `--overwrite` permits output replacement.
See [video conversion](video-conversion.md#cli) for all arguments, engine restrictions and timing caveats.

`m2ts-probe --input FILE [--output FILE]` emits the `m2ts-info` transport/PMT data in an `info` field and
per-video-PID decoded snapshots in `videoMetadataByPid`. Snapshots may include Blu-ray `videoFormat`, `fourK`,
`dynamicRangeType`, `colorSpace`, and positive HDR10+ evidence (`hdrPlusFlag`). This is a bounded prefix probe, not a
full-stream validation: absent HDR evidence is unknown, not proof of absence. A probe failure fails the command;
files with no video streams return an empty `videoMetadataByPid` map. The backend defaults to `ffprobe` and falls back
to the bounded FFmpeg library probe if the executable is unavailable; `brts.clpi.probe.engine=ffmpeg` selects the
library explicitly.

### LPCM extraction and audio conversion

`low m2ts-extract --input FILE --output DIRECTORY --lpcm-wav-pid PID --lpcm-wav-output FILE`
performs the normal elementary-stream extraction and additionally exports the selected LPCM PID
to a separate lossless WAV (RF64 automatically for large output). Supply both WAV options together;
the PID is decimal or `0x`-prefixed hexadecimal and must identify one LPCM PMT stream. If
`--pids` specifies a nonempty filter, include that PID. The WAV destination must be new and separate from the
source and extraction artifacts; publication requires hard-link support in its destination directory.
These options cannot be used in read-only cache-validation mode. A WAV export failure can occur
after ordinary extraction has already written files.

WAV export requires external `ffmpeg` and `ffprobe`. It accepts only 16/24-bit stereo, 5.1(side),
or 7.1 Blu-ray LPCM with matching probe metadata; 20-bit and other layouts are rejected. The
implementation recognizes 48, 96 and 192 kHz headers, but this is not a claim that every
rate/layout combination has been verified. It checks transport continuity, complete timed PES
packets, a stable format and continuous sample-clock timestamps, then validates WAV metadata,
sample count and sample bytes/channel order. It may be combined with or without
`--preserve-timing`; it does not replace or alter the ordinary extraction artifacts. The WAV
contains audio samples, **not the original M2TS presentation timestamps**; it is not a replacement
for timing-preserving PES extraction.

`low audio-convert --input FILE --input-pid PID --output FILE --mode MODE` selects an exact audio
PID from a 192-byte M2TS input; the PID is decimal or `0x`-prefixed hexadecimal. This route only
accepts `AC3_192_KBPS_STEREO` or `AC3_640_KBPS_5_1`, not the core-extraction modes. It requires
known source channels and rate and rejects channel expansion. LPCM sources are fully inspected
before conversion; the accepted encoder priming and tail loss are not corrected or reported in
the output elementary stream.
For supported non-LPCM sources both profiles encode lossy AC-3 at 48 kHz.
The output is a new raw elementary stream; this standalone operation does **not** guarantee
preservation of the source timeline. Without `--input-pid`, input must be probeable audio,
not headerless PCM. That generic route can accept a probeable PCM WAV, but does not
preserve or prove the original M2TS timeline and is not a workaround for shrink's LPCM conversion
restriction. The external FFmpeg executable is required for encoding.
Conditional integration tests and runtime validation, not the listed formats alone, determine
whether a particular source and toolchain work.

## `mid` — middle-level disc authoring operations

| Command | Description |
|---|---|
| `build` | Build a Blu-ray disc from a middle-level descriptor |
| `simple-build` | Build a single-title Blu-ray disc with no top menu, from a simplified descriptor |
| `scan-playlists` | Scan Blu-ray playlists and auto-detect content type |
| `find-first-playlist` | Find the first playlist played via HDMV navigation chain |
| `create-setup-menu` | Generate a Blu-ray setup/settings menu M2TS |
| `ds-preview` | Interactive Swing preview for IGS menus in M2TS |

`build` and `simple-build` accept `--output-type`: `IMMEDIATE` runs the low-level steps directly, `BASH` writes
`orchestrate.sh`, and `JSON` writes `orchestrate.json` to be run with `brts low batch-run`.

## `high` — high-level template-based disc building

| Command | Description |
|---|---|
| `build` | Build a Blu-ray disc from a high-level template descriptor |
| `title-menu-simulate` | Render a single JPEG preview frame of a high-level title menu |
| `disc-shrink` | Reduce a disc-root to fit a hard whole-output size limit |

`high build` requires `--descriptor` and `--output`. Its `--output-type` defaults to `BASH`,
which writes an `orchestrate.sh` wrapper and a middle-level script. Select `JSON` to write a
flat batch descriptor at `OUTPUT/orchestrate.json`; the same generated batch is retained at
`OUTPUT/middle-level/orchestrate.json`. The root batch contains the middle-level steps directly,
not a nested `batch-run` invocation. Generated invocation path arguments are absolute.
`IMMEDIATE` is not supported for high-level builds.

Run the root JSON batch with `low batch-run --descriptor OUTPUT/orchestrate.json`. After a
failed ordinary step, fix the problem and use the same descriptor path with `--resume` to
continue. Batch progress is associated with the descriptor path, so the two copies do not share
resume state. See the [batch descriptor](descriptors.md#batch-run-descriptor) for details.

If the high-level descriptor sets `"dryRun": true`, JSON output writes the expanded
`OUTPUT/middle-level/disc.json` but skips middle-level orchestration and JSON batch generation.
It does not delete existing batches or other files in the output directory; an existing batch
may therefore be stale.

`title-menu-simulate` requires `--descriptor` and `--output`. It previews the background at
`--time-seconds` (default `0`), with `--selected-title` (default `1`) shown in
`--button-state` (`normal`, `selected`, or `activated`; default `selected`). Relative media paths
are resolved from the current directory unless `--base-dir` is supplied. Previewing does not
generate Blu-ray authoring files, and it allows a single-title menu even when a normal build would
omit one.

## Examples

```bash
# Parse an existing CLPI file to inspect it
brts low clip-parse --input BDMV/CLIPINF/00001.clpi

# Round-trip: regenerate the same CLPI from parsed JSON
brts low clip-write --input 00001.clpi.json --output 00001.clpi

# Convert compressed elementary video with FFmpeg quality control
brts low convert-video --input source.264 --output converted.264 --engine ffmpeg \
	--engine-option crf=20 --engine-option preset=slow

# Build a full disc from a high-level template descriptor
brts high build --descriptor examples/movie-disc.json --output /tmp/out

# Generate a high-level JSON batch, run it, and resume it after a failure
brts high build --descriptor examples/movie-disc.json --output /tmp/out --output-type JSON
brts low batch-run --descriptor /tmp/out/orchestrate.json
brts low batch-run --descriptor /tmp/out/orchestrate.json --resume

# Preview the title menu defined by a high-level descriptor and style template
brts high title-menu-simulate --descriptor examples/tv-series-disc-sci-fi.json --output /tmp/title-menu.jpg

# Scan an existing disc's playlists to identify content type
brts mid scan-playlists --input /path/to/BDMV

# Build a single-title disc with no top menu from a simplified descriptor
brts mid simple-build --descriptor examples/simple-build-descriptor.json --output /tmp/out

# Generate the low-level steps as a batch descriptor, run them, and resume after a failure
brts mid simple-build --descriptor examples/simple-build-descriptor.json --output /tmp/out --output-type JSON
brts low batch-run --descriptor /tmp/out/orchestrate.json
brts low batch-run --descriptor /tmp/out/orchestrate.json --resume
```

See [descriptors.md](descriptors.md) for the JSON formats referenced above.
See the generated markdown in [brts-doc-generator/target/generated-docs/](../brts-doc-generator/target/generated-docs/index.md) for a full generated list of CLI entrypoints.
