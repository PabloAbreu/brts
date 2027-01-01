/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-cli/src/test/java/org/brts/cli/low/M2tsShrinkCliTest.java' is part of BRTS.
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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Lesser Public License for more details.
 * 
 * You should have received a copy of the GNU General Lesser Public
 * License along with this program.  If not, see
 * <http://www.gnu.org/licenses/lgpl-3.0.html>.
 * ===_LICENSE_END_===
 */

package org.brts.cli.low;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.brts.cli.LowLevelDispatcher;
import org.brts.common.json.JsonMapperFactory;
import org.brts.common.m2ts.ExtractionCache;
import org.brts.common.m2ts.M2tsTiming;
import org.brts.common.m2ts.TargetRootWorkspace;
import org.brts.common.m2ts.model.M2tsDescriptor;
import org.brts.common.m2ts.model.M2tsInfo;
import org.brts.common.m2ts.model.M2tsStreamInfo;
import org.brts.common.m2ts.model.M2tsTimingManifest;
import org.brts.common.model.StreamCodingType;
import org.brts.common.validation.DescriptorValidationException;
import org.brts.common.validation.DescriptorValidator;
import org.brts.lowlevel.batch.BatchRunDescriptor;
import org.brts.lowlevel.shrink.M2tsShrinkCache;
import org.brts.lowlevel.shrink.M2tsShrinkConfig;
import org.brts.lowlevel.shrink.M2tsShrinkInventory;
import org.brts.lowlevel.shrink.M2tsShrinkPlan;
import org.brts.lowlevel.shrink.M2tsShrinkPlanner;
import org.brts.lowlevel.utils.video.VideoConversionParams.Engine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class M2tsShrinkCliTest {
	@TempDir
	Path temp;

	@Test
	void deferredWritesPlannerReportAndCachedBatchWithoutEncodingOrMuxing() throws Exception {
		var options = conversionOptions();
		options.defer = true;
		options.report = temp.resolve("report.json").toFile();
		AtomicInteger calls = new AtomicInteger();
		var runner = runner(options, calls);
		runner.execute(options);
		assertThat(calls).hasValue(0);
		Path batchPath = findBatch(options.output);
		assertThat(batchPath.getParent().getParent()).isEqualTo(options.output.resolve(".brts-shrink/00001/jobs"));
		var batch = JsonMapperFactory.get().readValue(batchPath.toFile(), BatchRunDescriptor.class);
		assertThat(batch.getSteps()).extracting(step -> step.getCommand()).containsExactly("video-convert",
				"m2ts-create");
		assertThat(batch.getPreflightSteps()).singleElement().satisfies(step -> {
			assertThat(step.getCommand()).isEqualTo("m2ts-extract");
			assertThat(step.toCommandTokens()).contains("--validate-cache-only", "--cache-reference");
		});
		assertThat(ExtractionCache.validate(
				ExtractionCache.reference(options.output.resolve(".brts-shrink/cache/00001/fixture/cache.json"))))
				.isNotNull();
		assertThat(options.output.resolve("BDMV/STREAM/00001.m2ts")).doesNotExist();
		var report = JsonMapperFactory.get().readValue(options.report, M2tsShrinkPlan.class);
		assertThat(report.decision()).isEqualTo(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
	}

	@Test
	void immediateUsesInjectedBatchExecutor() throws Exception {
		var options = conversionOptions();
		AtomicInteger calls = new AtomicInteger();
		runner(options, calls).execute(options);
		assertThat(calls).hasValue(1);
		assertThat(options.output.resolve("BDMV/STREAM/00001.m2ts")).exists();
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void belowMinimumCopiesCompleteOriginalPairEvenWhenDeferred(boolean defer) throws Exception {
		var options = conversionOptions();
		options.defer = defer;
		options.targetBytes = 100_000;
		options.config
				.setAudioDownconversions(Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.AC3_192_KBPS_STEREO));
		options.report = temp.resolve("skip-report.json").toFile();
		AtomicInteger calls = new AtomicInteger();
		var stderr = new ByteArrayOutputStream();
		PrintStream previous = System.err;
		try (var capture = new PrintStream(stderr)) {
			System.setErr(capture);
			runner(options, calls).execute(options);
		} finally {
			System.setErr(previous);
		}
		var report = JsonMapperFactory.get().readValue(options.report, M2tsShrinkPlan.class);
		assertThat(report.decision()).isEqualTo(M2tsShrinkPlan.Decision.VIDEO_BITRATE_BELOW_MINIMUM);
		assertThat(stderr.toString()).contains(report.warnings().getLast(), "all streams unchanged", "no batch created",
				"extraction cache retained");
		assertThat(calls).hasValue(0);
		assertThat(Files.readAllBytes(options.output.resolve("BDMV/STREAM/00001.m2ts")))
				.isEqualTo(Files.readAllBytes(options.discRoot.resolve("BDMV/STREAM/00001.m2ts")));
		assertThat(Files.readAllBytes(options.output.resolve("BDMV/CLIPINF/00001.clpi")))
				.isEqualTo(Files.readAllBytes(options.discRoot.resolve("BDMV/CLIPINF/00001.clpi")));
		assertThat(options.output.resolve(".brts-shrink/cache/00001/fixture/cache.json")).exists();
		try (var paths = Files.walk(options.output)) {
			assertThat(paths.filter(path -> path.getFileName().toString().equals("batch-run.json")
					|| path.getFileName().toString().startsWith(".brts-skip-")).toList()).isEmpty();
		}
	}

	@ParameterizedTest
	@ValueSource(strings = { "stream", "clpi", "symlink", "dangling" })
	void skipNeverOverwritesExistingDestinations(String kind) throws Exception {
		var options = conversionOptions();
		options.targetBytes = 200_000;
		Path stream = options.output.resolve("BDMV/STREAM/00001.m2ts");
		Path clpi = options.output.resolve("BDMV/CLIPINF/00001.clpi");
		Files.createDirectories(stream.getParent());
		Files.createDirectories(clpi.getParent());
		Path existing = kind.equals("clpi") ? clpi : stream;
		Path sentinel = temp.resolve("sentinel");
		Files.writeString(sentinel, "untouched");
		if (kind.equals("symlink") || kind.equals("dangling")) {
			Files.createSymbolicLink(existing, kind.equals("symlink") ? sentinel : temp.resolve("missing"));
		} else {
			Files.writeString(existing, "untouched");
		}
		AtomicInteger calls = new AtomicInteger();
		assertThatThrownBy(() -> runner(options, calls).execute(options)).isInstanceOf(IOException.class);
		assertThat(calls).hasValue(0);
		assertThat(Files.exists(existing, LinkOption.NOFOLLOW_LINKS)).isTrue();
		assertThat(Files.readString(sentinel)).isEqualTo("untouched");
		if (!Files.isSymbolicLink(existing))
			assertThat(Files.readString(existing)).isEqualTo("untouched");
		assertThat(Files.exists(existing.equals(stream) ? clpi : stream, LinkOption.NOFOLLOW_LINKS)).isFalse();
	}

	@Test
	void skipRejectsInventoryFromDifferentSource() throws Exception {
		var options = conversionOptions();
		options.targetBytes = 200_000;
		Path other = Files.createDirectories(temp.resolve("other")).resolve("00001.m2ts");
		Files.copy(options.discRoot.resolve("BDMV/STREAM/00001.m2ts"), other);
		var runner = new M2tsShrinkCli.Shrink((root, clip, config, output, work) -> {
			var cache = syntheticCache(root, clip, config, output, work);
			var inventory = cache.inventory();
			return new M2tsShrinkCache.Prepared(new M2tsShrinkInventory(other, inventory.clpiPath(),
					inventory.sourceBytes(), inventory.duration90k(), inventory.tracks()), cache.cache());
		}, new M2tsShrinkPlanner(), batch -> {
			throw new AssertionError("Must not execute a batch");
		});
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IOException.class)
				.hasMessageContaining("source root");
		assertThat(options.output.resolve("BDMV/STREAM/00001.m2ts")).doesNotExist();
		assertThat(options.output.resolve("BDMV/CLIPINF/00001.clpi")).doesNotExist();
	}

	@Test
	void skipRejectsDestinationDirectorySymlinkEscapingOutput() throws Exception {
		var options = conversionOptions();
		options.targetBytes = 200_000;
		Path outside = Files.createDirectories(temp.resolve("outside"));
		Files.createDirectories(options.output.resolve("BDMV"));
		Files.createSymbolicLink(options.output.resolve("BDMV/STREAM"), outside);
		assertThatThrownBy(() -> runner(options, new AtomicInteger()).execute(options)).isInstanceOf(IOException.class)
				.hasMessageContaining("inside target root");
		assertThat(outside.resolve("00001.m2ts")).doesNotExist();
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void skipReportCannotOverwritePair(boolean sourceReport) throws Exception {
		var options = conversionOptions();
		options.targetBytes = 200_000;
		Path source = options.discRoot.resolve("BDMV/STREAM/00001.m2ts");
		byte[] original = Files.readAllBytes(source);
		options.report = (sourceReport ? source : options.output.resolve("BDMV/CLIPINF/00001.clpi")).toFile();
		assertThatThrownBy(() -> runner(options, new AtomicInteger()).execute(options)).isInstanceOf(IOException.class)
				.hasMessageContaining("report must not overwrite");
		assertThat(Files.readAllBytes(source)).isEqualTo(original);
		assertThat(options.output.resolve("BDMV/STREAM/00001.m2ts")).doesNotExist();
		assertThat(options.output.resolve("BDMV/CLIPINF/00001.clpi")).doesNotExist();
	}

	static Stream<Arguments> reportAliases() {
		return Stream.of(M2tsShrinkPlan.Decision.values())
				.flatMap(
						decision -> Stream.of(true, false)
								.flatMap(source -> Stream.of(true, false)
										.flatMap(stream -> Stream
												.of("direct", "symlink", "directory-symlink", "hardlink")
												.map(alias -> Arguments.of(decision, source, stream, alias)))));
	}

	@ParameterizedTest
	@MethodSource("reportAliases")
	void reportCannotOverwritePairForAnyDecision(M2tsShrinkPlan.Decision decision, boolean sourcePair,
			boolean streamFile, String alias) throws Exception {
		var options = conversionOptions();
		configureDecision(options, decision);
		Path sourceStream = options.discRoot.resolve("BDMV/STREAM/00001.m2ts");
		Path sourceClpi = options.discRoot.resolve("BDMV/CLIPINF/00001.clpi");
		byte[] originalStream = Files.readAllBytes(sourceStream);
		byte[] originalClpi = Files.readAllBytes(sourceClpi);
		Path pairFile = (sourcePair ? options.discRoot : options.output)
				.resolve(streamFile ? "BDMV/STREAM/00001.m2ts" : "BDMV/CLIPINF/00001.clpi");
		if (!sourcePair) {
			Files.createDirectories(pairFile.getParent());
			Files.writeString(pairFile, "destination sentinel");
		}
		byte[] pairBytes = Files.readAllBytes(pairFile);
		Path report = switch (alias) {
		case "direct" -> pairFile;
		case "symlink" -> Files.createSymbolicLink(temp.resolve("report-link"), pairFile);
		case "directory-symlink" ->
			Files.createSymbolicLink(temp.resolve("report-dir"), pairFile.getParent()).resolve(pairFile.getFileName());
		case "hardlink" -> Files.createLink(temp.resolve("report-link"), pairFile);
		default -> throw new AssertionError(alias);
		};
		options.report = report.toFile();
		AtomicInteger calls = new AtomicInteger();
		var runner = new M2tsShrinkCli.Shrink((root, clip, config, output, work) -> {
			var cache = syntheticCache(root, clip, config, output, work);
			assertThat(new M2tsShrinkPlanner()
					.plan(cache.inventory(), clip, config, options.targetBytes, options.engine).decision())
					.isEqualTo(decision);
			return cache;
		}, new M2tsShrinkPlanner(), batch -> calls.incrementAndGet());
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IOException.class)
				.hasMessageContaining("report must not overwrite");
		assertThat(calls).hasValue(0);
		assertThat(Files.readAllBytes(sourceStream)).isEqualTo(originalStream);
		assertThat(Files.readAllBytes(sourceClpi)).isEqualTo(originalClpi);
		assertThat(Files.readAllBytes(pairFile)).isEqualTo(pairBytes);
	}

	@ParameterizedTest
	@EnumSource(M2tsShrinkPlan.Decision.class)
	void reportCannotOccupyFutureDestinationPair(M2tsShrinkPlan.Decision decision) throws Exception {
		var options = conversionOptions();
		configureDecision(options, decision);
		Path destination = options.output.resolve("BDMV/CLIPINF/00001.clpi");
		Files.createDirectories(destination.getParent());
		Path alias = Files.createSymbolicLink(temp.resolve("destination-link"), destination.getParent());
		options.report = alias.resolve(destination.getFileName()).toFile();
		assertThatThrownBy(() -> runner(options, new AtomicInteger()).execute(options)).isInstanceOf(IOException.class)
				.hasMessageContaining("report must not overwrite");
		assertThat(destination).doesNotExist();
		assertThat(options.output.resolve("BDMV/STREAM/00001.m2ts")).doesNotExist();
	}

	private void configureDecision(M2tsShrinkCli.Options options, M2tsShrinkPlan.Decision decision) {
		switch (decision) {
		case VIDEO_BITRATE_BELOW_MINIMUM -> options.targetBytes = 100_000;
		case VIDEO_CONVERSION_REQUIRED -> options.targetBytes = 1_000_000;
		case AUDIO_PID_REMOVAL_FITS_ESTIMATE -> {
			options.targetBytes = 1_300_000;
			options.config.setAudioPids(List.of());
		}
		case AUDIO_CONVERSION_FITS_ESTIMATE -> {
			options.targetBytes = 1_600_000;
			options.config
					.setAudioDownconversions(Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.AC3_192_KBPS_STEREO));
		}
		}
	}

	@Test
	void skipRollsBackFirstPublicationWhenSecondLinkFails() throws Exception {
		var options = conversionOptions();
		options.targetBytes = 200_000;
		Path clpi = options.output.resolve("BDMV/CLIPINF/00001.clpi");
		TargetRootWorkspace.prepare(options.discRoot, options.output, options.workDir);
		var cache = syntheticCache(options.discRoot, options.clipId, options.config, options.output, options.workDir);
		assertThatThrownBy(() -> M2tsShrinkCli.Shrink.copyOriginalPair(options, cache.inventory(),
				cache.cache().reference(), (target, staged) -> {
					if (target.equals(clpi))
						throw new IOException("simulated second publication failure");
					Files.createLink(target, staged);
				})).isInstanceOf(IOException.class).hasMessageContaining("simulated second publication failure");
		assertThat(options.output.resolve("BDMV/STREAM/00001.m2ts")).doesNotExist();
		assertThat(clpi).doesNotExist();
		try (var paths = Files.walk(options.output)) {
			assertThat(paths.filter(path -> path.getFileName().toString().startsWith(".brts-skip-")).toList())
					.isEmpty();
		}
	}

	@Test
	void skipRollbackPreservesAnUnrelatedReplacement() throws Exception {
		var options = conversionOptions();
		TargetRootWorkspace.prepare(options.discRoot, options.output, options.workDir);
		var cache = syntheticCache(options.discRoot, options.clipId, options.config, options.output, options.workDir);
		Path stream = options.output.resolve("BDMV/STREAM/00001.m2ts");
		assertThatThrownBy(() -> M2tsShrinkCli.Shrink.copyOriginalPair(options, cache.inventory(),
				cache.cache().reference(), (target, staged) -> {
					if (target.equals(stream)) {
						Files.createLink(target, staged);
					} else {
						Files.delete(stream);
						Files.writeString(stream, "replacement");
						throw new IOException("publication failed");
					}
				})).isInstanceOf(IOException.class).hasMessageContaining("publication failed").satisfies(failure -> {
					assertThat(failure.getSuppressed()).hasSize(1);
					assertThat(failure.getSuppressed()[0])
							.hasMessageContaining("Refusing to remove unrelated destination");
				});
		assertThat(Files.readString(stream)).isEqualTo("replacement");
		assertThat(options.output.resolve("BDMV/CLIPINF/00001.clpi")).doesNotExist();
	}

	@Test
	void videoDecisionRequiresOutputEvenWhenDeferredBeforeCacheResolution() throws Exception {
		var options = conversionOptions();
		options.defer = true;
		var runner = noResolutionRunner();
		options.output = null;
		assertThatThrownBy(() -> runner.execute(options)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("--output is required");
	}

	@Test
	void nonVideoDecisionRequiresOutputBeforeCacheResolution() throws Exception {
		var options = conversionOptions();
		options.targetBytes = 20_000_000;
		options.output = null;
		assertThatThrownBy(() -> noResolutionRunner().execute(options)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("--output is required");
	}

	@Test
	void noVideoDecisionRetainsSelectedCacheWithoutBatchOrEncoding() throws Exception {
		var options = conversionOptions();
		options.targetBytes = 1_300_000;
		options.config.setAudioPids(List.of());
		options.report = temp.resolve("no-video-report.json").toFile();
		AtomicInteger calls = new AtomicInteger();
		runner(options, calls).execute(options);
		assertThat(calls).hasValue(0);
		var report = JsonMapperFactory.get().readValue(options.report, M2tsShrinkPlan.class);
		assertThat(report.decision()).isEqualTo(M2tsShrinkPlan.Decision.AUDIO_PID_REMOVAL_FITS_ESTIMATE);
		assertThat(report.exactDroppedTransportBytes()).isEqualTo(4000 * 192L);
		var cached = ExtractionCache.validate(
				ExtractionCache.reference(options.output.resolve(".brts-shrink/cache/00001/fixture/cache.json")));
		assertThat(cached.manifest().pids()).containsExactly(0x1011);
		assertThat(cached.directory().resolve("pid_1011.h264")).isNotEmptyFile();
		try (var paths = Files.walk(options.output)) {
			assertThat(paths.filter(path -> path.getFileName().toString().equals("batch-run.json")).toList()).isEmpty();
		}
		assertThat(options.output.resolve("BDMV/STREAM/00001.m2ts")).doesNotExist();
	}

	@Test
	void audioDownconversionFitBuildsAudioOnlyMuxBatch() throws Exception {
		var options = conversionOptions();
		options.targetBytes = 1_600_000;
		options.config
				.setAudioDownconversions(Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.AC3_192_KBPS_STEREO));
		options.report = temp.resolve("audio-only-report.json").toFile();
		AtomicInteger calls = new AtomicInteger();
		runner(options, calls).execute(options);
		assertThat(calls).hasValue(1);
		var report = JsonMapperFactory.get().readValue(options.report, M2tsShrinkPlan.class);
		assertThat(report.decision()).isEqualTo(M2tsShrinkPlan.Decision.AUDIO_CONVERSION_FITS_ESTIMATE);
		Path batchPath = findBatch(options.output);
		var batch = JsonMapperFactory.get().readValue(batchPath.toFile(), BatchRunDescriptor.class);
		assertThat(batch.getSteps()).extracting(step -> step.getCommand()).containsExactly("audio-convert",
				"m2ts-create");
		var mux = JsonMapperFactory.get().readValue(batchPath.getParent().resolve("m2ts-descriptor.json").toFile(),
				M2tsDescriptor.class);
		assertThat(mux.getStreams().get(0).getFile()).endsWith("pid_1011.h264");
		assertThat(mux.getStreams().get(1).getStreamTypeByte()).isEqualTo(0x81);
	}

	@Test
	void rejectsOutsideWorkspaceBeforeCacheResolution() throws Exception {
		var options = conversionOptions();
		options.workDir = temp.resolve("outside-work");
		assertThatThrownBy(() -> noResolutionRunner().execute(options)).isInstanceOf(IOException.class)
				.hasMessageContaining("inside target root");
	}

	@Test
	void rejectsSourceOutputOverlapBeforeCacheResolution() throws Exception {
		var options = conversionOptions();
		options.output = options.discRoot.resolve("output");
		assertThatThrownBy(() -> noResolutionRunner().execute(options)).isInstanceOf(IOException.class)
				.hasMessageContaining("non-overlapping");
	}

	private M2tsShrinkCli.Shrink noResolutionRunner() {
		return new M2tsShrinkCli.Shrink((root, clip, config, output, work) -> {
			throw new AssertionError("Must reject options before cache/source resolution");
		}, new M2tsShrinkPlanner(), batch -> {
			throw new AssertionError("Must not execute a batch");
		});
	}

	private M2tsShrinkCli.Options conversionOptions() throws Exception {
		var options = new M2tsShrinkCli.Options();
		options.discRoot = temp.resolve("source");
		Files.createDirectories(options.discRoot.resolve("BDMV/STREAM"));
		Files.createDirectories(options.discRoot.resolve("BDMV/CLIPINF"));
		byte[] packets = new byte[10_000 * 192];
		for (int index = 0; index < 10_000; index++) {
			int pid = index < 5000 ? 0x1011 : index < 9000 ? 0x1100 : 0x1FFF;
			int offset = index * 192;
			packets[offset + 4] = 0x47;
			packets[offset + 5] = (byte) (pid >> 8);
			packets[offset + 6] = (byte) pid;
			packets[offset + 7] = 0x10;
		}
		Files.write(options.discRoot.resolve("BDMV/STREAM/00001.m2ts"), packets);
		Files.write(options.discRoot.resolve("BDMV/CLIPINF/00001.clpi"), new byte[1]);
		options.clipId = "00001";
		options.config = new M2tsShrinkConfig();
		options.targetBytes = 1_000_000;
		options.engine = Engine.FFMPEG;
		options.output = temp.resolve("destination");
		return options;
	}

	private M2tsShrinkCli.Shrink runner(M2tsShrinkCli.Options options, AtomicInteger calls) throws Exception {
		Path destination = options.output;
		return new M2tsShrinkCli.Shrink(this::syntheticCache, new M2tsShrinkPlanner(), batch -> {
			calls.incrementAndGet();
			assertThat(batch).exists();
			Path output = destination.resolve("BDMV/STREAM/00001.m2ts");
			Path clpi = destination.resolve("BDMV/CLIPINF/00001.clpi");
			Files.createDirectories(output.getParent());
			Files.createDirectories(clpi.getParent());
			Files.write(output, new byte[192]);
			Files.write(clpi, new byte[1]);
		}, path -> {
			throw new AssertionError("Cache-backed preparation must not reread source metadata");
		});
	}

	/** Real pinned metadata/artifacts; synthetic media is never encoded by these orchestration tests. */
	private M2tsShrinkCache.Prepared syntheticCache(Path root, String clip, M2tsShrinkConfig config, Path output,
			Path work) throws IOException {
		Path source = root.resolve("BDMV/STREAM/" + clip + ".m2ts").toRealPath();
		Path clpi = root.resolve("BDMV/CLIPINF/" + clip + ".clpi").toRealPath();
		var video = new M2tsStreamInfo();
		video.setPid(0x1011);
		video.setCodingType(StreamCodingType.H264_AVC);
		video.setStreamTypeByte(0x1B);
		video.setVideoFormat(6);
		video.setFrameRateFps(24.0);
		var audio = new M2tsStreamInfo();
		audio.setPid(0x1100);
		audio.setCodingType(StreamCodingType.DOLBY_AC3);
		audio.setStreamTypeByte(0x81);
		audio.setLanguage("eng");
		audio.setChannels(6);
		audio.setSampleRateHz(48_000);
		var info = new M2tsInfo();
		info.setSourcePath(source.toString());
		info.setTotalPackets(10_000);
		info.setStreams(List.of(video, audio));
		var inventory = new M2tsShrinkInventory(source, clpi, Files.size(source), 90_000, List.of(
				new M2tsShrinkInventory.Track(0x1011, StreamCodingType.H264_AVC, null, null, 5000),
				new M2tsShrinkInventory.Track(0x1100, StreamCodingType.DOLBY_AC3, "eng", null, 4000, 6, 48_000)));
		Path directory = Files.createDirectories(output.resolve(".brts-shrink/cache/" + clip + "/fixture"))
				.toRealPath();
		var timings = new ArrayList<M2tsTimingManifest.StreamTiming>();
		for (var stream : info.getStreams()) {
			if (stream.getCodingType().isAudio() && config.getAudioPids() != null
					&& !config.getAudioPids().contains(stream.getPid()))
				continue;
			String name = stream.getCodingType().isVideo() ? "pid_1011.h264" : "pid_1100.ac3";
			Files.write(directory.resolve(name), new byte[] { 1, 2 });
			timings.add(new M2tsTimingManifest.StreamTiming(stream.getPid(), name, stream.getCodingType(), 0L, null,
					List.of(new M2tsTimingManifest.PesTiming(0, 0, 0L, null)), List.of()));
		}
		M2tsTiming.write(directory.resolve(M2tsTimingManifest.FILE_NAME), new M2tsTimingManifest(2, source.toString(),
				Files.size(source), null, timings, null, Map.of(0x1011, 5000L, 0x1100, 4000L, 0x1FFF, 1000L)));
		Map<String, ExtractionCache.Identity> artifacts = new LinkedHashMap<>();
		var names = new ArrayList<>(timings.stream().map(M2tsTimingManifest.StreamTiming::fileName).toList());
		names.add(M2tsTimingManifest.FILE_NAME);
		for (String name : names) {
			var identity = ExtractionCache.identity(directory.resolve(name));
			artifacts.put(name,
					new ExtractionCache.Identity(name, identity.size(), identity.modified(), identity.fileKey()));
		}
		Path marker = directory.resolve(ExtractionCache.FILE_NAME);
		ExtractionCache.write(marker, new ExtractionCache.Manifest(ExtractionCache.VERSION,
				output.toRealPath().toString(), ExtractionCache.identity(source), ExtractionCache.identity(clpi), info,
				timings.stream().map(M2tsTimingManifest.StreamTiming::pid).sorted().toList(), artifacts, 90_000));
		return new M2tsShrinkCache.Prepared(inventory, ExtractionCache.validate(ExtractionCache.reference(marker)));
	}

	private Path findBatch(Path output) throws IOException {
		try (var paths = Files.walk(output)) {
			var batches = paths.filter(path -> path.getFileName().toString().equals("batch-run.json")).toList();
			assertThat(batches).hasSize(1);
			return batches.getFirst();
		}
	}

	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = { "1234", "123456", "abcde", " 0001" })
	void rejectsInvalidClipIds(String clipId) {
		var options = new M2tsShrinkCli.Options();
		options.clipId = clipId;
		options.targetBytes = 1;
		assertThatThrownBy(() -> DescriptorValidator.validateOrThrow(options, "options"))
				.isInstanceOf(DescriptorValidationException.class)
				.hasMessageContaining("--clip-id must contain exactly five digits");
	}

	@ParameterizedTest
	@ValueSource(longs = { 0, -1, Long.MIN_VALUE })
	void rejectsNonPositiveTargetBytes(long targetBytes) {
		var options = new M2tsShrinkCli.Options();
		options.clipId = "00001";
		options.targetBytes = targetBytes;
		assertThatThrownBy(() -> DescriptorValidator.validateOrThrow(options, "options"))
				.isInstanceOf(DescriptorValidationException.class)
				.hasMessageContaining("--target-bytes must be positive");
	}

	@Test
	void acceptsValidClipIdAndPositiveTargetBytes() {
		var options = new M2tsShrinkCli.Options();
		options.clipId = "00001";
		options.targetBytes = 1;
		DescriptorValidator.validateOrThrow(options, "options");
	}

	@Test
	void commandIsRegisteredAtLowLevel() {
		assertThat(LowLevelDispatcher.getLevelDispatcher().getRunners())
				.anyMatch(runner -> runner.getCommandName().equals("m2ts-shrink"));
	}

	@Test
	void helpExplainsDeferredBehaviorAndRequiredInputs() {
		var runner = new M2tsShrinkCli.Shrink();
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		runner.printUsage(new PrintStream(bytes));
		String usage = bytes.toString().replaceAll("\\s+", " ");
		assertThat(usage).contains("--defer").contains("--disc-root").contains("--clip-id").contains("--config")
				.contains("--target-bytes").contains("--engine").contains("--output").contains("--work-dir")
				.contains("extraction cache").contains("always required").contains("jobs/<key>");
	}
}
