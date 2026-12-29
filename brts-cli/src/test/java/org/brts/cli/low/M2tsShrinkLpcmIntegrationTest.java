/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-cli/src/test/java/org/brts/cli/low/M2tsShrinkLpcmIntegrationTest.java' is part of BRTS.
 * ==============================
 * Copyright (C) 2026 Pablo ABREU
 * ==============================
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 * 
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Lesser Public License for more details.
 * 
 * You should have received a copy of the GNU General Lesser Public
 * License along with this program. If not, see
 * <http://www.gnu.org/licenses/lgpl-3.0.html>.
 * ===_LICENSE_END_===
 */
package org.brts.cli.low;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

import org.brts.cli.BrtsMain;
import org.brts.common.json.JsonMapperFactory;
import org.brts.common.m2ts.BlurayLpcmInspector;
import org.brts.common.m2ts.ExtractionCache;
import org.brts.common.m2ts.M2tsExtractor;
import org.brts.common.m2ts.M2tsParser;
import org.brts.common.m2ts.M2tsTiming;
import org.brts.common.m2ts.SourceFingerprint;
import org.brts.common.m2ts.model.M2tsTimingManifest;
import org.brts.common.model.StreamCodingType;
import org.brts.common.utils.ProcessUtils;
import org.brts.common.utils.TsMuxerUtils;
import org.brts.lowlevel.parser.ClipInfoParser;
import org.brts.lowlevel.shrink.M2tsShrinkPlan;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Real tsMuxeR Blu-ray input and the complete CLI extraction, conversion and publication path. */
class M2tsShrinkLpcmIntegrationTest {

	private static final int VIDEO_PID = 0x1011;
	private static final int FIRST_AUDIO_PID = 0x1100;
	private static final int RATE = 48_000;
	// FFmpeg native channel order: FL, FR, FC, LFE, BL, BR, SL, SR.
	private static final int[][] TONES = { { 330, 470 }, { 530, 670, 790, 70, 910, 1030 },
			{ 1130, 1270, 1390, 90, 1510, 1630, 1750, 1870 } };
	private static final String[] LAYOUTS = { "stereo", "5.1", "7.1" };

	@TempDir
	Path temp;

	@ParameterizedTest(name = "shrink LPCM layout {0} to AC-3")
	@ValueSource(ints = { 0, 1, 2 })
	void shrinksRealLpcmTracksWithConversion(int convertedIndex) throws Exception {
		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		assumeTrue(ffmpeg != null && ProcessUtils.findFullPath("ffprobe") != null, "FFmpeg and ffprobe required");
		assumeTrue(TsMuxerUtils.isTsMuxeRAvailable(), "Configured tsMuxeR unavailable");
		String muxer = TsMuxerUtils.resolveTsMuxeRBinary();
		int retainedIndex = (convertedIndex + 1) % 3;
		int convertedPid = FIRST_AUDIO_PID + convertedIndex;
		int retainedPid = FIRST_AUDIO_PID + retainedIndex;
		String mode = convertedIndex == 0 ? "AC3_192_KBPS_STEREO" : "AC3_640_KBPS_5_1";

		Path sourceRoot = createDisc(ffmpeg, muxer);
		Path source = sourceRoot.resolve("BDMV/STREAM/00000.m2ts");
		Path sourceClpi = sourceRoot.resolve("BDMV/CLIPINF/00000.clpi");
		Path sourcePlaylist = sourceRoot.resolve("BDMV/PLAYLIST/00000.mpls");
		String sourceHash = SourceFingerprint.sha256(source);
		String clpiHash = SourceFingerprint.sha256(sourceClpi);
		String playlistHash = SourceFingerprint.sha256(sourcePlaylist);
		var sourceInfo = new M2tsParser().parse(source);
		assertThat(sourceInfo.getStreams()).extracting(s -> s.getPid()).containsExactly(VIDEO_PID, FIRST_AUDIO_PID,
				FIRST_AUDIO_PID + 1, FIRST_AUDIO_PID + 2);
		Path sourceEs = temp.resolve("source-es");
		new M2tsExtractor().extract(source, sourceInfo, sourceEs, null, true);
		var sourceTiming = M2tsTiming.read(sourceEs.resolve(M2tsTimingManifest.FILE_NAME));
		for (int i = 0; i < 3; i++) {
			var stream = timing(sourceTiming, FIRST_AUDIO_PID + i);
			var inspection = BlurayLpcmInspector.inspect(sourceEs.resolve(stream.fileName()), stream);
			assertThat(inspection.format().channels()).isEqualTo(TONES[i].length);
			assertThat(inspection.format().sampleRateHz()).isEqualTo(RATE);
			assertThat(inspection.sampleCount()).isGreaterThan(RATE * 7L);
		}

		Path config = temp.resolve("selection.json");
		Files.writeString(config, "{\"audioPids\":[" + convertedPid + "," + retainedPid
				+ "],\"subtitlePids\":[],\"audioDownconversions\":{\"" + convertedPid + "\":\"" + mode + "\"}}");
		Path destination = temp.resolve("destination");
		Path report = temp.resolve("report.json");
		long target = Files.size(source) * 9 / 10;
		new M2tsShrinkCli.Shrink().run(new String[] { "--disc-root", sourceRoot.toString(),
				"--clip-id", "00000", "--config", config.toString(), "--target-bytes", Long.toString(target),
				"--engine", "FFMPEG", "--output", destination.toString(), "--report", report.toString() });
		assertThat(report).isRegularFile();
		Path output = destination.resolve("BDMV/STREAM/00000.m2ts");
		Path outputClpi = destination.resolve("BDMV/CLIPINF/00000.clpi");
		assertThat(output).isNotEmptyFile();
		assertThat(outputClpi).isNotEmptyFile();
		assertThat(Files.size(output)).isLessThanOrEqualTo(target).isLessThan(Files.size(source));
		var outputInfo = new M2tsParser().parse(output);
		assertThat(outputInfo.getStreams()).extracting(s -> s.getPid()).containsExactlyInAnyOrder(VIDEO_PID,
				convertedPid, retainedPid);
		Path outputEs = temp.resolve("converted-es");
		new M2tsExtractor().extract(output, outputInfo, outputEs, null, true);
		var outputTiming = M2tsTiming.read(outputEs.resolve(M2tsTimingManifest.FILE_NAME));
		var outputAudio = timing(outputTiming, convertedPid);
		var outputAudioInfo = org.brts.common.utils.AudioUtils
				.probeAudioInfo(outputEs.resolve(outputAudio.fileName()));
		assertThat(outputAudioInfo.channels()).isEqualTo(convertedIndex == 0 ? 2 : 6);
		assertThat(outputAudioInfo.sampleRateHz()).isEqualTo(RATE);
		assertThat(outputAudioInfo.bitrateKbps()).isEqualTo(convertedIndex == 0 ? 192 : 640);
		var sourceAudio = timing(sourceTiming, convertedPid);
		assertThat(outputAudio.firstPts90k()).isEqualTo(sourceAudio.firstPts90k());
		long sourceSpan = sourceAudio.pesTimings().getLast().pts90k() - sourceAudio.firstPts90k();
		long outputSpan = outputAudio.pesTimings().getLast().pts90k() - outputAudio.firstPts90k();
		assertThat(Math.abs(outputSpan - sourceSpan)).isLessThanOrEqualTo(2880L);
		var outputClip = new ClipInfoParser().parse(outputClpi);
		assertThat(outputClip.getStreams()).extracting(s -> s.getPid()).containsExactlyInAnyOrder(VIDEO_PID,
				convertedPid, retainedPid);
		assertThat(SourceFingerprint.sha256(source)).isEqualTo(sourceHash);
		assertThat(SourceFingerprint.sha256(sourceClpi)).isEqualTo(clpiHash);
		assertThat(SourceFingerprint.sha256(sourcePlaylist)).isEqualTo(playlistHash);
	}

	@ParameterizedTest(name = "retain LPCM layout {0} while shrinking video and removing other audio")
	@ValueSource(ints = { 0, 1, 2 })
	void shrinksVideoWithBitExactRetainedLpcmAndRemovedTracks(int retainedIndex) throws Exception {
		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		assumeTrue(ffmpeg != null && ProcessUtils.findFullPath("ffprobe") != null, "FFmpeg and ffprobe required");
		assumeTrue(TsMuxerUtils.isTsMuxeRAvailable(), "Configured tsMuxeR unavailable");
		Path sourceRoot = createDisc(ffmpeg, TsMuxerUtils.resolveTsMuxeRBinary());
		Path source = sourceRoot.resolve("BDMV/STREAM/00000.m2ts");
		Path sourceClpi = sourceRoot.resolve("BDMV/CLIPINF/00000.clpi");
		Path playlist = sourceRoot.resolve("BDMV/PLAYLIST/00000.mpls");
		String sourceHash = SourceFingerprint.sha256(source);
		String clpiHash = SourceFingerprint.sha256(sourceClpi);
		String playlistHash = SourceFingerprint.sha256(playlist);
		int retainedPid = FIRST_AUDIO_PID + retainedIndex;
		Path config = Files.writeString(temp.resolve("retention.json"),
				"{\"audioPids\":[" + retainedPid + "],\"subtitlePids\":[]}");
		Path destination = temp.resolve("destination");
		Path report = temp.resolve("report.json");
		long target = 9_000_000;
		Path mutatedCache = null;
		var args = new ArrayList<>(java.util.List.of("--disc-root", sourceRoot.toString(), "--clip-id", "00000",
				"--config", config.toString(), "--target-bytes", Long.toString(target), "--engine", "FFMPEG",
				"--output", destination.toString(), "--report", report.toString()));
		if (retainedIndex == 0)
			args.add("--defer");
		new M2tsShrinkCli.Shrink().run(args.toArray(String[]::new));
		if (retainedIndex == 0) {
			Path marker;
			Path batch;
			try (var paths = Files.walk(destination.resolve(".brts-shrink"))) {
				var all = paths.toList();
				marker = all.stream().filter(p -> p.getFileName().toString().equals(ExtractionCache.FILE_NAME))
						.findFirst().orElseThrow();
				batch = all.stream().filter(p -> p.getFileName().toString().equals("batch-run.json")).findFirst()
						.orElseThrow();
			}
			var reference = ExtractionCache.reference(marker);
			var cache = ExtractionCache.validate(reference);
			Path cachedLpcm = cache.directory().resolve(timing(cache.timing(), retainedPid).fileName());
			mutatedCache = cachedLpcm;
			var identity = ExtractionCache.identity(cachedLpcm);
			var modified = Files.getLastModifiedTime(cachedLpcm);
			byte[] bytes = Files.readAllBytes(cachedLpcm);
			bytes[20] ^= 1;
			Files.write(cachedLpcm, bytes);
			Files.setLastModifiedTime(cachedLpcm, modified);
			assertThat(ExtractionCache.identity(cachedLpcm)).isEqualTo(identity);
			assertThat(ExtractionCache.validate(reference)).isNotNull();
			new BatchRunCli.Run(BrtsMain::getLevels, temp.resolve("batch-state")).runDescriptor(batch, false);
		}
		var plan = JsonMapperFactory.get().readValue(report.toFile(), M2tsShrinkPlan.class);
		assertThat(plan.decision()).isEqualTo(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		assertThat(plan.removedPids()).hasSize(2).doesNotContain(retainedPid);
		Path output = destination.resolve("BDMV/STREAM/00000.m2ts");
		Path outputClpi = destination.resolve("BDMV/CLIPINF/00000.clpi");
		assertThat(output).isNotEmptyFile();
		assertThat(outputClpi).isNotEmptyFile();
		assertThat(Files.size(output)).isLessThanOrEqualTo(target).isLessThan(Files.size(source));
		var sourceInfo = new M2tsParser().parse(source);
		var outputInfo = new M2tsParser().parse(output);
		assertThat(outputInfo.getStreams()).extracting(s -> s.getPid()).containsExactlyInAnyOrder(VIDEO_PID,
				retainedPid);
		assertThat(outputInfo.getStreams()).filteredOn(s -> s.getPid() == retainedPid).singleElement()
				.satisfies(s -> assertThat(s.getCodingType()).isEqualTo(StreamCodingType.LPCM));
		var originalClip = new ClipInfoParser().parse(sourceClpi);
		var outputClip = new ClipInfoParser().parse(outputClpi);
		assertThat(outputClip.getStreams()).extracting(s -> s.getPid()).containsExactlyInAnyOrder(VIDEO_PID,
				retainedPid);
		assertThat(outputClip.getStreams()).filteredOn(s -> s.getPid() == retainedPid).singleElement()
				.satisfies(s -> assertThat(s.getCodingType()).isEqualTo(StreamCodingType.LPCM));
		assertThat(outputClip.getTsRecordingStartPts()).isEqualTo(originalClip.getTsRecordingStartPts());
		assertThat(outputClip.getTsRecordingEndPts()).isEqualTo(originalClip.getTsRecordingEndPts());
		assertThat(outputClip.getNumSourcePackets()).isEqualTo(Files.size(output) / 192);
		Path sourceEs = temp.resolve("source-es");
		Path outputEs = temp.resolve("output-es");
		new M2tsExtractor().extract(source, sourceInfo, sourceEs, null, true);
		new M2tsExtractor().extract(output, outputInfo, outputEs, null, true);
		var sourceTiming = M2tsTiming.read(sourceEs.resolve(M2tsTimingManifest.FILE_NAME));
		var outputTiming = M2tsTiming.read(outputEs.resolve(M2tsTimingManifest.FILE_NAME));
		var before = timing(sourceTiming, retainedPid);
		var after = timing(outputTiming, retainedPid);
		assertThat(after.firstPts90k()).isEqualTo(before.firstPts90k());
		assertThat(after.pesTimings().stream().map(p -> p.pts90k()).toList())
				.isEqualTo(before.pesTimings().stream().map(p -> p.pts90k()).toList());
		assertThat(Files.mismatch(sourceEs.resolve(before.fileName()), outputEs.resolve(after.fileName())))
				.isEqualTo(-1);
		if (mutatedCache != null)
			assertThat(Files.mismatch(mutatedCache, outputEs.resolve(after.fileName()))).isNotEqualTo(-1);
		var original = BlurayLpcmInspector.inspect(sourceEs.resolve(before.fileName()), before);
		var retained = BlurayLpcmInspector.inspect(outputEs.resolve(after.fileName()), after);
		assertThat(retained.format()).isEqualTo(original.format());
		assertThat(retained.format().channels()).isEqualTo(TONES[retainedIndex].length);
		assertThat(retained.format().sampleRateHz()).isEqualTo(RATE);
		assertThat(retained.sampleCount()).isEqualTo(original.sampleCount());
		assertThat(retained.duration90k()).isEqualTo(original.duration90k());
		var beforeVideo = timing(sourceTiming, VIDEO_PID);
		var afterVideo = timing(outputTiming, VIDEO_PID);
		assertThat(afterVideo.pesTimings().stream().map(p -> p.pts90k()).sorted().toList())
				.isEqualTo(beforeVideo.pesTimings().stream().map(p -> p.pts90k()).sorted().toList());
		assertThat(Files.mismatch(sourceEs.resolve(beforeVideo.fileName()), outputEs.resolve(afterVideo.fileName())))
				.isNotEqualTo(-1);
		assertThat(SourceFingerprint.sha256(source)).isEqualTo(sourceHash);
		assertThat(SourceFingerprint.sha256(sourceClpi)).isEqualTo(clpiHash);
		assertThat(SourceFingerprint.sha256(playlist)).isEqualTo(playlistHash);
	}

	private Path createDisc(String ffmpeg, String muxer) throws Exception {
		Path video = temp.resolve("video.h264");
		run("video", ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", "-f", "lavfi", "-i",
				"testsrc2=size=1280x720:rate=24", "-t", "8", "-c:v", "libx264", "-threads", "1", "-preset", "fast",
				"-b:v", "8000k", "-bf", "0", "-g", "24", "-pix_fmt", "yuv420p", "-color_primaries", "bt709",
				"-color_trc", "bt709", "-colorspace", "bt709", "-color_range", "tv", "-x264-params",
				"aud=1:repeat-headers=1:scenecut=0:slices=4", "-f", "h264", video.toString());
		StringBuilder meta = new StringBuilder("MUXOPT --blu-ray --new-audio-pes --vbr --vbv-len=500\n")
				.append("V_MPEG4/ISO/AVC, \"").append(video).append("\", fps=24\n");
		for (int i = 0; i < TONES.length; i++) {
			Path wav = temp.resolve("audio-" + i + ".wav");
			var expressions = new ArrayList<String>();
			for (int frequency : TONES[i])
				expressions.add("0.15*sin(2*PI*" + frequency + "*t)");
			String source = "aevalsrc=" + String.join("|", expressions) + ":s=" + RATE + ":d=8:channel_layout="
					+ LAYOUTS[i];
			run("audio-" + i, ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", "-f", "lavfi", "-i", source,
					"-c:a", "pcm_s16le", wav.toString());
			meta.append("A_LPCM, \"").append(wav).append("\", lang=eng\n");
		}
		Path metaFile = Files.writeString(temp.resolve("source.meta"), meta.toString());
		Path root = temp.resolve("source");
		run("mux", muxer, metaFile.toString(), root.toString());
		return root;
	}

	private M2tsTimingManifest.StreamTiming timing(M2tsTimingManifest manifest, int pid) {
		return manifest.streams().stream().filter(s -> s.pid() == pid).findFirst().orElseThrow();
	}

	private void run(String name, String... command) throws Exception {
		Path log = temp.resolve(name + ".log");
		Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
		try {
			assertThat(process.waitFor(90, TimeUnit.SECONDS)).as("%s timed out; %s", name, log).isTrue();
			assertThat(process.exitValue()).as("%s: %s", name, Files.readString(log)).isZero();
		} finally {
			process.destroyForcibly();
		}
	}
}
