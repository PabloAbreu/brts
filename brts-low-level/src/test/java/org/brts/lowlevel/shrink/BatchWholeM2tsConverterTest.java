/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/test/java/org/brts/lowlevel/shrink/BatchWholeM2tsConverterTest.java' is part of BRTS.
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

package org.brts.lowlevel.shrink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.CALLS_REAL_METHODS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.brts.common.json.JsonMapperFactory;
import org.brts.common.m2ts.ExtractionCache;
import org.brts.common.m2ts.M2tsTiming;
import org.brts.common.m2ts.SourceFingerprint;
import org.brts.common.m2ts.model.M2tsDescriptor;
import org.brts.common.m2ts.model.M2tsInfo;
import org.brts.common.m2ts.model.M2tsStreamInfo;
import org.brts.common.m2ts.model.M2tsTimingManifest;
import org.brts.common.model.StreamCodingType;
import org.brts.common.utils.BrtsFileConfig;
import org.brts.lowlevel.batch.BatchRunDescriptor;
import org.brts.lowlevel.shrink.WholeM2tsConverter.M2tsConversionRequest;
import org.brts.lowlevel.utils.video.VideoConversionParams.Engine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class BatchWholeM2tsConverterTest {
	@TempDir
	Path temp;

	@ParameterizedTest
	@EnumSource(Engine.class)
	void deferredBatchIsAbsoluteThreeStepPipelineWithoutCallingExecutor(Engine engine) throws Exception {
		var request = request();
		assertThat(request.extractionCache()).isNull();
		AtomicInteger calls = new AtomicInteger();
		var converter = new BatchWholeM2tsConverter(engine, path -> calls.incrementAndGet(), path -> metadata());
		var prepared = converter.prepare(request);
		assertThat(calls).hasValue(0);
		assertThat(prepared.engine()).isEqualTo(engine);
		assertThat(prepared.workspace()).isEqualTo(temp.resolve("output disc/.brts-shrink/00001"));
		assertThat(Files.exists(prepared.workspace().resolve("extracted"))).isFalse();
		assertThat(Files.exists(prepared.outputPath())).isFalse();
		var batch = JsonMapperFactory.get().readValue(prepared.batchDescriptor().toFile(), BatchRunDescriptor.class);
		assertThat(batch.getPreflightSteps()).isEmpty();
		assertThat(batch.getSteps()).extracting(s -> s.getCommand()).containsExactly("m2ts-extract", "video-convert",
				"m2ts-create");
		assertThat(batch.getSteps().get(0).toCommandTokens()).containsExactly("m2ts-extract", "--input",
				request.inventory().m2tsPath().toString(), "--output",
				prepared.workspace().resolve("extracted").toString(), "--pids", "4113,4354,4608", "--preserve-timing",
				"--source-sha256", SourceFingerprint.sha256(request.inventory().m2tsPath()), "--source-clpi",
				request.inventory().clpiPath().toString(), "--source-clpi-sha256",
				SourceFingerprint.sha256(request.inventory().clpiPath()));
		assertThat(batch.getSteps().get(1).toCommandTokens()).containsSubsequence("--codec", "H264_AVC", "--engine",
				engine.name(), "--bitrate-kbps", Integer.toString(prepared.videoBitrateKbps()), "--overwrite");
		assertThat(batch.getSteps().get(2).toCommandTokens()).containsExactly("m2ts-create", "--descriptor",
				prepared.muxDescriptor().toString(), "--output", prepared.outputPath().getParent().toString(), "--clpi",
				prepared.outputClpi().getParent().toString());
		var mux = JsonMapperFactory.get().readValue(prepared.muxDescriptor().toFile(), M2tsDescriptor.class);
		assertThat(mux.getMaximumOutputBytes()).isEqualTo(1_000_000L);
		assertThat(mux.getSourceClpi()).isEqualTo(request.inventory().clpiPath().toString());
		assertThat(mux.getSourceM2tsSha256()).isEqualTo(SourceFingerprint.sha256(request.inventory().m2tsPath()));
		assertThat(mux.getSourceClpiSha256()).isEqualTo(SourceFingerprint.sha256(request.inventory().clpiPath()));
		assertThat(batch.getSteps().get(1).toCommandTokens()).containsSubsequence("--source-frame-rate", "24/1");
		assertThat(mux.getTimingManifest()).endsWith("/extracted/timing.json");
		assertThat(mux.getStreams()).extracting(s -> s.getPid()).containsExactly(0x1011, 0x1102, 0x1200);
		for (var stream : mux.getStreams())
			assertThat(Path.of(stream.getFile()).isAbsolute()).isTrue();
		assertThat(mux.getStreams().get(2).getFile()).endsWith("/extracted/pid_1200.pgs");
	}

	@Test
	void parserFractionalRateIsPassedAsExactRational() throws Exception {
		var request = request();
		var info = metadata();
		info.getStreams().getFirst().setVfr(0x61);
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
		}, path -> info);
		var prepared = converter.prepare(request);
		var batch = JsonMapperFactory.get().readValue(prepared.batchDescriptor().toFile(), BatchRunDescriptor.class);
		assertThat(batch.getSteps().get(1).toCommandTokens()).containsSubsequence("--source-frame-rate", "24000/1001");
	}

	@Test
	void immediateExecutesPreparedBatchAndInspectsPublishedPair() throws Exception {
		var request = request();
		AtomicInteger calls = new AtomicInteger();
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
			calls.incrementAndGet();
			assertThat(path).isAbsolute().exists();
			Path stream = request.destinationRoot().resolve("BDMV/STREAM/00001.m2ts");
			Path clpi = request.destinationRoot().resolve("BDMV/CLIPINF/00001.clpi");
			Files.createDirectories(stream.getParent());
			Files.createDirectories(clpi.getParent());
			Files.write(stream, new byte[192]);
			Files.write(clpi, new byte[1]);
		}, path -> metadata());
		var result = converter.convert(request);
		assertThat(calls).hasValue(1);
		assertThat(result.outputBytes()).isEqualTo(192);
		assertThat(result.outputClpi()).exists();
	}

	@Test
	void separateCeilingIsPersistedWithoutChangingVideoAllocation() throws Exception {
		var original = cachedRequest(false);
		var converter = cachedConverter(Engine.FFMPEG, new AtomicInteger());
		var strict = converter.prepare(original);
		var relaxed = new M2tsConversionRequest(original.inventory(), original.shrinkPlan(), original.config(),
				original.destinationRoot(), null, original.clipId(), false, original.extractionCache(),
				original.inventory().sourceBytes());
		var disc = converter.prepare(relaxed);
		assertThat(disc.workspace()).isNotEqualTo(strict.workspace());
		assertThat(disc.targetBytes()).isEqualTo(strict.targetBytes());
		assertThat(disc.videoBitrateKbps()).isEqualTo(strict.videoBitrateKbps());
		assertThat(JsonMapperFactory.get().readValue(disc.muxDescriptor().toFile(), M2tsDescriptor.class)
				.getMaximumOutputBytes()).isEqualTo(original.inventory().sourceBytes());
		assertThat(JsonMapperFactory.get().readValue(strict.muxDescriptor().toFile(), M2tsDescriptor.class)
				.getMaximumOutputBytes()).isEqualTo(original.shrinkPlan().targetBytes());
		ExtractionCache.validate(original.extractionCache());
	}

	@ParameterizedTest
	@CsvSource({ "false,1000001,false", "true,1000001,true", "true,2000000,true", "true,2000001,false",
			"true,0,false" })
	void publishedSizeUsesExplicitCeilingOrStrictDefault(boolean relaxed, int outputBytes, boolean accepted)
			throws Exception {
		var original = request();
		var request = new M2tsConversionRequest(original.inventory(), original.shrinkPlan(), original.config(),
				original.destinationRoot(), null, original.clipId(), false, null,
				relaxed ? original.inventory().sourceBytes() : null);
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
			Files.write(request.destinationRoot().resolve("BDMV/STREAM/00001.m2ts"), new byte[outputBytes]);
			Files.write(request.destinationRoot().resolve("BDMV/CLIPINF/00001.clpi"), new byte[1]);
		}, path -> metadata());
		if (accepted) {
			assertThat(converter.convert(request).outputBytes()).isEqualTo(outputBytes);
		} else {
			assertThatThrownBy(() -> converter.convert(request)).isInstanceOf(IOException.class)
					.hasMessageContaining("maximum output byte limit");
		}
	}

	@ParameterizedTest
	@ValueSource(longs = { 0, -1 })
	void rejectsNonpositiveExplicitCeiling(long ceiling) throws Exception {
		var original = request();
		assertThatThrownBy(() -> new M2tsConversionRequest(original.inventory(), original.shrinkPlan(),
				original.config(), original.destinationRoot(), null, original.clipId(), false, null, ceiling))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("maximumOutputBytes must be positive");
	}

	@Test
	void executorFailurePropagatesWithoutPublishing() throws Exception {
		var request = request();
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
			throw new IOException("encoder failed");
		}, path -> metadata());
		assertThatThrownBy(() -> converter.convert(request)).isInstanceOf(IOException.class)
				.hasMessage("encoder failed");
		assertThat(request.destinationRoot().resolve("BDMV/STREAM/00001.m2ts")).doesNotExist();
	}

	@Test
	void missingPairAfterExecutorIsFailure() throws Exception {
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
		}, path -> metadata());
		assertThatThrownBy(() -> converter.convert(request())).isInstanceOf(IOException.class)
				.hasMessageContaining("did not publish");
	}

	@Test
	void rejectsSourceRootAndSymlinkAliasesIncludingOutputSubdirectories() throws Exception {
		var original = request();
		Path sourceRoot = temp.resolve("source disc");
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
		}, path -> metadata());
		for (Path root : List.of(sourceRoot, sourceRoot.resolve("nested"))) {
			assertThatThrownBy(() -> converter.prepare(withRoot(original, root))).isInstanceOf(IOException.class)
					.hasMessageContaining("separate");
		}
		Path alias = Files.createSymbolicLink(temp.resolve("alias"), sourceRoot);
		assertThatThrownBy(() -> converter.prepare(withRoot(original, alias.resolve("new"))))
				.isInstanceOf(IOException.class).hasMessageContaining("separate");
		Files.createDirectories(original.destinationRoot().resolve("BDMV"));
		Files.createSymbolicLink(original.destinationRoot().resolve("BDMV/STREAM"), sourceRoot.resolve("BDMV/STREAM"));
		assertThatThrownBy(() -> converter.prepare(original)).isInstanceOf(IOException.class)
				.hasMessageContaining("aliases");
	}

	@Test
	void rejectsWorkspaceSubdirectoryAliasesAndPreexistingDescriptors() throws Exception {
		var request = request();
		Path work = request.destinationRoot().resolve(".brts-shrink/00001");
		Files.createDirectories(work);
		Files.createSymbolicLink(work.resolve("converted"), temp.resolve("source disc/BDMV/STREAM"));
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
		}, path -> metadata());
		assertThatThrownBy(() -> converter.prepare(request)).isInstanceOf(IOException.class)
				.hasMessageContaining("symlink");
		Files.delete(work.resolve("converted"));
		Files.createSymbolicLink(work.resolve("m2ts-descriptor.json"), request.inventory().m2tsPath());
		assertThatThrownBy(() -> converter.prepare(request)).isInstanceOf(IOException.class)
				.hasMessageContaining("already exist");
		assertThat(Files.size(request.inventory().m2tsPath())).isEqualTo(192);
	}

	@Test
	void rejectsPreexistingEitherDestinationWithoutChangingIt() throws Exception {
		var request = request();
		Path clpi = request.destinationRoot().resolve("BDMV/CLIPINF/00001.clpi");
		Files.createDirectories(clpi.getParent());
		Files.writeString(clpi, "existing");
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
		}, path -> metadata());
		assertThatThrownBy(() -> converter.prepare(request)).isInstanceOf(IOException.class)
				.hasMessageContaining("already exists");
		assertThat(Files.readString(clpi)).isEqualTo("existing");
	}

	@Test
	void audioDownconversionRunsBeforeVideoAndUsesOutputCodecMetadata() throws Exception {
		var original = request();
		var config = new M2tsShrinkConfig();
		config.setAudioDownconversions(Map.of(0x1102, M2tsShrinkConfig.AudioDownconversion.AC3_192_KBPS_STEREO));
		var inventory = new M2tsShrinkInventory(original.inventory().m2tsPath(), original.inventory().clpiPath(),
				original.inventory().sourceBytes(), original.inventory().duration90k(),
				List.of(new M2tsShrinkInventory.Track(0x1011, StreamCodingType.H264_AVC, null, null, 1000),
						new M2tsShrinkInventory.Track(0x1102, StreamCodingType.DTS, "eng", null, 100, 2, 48_000),
						new M2tsShrinkInventory.Track(0x1200, StreamCodingType.PRESENTATION_GRAPHICS, "fra", null,
								10)));
		var plan = new M2tsShrinkPlanner().plan(inventory, "00001", config, 1_000_000, Engine.FFMPEG);
		var request = new M2tsConversionRequest(inventory, plan, config, original.destinationRoot(), null, "00001",
				true);
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
		}, path -> metadata());

		var prepared = converter.prepare(request);
		var batch = JsonMapperFactory.get().readValue(prepared.batchDescriptor().toFile(), BatchRunDescriptor.class);
		var mux = JsonMapperFactory.get().readValue(prepared.muxDescriptor().toFile(), M2tsDescriptor.class);
		assertThat(batch.getSteps()).extracting(s -> s.getCommand()).containsExactly("m2ts-extract", "audio-convert",
				"video-convert", "m2ts-create");
		assertThat(batch.getSteps().get(1).toCommandTokens()).containsSubsequence("--mode", "AC3_192_KBPS_STEREO",
				"--metadata-output");
		var convertedAudio = mux.getStreams().get(1);
		assertThat(convertedAudio.getStreamTypeByte()).isEqualTo(StreamCodingType.DOLBY_AC3.getCodingTypeByte());
		assertThat(convertedAudio.getSourceStreamTypeByte()).isEqualTo(StreamCodingType.DTS.getCodingTypeByte());
		assertThat(convertedAudio.getChannels()).isEqualTo(2);
		assertThat(convertedAudio.getSampleRateHz()).isEqualTo(48_000);
		assertThat(convertedAudio.getAudioMetadataFile()).endsWith("audio_pid_1102.json");
		assertThat(batch.getSteps().get(2).toCommandTokens()).containsSubsequence("--shrink-budget",
				prepared.workspace().resolve("video-budget.json").toString());
		var budget = JsonMapperFactory.get().readValue(prepared.workspace().resolve("video-budget.json").toFile(),
				ShrinkVideoBudget.class);
		assertThat(budget.convertedAudioFiles()).containsEntry(0x1102, convertedAudio.getFile());
		assertThat(budget.targetBytes()).isEqualTo(plan.targetBytes());
		assertThat(budget.safetyReserveBytes()).isEqualTo(plan.safetyReserveBytes());
		assertThat(budget.fixedNonvideoTransportBytes()).isEqualTo(10 * 192);
	}

	@ParameterizedTest
	@EnumSource(value = M2tsShrinkConfig.AudioDownconversion.class, names = { "TRUEHD_AC3_CORE", "AC3_640_KBPS_5_1" })
	void trueHdBatchKeepsOperationIdentityAndOnlyEncodesHaveFixedMetadata(M2tsShrinkConfig.AudioDownconversion mode)
			throws Exception {
		var original = request();
		var inventory = new M2tsShrinkInventory(original.inventory().m2tsPath(), original.inventory().clpiPath(),
				original.inventory().sourceBytes(), original.inventory().duration90k(),
				List.of(new M2tsShrinkInventory.Track(0x1011, StreamCodingType.H264_AVC, null, null, 1000),
						new M2tsShrinkInventory.Track(0x1102, StreamCodingType.DOLBY_TRUEHD, "eng", 4000, 100, 8,
								96_000),
						new M2tsShrinkInventory.Track(0x1200, StreamCodingType.PRESENTATION_GRAPHICS, "fra", null,
								10)));
		var info = metadata();
		var sourceAudio = info.getStreams().get(1);
		sourceAudio.setCodingType(StreamCodingType.DOLBY_TRUEHD);
		sourceAudio.setStreamTypeByte(0x83);
		sourceAudio.setChannels(8);
		sourceAudio.setSampleRateHz(96_000);
		var config = new M2tsShrinkConfig();
		config.setAudioDownconversions(Map.of(0x1102, mode));
		var plan = new M2tsShrinkPlanner().plan(inventory, "00001", config, 1_000_000, Engine.FFMPEG);
		var request = new M2tsConversionRequest(inventory, plan, config, original.destinationRoot(), null, "00001",
				true);
		var prepared = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
		}, path -> info).prepare(request);
		var batch = JsonMapperFactory.get().readValue(prepared.batchDescriptor().toFile(), BatchRunDescriptor.class);
		assertThat(batch.getSteps().get(1).toCommandTokens()).containsSubsequence("--mode", mode.name());
		var mux = JsonMapperFactory.get().readValue(prepared.muxDescriptor().toFile(), M2tsDescriptor.class);
		var audio = mux.getStreams().get(1);
		assertThat(audio.getAudioConversionMode()).isEqualTo(mode.name());
		assertThat(audio.getStreamTypeByte()).isEqualTo(0x81);
		assertThat(audio.getSourceStreamTypeByte()).isEqualTo(0x83);
		if (mode == M2tsShrinkConfig.AudioDownconversion.TRUEHD_AC3_CORE) {
			assertThat(audio.getChannels()).isNull();
			assertThat(audio.getSampleRateHz()).isNull();
			assertThat(audio.getBitrateKbps()).isNull();
		} else {
			assertThat(audio.getChannels()).isEqualTo(6);
			assertThat(audio.getSampleRateHz()).isEqualTo(48_000);
			assertThat(audio.getBitrateKbps()).isEqualTo(640);
		}
	}

	@Test
	void ignoresHevcDolbyVisionCompanionPidDuringPreparation() throws Exception {
		var original = request();
		var tracks = new ArrayList<>(original.inventory().tracks());
		tracks.removeIf(track -> track.pid() == 0x1011);
		tracks.add(new M2tsShrinkInventory.Track(0x1011, StreamCodingType.H265_HEVC, null, null, 1000));
		tracks.add(new M2tsShrinkInventory.Track(0x1015, StreamCodingType.H265_HEVC, null, null, 100));
		var inventory = new M2tsShrinkInventory(original.inventory().m2tsPath(), original.inventory().clpiPath(),
				original.inventory().sourceBytes(), original.inventory().duration90k(), tracks);
		var plan = new M2tsShrinkPlanner().plan(inventory, "00001", original.config(), 1_000_000, Engine.FFMPEG);
		var request = new M2tsConversionRequest(inventory, plan, original.config(), original.destinationRoot(), null,
				"00001", true);
		var info = metadata();
		info.setStreams(List.of(stream(0x1011, StreamCodingType.H265_HEVC), stream(0x1015, StreamCodingType.H265_HEVC),
				stream(0x1102, StreamCodingType.DTS), stream(0x1200, StreamCodingType.PRESENTATION_GRAPHICS)));
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
		}, path -> info);

		var prepared = converter.prepare(request);
		var batch = JsonMapperFactory.get().readValue(prepared.batchDescriptor().toFile(), BatchRunDescriptor.class);
		var mux = JsonMapperFactory.get().readValue(prepared.muxDescriptor().toFile(), M2tsDescriptor.class);
		assertThat(batch.getSteps().get(0).toCommandTokens()).containsSubsequence("--pids", "4113,4354,4608");
		assertThat(mux.getStreams()).extracting(s -> s.getPid()).containsExactly(0x1011, 0x1102, 0x1200);
		assertThat(batch.getSteps().get(1).toCommandTokens()).containsSubsequence("--codec", "H265_HEVC");
	}

	@ParameterizedTest
	@EnumSource(value = StreamCodingType.class, names = { "DOLBY_TRUEHD", "DTS_HD", "DTS_HD_MASTER_AUDIO",
			"DTS_EXPRESS" })
	void preparesBluRayDolbyAndDtsVariants(StreamCodingType type) throws Exception {
		var original = request();
		var tracks = new ArrayList<>(original.inventory().tracks());
		tracks.add(new M2tsShrinkInventory.Track(0x1300, type, "eng", null, 50));
		var inventory = new M2tsShrinkInventory(original.inventory().m2tsPath(), original.inventory().clpiPath(),
				original.inventory().sourceBytes(), original.inventory().duration90k(), tracks);
		var plan = new M2tsShrinkPlanner().plan(inventory, "00001", original.config(), 1_000_000, Engine.FFMPEG);
		var request = new M2tsConversionRequest(inventory, plan, original.config(), original.destinationRoot(), null,
				"00001", true);
		var info = metadata();
		var streams = new ArrayList<>(info.getStreams());
		streams.add(stream(0x1300, type));
		info.setStreams(streams);
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
		}, path -> info);

		var prepared = converter.prepare(request);
		var batch = JsonMapperFactory.get().readValue(prepared.batchDescriptor().toFile(), BatchRunDescriptor.class);
		var mux = JsonMapperFactory.get().readValue(prepared.muxDescriptor().toFile(), M2tsDescriptor.class);
		assertThat(batch.getSteps().getFirst().toCommandTokens()).containsSubsequence("--pids", "4113,4354,4864,4608");
		assertThat(mux.getStreams()).anySatisfy(entry -> {
			assertThat(entry.getPid()).isEqualTo(0x1300);
			assertThat(entry.getStreamTypeByte()).isEqualTo(type.getCodingTypeByte());
		});
	}

	@Test
	void rejectsOtherMultiVideoCombinations() throws Exception {
		var original = request();
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
		}, path -> metadata());
		for (var extraVideo : List.of(new M2tsShrinkInventory.Track(0x1015, StreamCodingType.H264_AVC, null, null, 1),
				new M2tsShrinkInventory.Track(0x1016, StreamCodingType.H265_HEVC, null, null, 1),
				new M2tsShrinkInventory.Track(0x1015, StreamCodingType.H265_HEVC, null, null, 1))) {
			var tracks = new ArrayList<>(original.inventory().tracks());
			tracks.add(extraVideo);
			if (extraVideo.pid() == 0x1015 && extraVideo.codingType() == StreamCodingType.H265_HEVC) {
				tracks.add(new M2tsShrinkInventory.Track(0x1016, StreamCodingType.H265_HEVC, null, null, 1));
			}
			var inventory = new M2tsShrinkInventory(original.inventory().m2tsPath(), original.inventory().clpiPath(),
					original.inventory().sourceBytes(), original.inventory().duration90k(), tracks);
			var plan = new M2tsShrinkPlanner().plan(inventory, "00001", original.config(), 1_000_000, Engine.FFMPEG);
			var request = new M2tsConversionRequest(inventory, plan, original.config(), original.destinationRoot(),
					null, "00001", true);
			assertThatThrownBy(() -> converter.prepare(request)).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("Exactly one primary");
		}
	}

	@ParameterizedTest
	@EnumSource(value = StreamCodingType.class, names = { "TEXT_SUBTITLE", "INTERACTIVE_GRAPHICS", "VC1" })
	void rejectsUnsupportedStreams(StreamCodingType type) throws Exception {
		var original = request();
		var tracks = new ArrayList<>(original.inventory().tracks());
		tracks.add(new M2tsShrinkInventory.Track(0x1300, type, "eng", null, 1));
		var inventory = new M2tsShrinkInventory(original.inventory().m2tsPath(), original.inventory().clpiPath(),
				2_000_000, 90_000, tracks);
		var plan = new M2tsShrinkPlanner().plan(inventory, "00001", original.config(), 1_000_000, Engine.FFMPEG);
		assertThat(plan.decision()).isEqualTo(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		var request = new M2tsConversionRequest(inventory, plan, original.config(), original.destinationRoot(), null,
				"00001", true);
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
		}, path -> metadata());
		assertThatThrownBy(() -> converter.prepare(request)).isInstanceOf(IllegalArgumentException.class);
	}

	@ParameterizedTest
	@EnumSource(value = M2tsShrinkConfig.AudioDownconversion.class, names = { "AC3_640_KBPS_5_1",
			"AC3_192_KBPS_STEREO" })
	void cachedLpcmConversionIsRejectedBeforePlanningOrBatchPreparation(M2tsShrinkConfig.AudioDownconversion mode)
			throws Exception {
		var original = cachedRequest(false, List.of(0x1011, 0x1102, 0x1200), true, false);
		var config = new M2tsShrinkConfig();
		config.setAudioDownconversions(Map.of(0x1102, mode));
		assertThatThrownBy(
				() -> new M2tsShrinkPlanner().plan(original.inventory(), "00001", config, 180_000, Engine.FFMPEG))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("LPCM-to-AC-3")
				.hasMessageContaining("encoder sample alignment");
		var request = new M2tsConversionRequest(original.inventory(), original.shrinkPlan(), config,
				original.destinationRoot(), null, "00001", false, original.extractionCache());
		AtomicInteger executions = new AtomicInteger();
		assertThatThrownBy(() -> cachedConverter(Engine.FFMPEG, executions).prepare(request))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("LPCM-to-AC-3")
				.hasMessageContaining("4354");
		assertThat(executions).hasValue(0);
		assertThat(request.destinationRoot().resolve(".brts-shrink/00001/jobs")).doesNotExist();
		ExtractionCache.validate(original.extractionCache());
	}

	@ParameterizedTest
	@ValueSource(strings = { "missing", "invalid", "different", "mutated" })
	void cachedLpcmRetentionRejectsUnboundOrChangedSource(String scenario) throws Exception {
		if (!scenario.equals("mutated")) {
			assertThatThrownBy(() -> cachedRequest(false, List.of(0x1011, 0x1102, 0x1200), true, false, scenario))
					.isInstanceOf(IOException.class).hasMessageContaining("SHA-256");
			return;
		}
		var original = cachedRequest(false, List.of(0x1011, 0x1102, 0x1200), true, false, scenario);
		if (scenario.equals("mutated")) {
			Path source = original.inventory().m2tsPath();
			var identity = ExtractionCache.identity(source);
			var modified = Files.getLastModifiedTime(source);
			byte[] bytes = Files.readAllBytes(source);
			bytes[0] ^= 1;
			Files.write(source, bytes);
			Files.setLastModifiedTime(source, modified);
			assertThat(ExtractionCache.identity(source)).isEqualTo(identity);
			assertThatThrownBy(() -> ExtractionCache.validate(original.extractionCache()))
					.isInstanceOf(IOException.class).hasMessageContaining("SHA-256");
		}
		assertThatThrownBy(() -> cachedConverter(Engine.FFMPEG, new AtomicInteger()).prepare(original))
				.isInstanceOf(IOException.class).hasMessageContaining("SHA-256");
		assertThat(original.destinationRoot().resolve(".brts-shrink/00001/jobs")).doesNotExist();
	}

	@Test
	void cachedRetainedLpcmAlsoPinsExtractionHashWithoutConversion() throws Exception {
		var request = cachedRequest(false, List.of(0x1011, 0x1102, 0x1200), true, false);
		var prepared = cachedConverter(Engine.FFMPEG, new AtomicInteger()).prepare(request);
		var mux = JsonMapperFactory.get().readValue(prepared.muxDescriptor().toFile(), M2tsDescriptor.class);
		assertThat(mux.getSourceM2tsSha256())
				.isEqualTo(ExtractionCache.validate(request.extractionCache()).timing().sourceSha256());
	}

	@Test
	void cachedRetainedLpcmRejectsSourceChangedAfterExtraction() throws Exception {
		var request = cachedRequest(false, List.of(0x1011, 0x1102, 0x1200), true, false);
		Path source = request.inventory().m2tsPath();
		var modified = Files.getLastModifiedTime(source);
		byte[] bytes = Files.readAllBytes(source);
		bytes[0] ^= 1;
		Files.write(source, bytes);
		Files.setLastModifiedTime(source, modified);
		assertThatThrownBy(() -> cachedConverter(Engine.FFMPEG, new AtomicInteger()).prepare(request))
				.isInstanceOf(IOException.class).hasMessageContaining("SHA-256 mismatch");
	}

	@Test
	void manuallyPreparedNonCachedLpcmRetentionStillUsesLegacyExtraction() throws Exception {
		var original = request();
		var tracks = new ArrayList<>(original.inventory().tracks());
		tracks.set(1, new M2tsShrinkInventory.Track(0x1102, StreamCodingType.LPCM, "eng", null, 100, 2, 48_000));
		var inventory = new M2tsShrinkInventory(original.inventory().m2tsPath(), original.inventory().clpiPath(),
				original.inventory().sourceBytes(), original.inventory().duration90k(), tracks);
		var info = metadata();
		info.getStreams().get(1).setCodingType(StreamCodingType.LPCM);
		info.getStreams().get(1).setStreamTypeByte(0x80);
		var plan = new M2tsShrinkPlanner().plan(inventory, "00001", original.config(), 1_000_000, Engine.FFMPEG);
		var request = new M2tsConversionRequest(inventory, plan, original.config(), original.destinationRoot(), null,
				"00001", false);
		var prepared = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
		}, path -> info).prepare(request);
		var batch = JsonMapperFactory.get().readValue(prepared.batchDescriptor().toFile(), BatchRunDescriptor.class);
		assertThat(batch.getPreflightSteps()).isEmpty();
		assertThat(batch.getSteps().getFirst().toCommandTokens()).contains("m2ts-extract", "--preserve-timing")
				.doesNotContain("--source-sha256");
		var mux = JsonMapperFactory.get().readValue(prepared.muxDescriptor().toFile(), M2tsDescriptor.class);
		assertThat(mux.getSourceM2tsSha256()).isNull();
		assertThat(mux.getStreams()).anySatisfy(stream -> {
			assertThat(stream.getPid()).isEqualTo(0x1102);
			assertThat(stream.getSourceStreamTypeByte()).isNull();
		});
	}

	@Test
	void malformedCachedLpcmConversionIsRejectedAtPlanning() throws Exception {
		var original = cachedRequest(false, List.of(0x1011, 0x1102, 0x1200), true, true);
		var config = new M2tsShrinkConfig();
		config.setAudioDownconversions(Map.of(0x1102, M2tsShrinkConfig.AudioDownconversion.AC3_192_KBPS_STEREO));
		assertThatThrownBy(
				() -> new M2tsShrinkPlanner().plan(original.inventory(), "00001", config, 180_000, Engine.FFMPEG))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("LPCM-to-AC-3");
		assertThat(original.destinationRoot().resolve(".brts-shrink/00001/jobs")).doesNotExist();
	}

	@Test
	void lpcmCanBeDroppedButConversionWithoutCacheIsRejectedAtPlanning() throws Exception {
		var original = request();
		var tracks = new ArrayList<>(original.inventory().tracks());
		tracks.set(1, new M2tsShrinkInventory.Track(0x1102, StreamCodingType.LPCM, "eng", null, 100, 2, 48_000));
		var inventory = new M2tsShrinkInventory(original.inventory().m2tsPath(), original.inventory().clpiPath(),
				original.inventory().sourceBytes(), original.inventory().duration90k(), tracks);
		var info = metadata();
		info.getStreams().get(1).setCodingType(StreamCodingType.LPCM);
		info.getStreams().get(1).setStreamTypeByte(0x80);
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
		}, path -> info);
		var convert = new M2tsShrinkConfig();
		convert.setAudioDownconversions(Map.of(0x1102, M2tsShrinkConfig.AudioDownconversion.AC3_192_KBPS_STEREO));
		assertThatThrownBy(() -> new M2tsShrinkPlanner().plan(inventory, "00001", convert, 1_000_000, Engine.FFMPEG))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("LPCM-to-AC-3");
		var drop = new M2tsShrinkConfig();
		drop.setAudioPids(List.of());
		var dropPlan = new M2tsShrinkPlanner().plan(inventory, "00001", drop, 1_000_000, Engine.FFMPEG);
		var dropRequest = new M2tsConversionRequest(inventory, dropPlan, drop, original.destinationRoot(), null,
				"00001", false);
		var prepared = converter.prepare(dropRequest);
		var mux = JsonMapperFactory.get().readValue(prepared.muxDescriptor().toFile(), M2tsDescriptor.class);
		assertThat(mux.getStreams()).extracting(s -> s.getPid()).doesNotContain(0x1102);
	}

	@Test
	void bitrateRoundsDownAtMinimumBoundary() {
		var inventory = budgetInventory(90_000, 0);
		assertThat(ShrinkBitrateBudget.calculate(inventory, budgetPlan(inventory, 137), Set.of(0x1011))).isEqualTo(1);
		assertThat(ShrinkBitrateBudget.availableBitrateKbps(inventory, budgetPlan(inventory, 136), Set.of(0x1011)))
				.isZero();
		assertThatThrownBy(() -> ShrinkBitrateBudget.calculate(inventory, budgetPlan(inventory, 136), Set.of(0x1011)))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void bitrateAccountsForRetainedNonvideoButNotRemovedTracks() {
		var inventory = budgetInventory(90_000, 100);
		var plan = budgetPlan(inventory, 100_000);
		assertThat(ShrinkBitrateBudget.calculate(inventory, plan, Set.of(0x1011))).isEqualTo(736);
		assertThat(ShrinkBitrateBudget.calculate(inventory, plan, Set.of(0x1011, 0x1102))).isEqualTo(588);
	}

	@Test
	void bitrateUsesBigIntegerAndCapsAtConverterMaximum() {
		var inventory = budgetInventory(1, 0);
		assertThat(ShrinkBitrateBudget.calculate(inventory, budgetPlan(inventory, Long.MAX_VALUE), Set.of(0x1011)))
				.isEqualTo(40_000);
		var oversizedAudio = budgetInventory(90_000, Long.MAX_VALUE);
		assertThatThrownBy(() -> ShrinkBitrateBudget.calculate(oversizedAudio,
				budgetPlan(oversizedAudio, Long.MAX_VALUE), Set.of(0x1011, 0x1102)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Target cannot");
	}

	@Test
	void bitrateRejectsUnknownDuration() {
		var inventory = budgetInventory(0, 0);
		assertThatThrownBy(() -> ShrinkBitrateBudget.calculate(inventory, budgetPlan(inventory, 1000), Set.of()))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("duration");
	}

	@ParameterizedTest
	@CsvSource({ "157735, 999, 1000, false", "157871, 1000, 1000, true", "158008, 1001, 1000, true",
			"157871, 1000, 1001, false", "157735, 999, 999, true" })
	void converterRechecksExactFloorAndConfiguredMinimum(long target, int bitrate, int minimum, boolean allowed)
			throws Exception {
		var original = request();
		var stalePlan = new M2tsShrinkPlanner(() -> 1).plan(original.inventory(), "00001", original.config(), target,
				Engine.FFMPEG);
		assertThat(stalePlan.decision()).isEqualTo(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		var request = withPlan(original, stalePlan);
		AtomicInteger executions = new AtomicInteger();
		AtomicInteger reads = new AtomicInteger();
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> executions.incrementAndGet(), path -> {
			reads.incrementAndGet();
			return metadata();
		});
		try (var config = mockStatic(BrtsFileConfig.class)) {
			var properties = mock(BrtsFileConfig.class);
			config.when(BrtsFileConfig::getInstance).thenReturn(properties);
			when(properties.parseIntProperty(ShrinkBitrateBudget.MINIMUM_BITRATE_PROPERTY, 1000)).thenReturn(minimum);
			if (allowed) {
				var prepared = converter.prepare(request);
				assertThat(prepared.videoBitrateKbps()).isEqualTo(bitrate);
				var batch = JsonMapperFactory.get().readValue(prepared.batchDescriptor().toFile(),
						BatchRunDescriptor.class);
				assertThat(batch.getSteps().get(1).toCommandTokens()).containsSubsequence("--bitrate-kbps",
						Integer.toString(bitrate));
				assertThat(reads).hasValue(1);
			} else {
				assertThatThrownBy(() -> converter.prepare(request)).isInstanceOf(IllegalArgumentException.class)
						.hasMessageContaining(bitrate + " kbps").hasMessageContaining(minimum + " kbps")
						.hasMessageContaining("original M2TS/CLPI");
				assertThatThrownBy(() -> converter.convert(request)).isInstanceOf(IllegalArgumentException.class)
						.hasMessageContaining("below the configured minimum");
				assertThat(reads).hasValue(0);
				assertThat(request.destinationRoot()).doesNotExist();
			}
			assertThat(executions).hasValue(0);
		}
	}

	@Test
	void cachedStaleVideoPlanIsRejectedBeforeJobDescriptorsOrExecution() throws Exception {
		var original = cachedRequest(false);
		var stale = new M2tsShrinkPlanner(() -> 1).plan(original.inventory(), "00001", original.config(), 100_000,
				Engine.FFMPEG);
		assertThat(stale.decision()).isEqualTo(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		var request = withPlan(original, stale);
		AtomicInteger executions = new AtomicInteger();
		try (var config = mockStatic(BrtsFileConfig.class)) {
			var properties = mock(BrtsFileConfig.class);
			config.when(BrtsFileConfig::getInstance).thenReturn(properties);
			when(properties.parseIntProperty(ShrinkBitrateBudget.MINIMUM_BITRATE_PROPERTY, 1000)).thenReturn(1000);
			assertThatThrownBy(() -> cachedConverter(Engine.FFMPEG, executions).convert(request))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("below the configured minimum")
					.hasMessageContaining("1000 kbps");
		}
		assertThat(executions).hasValue(0);
		assertThat(request.destinationRoot().resolve(".brts-shrink/00001")).doesNotExist();
		assertThat(request.destinationRoot().resolve("BDMV")).doesNotExist();
		ExtractionCache.validate(request.extractionCache());
	}

	@Test
	void explicitSkipAndManuallyConstructedZeroCapacityVideoPlanCannotExecute() throws Exception {
		var original = request();
		var skip = new M2tsShrinkPlanner(() -> 1000).plan(original.inventory(), "00001", original.config(), 1,
				Engine.FFMPEG);
		assertThat(skip.decision()).isEqualTo(M2tsShrinkPlan.Decision.VIDEO_BITRATE_BELOW_MINIMUM);
		var manual = new M2tsShrinkPlan(skip.status(), skip.input(), skip.targetBytes(), skip.safetyReserveBytes(),
				skip.sourceBytes(), skip.exactDroppedTransportBytes(), skip.estimatedBytesAfterPidRemoval(),
				skip.estimatedBytesAfterAudioDownconversion(), M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED,
				skip.retainedAudioPids(), skip.retainedSubtitlePids(), skip.removedPids(),
				skip.plannedAudioDownconversions(), skip.audioConversionEstimates(), skip.engine(), skip.warnings());
		AtomicInteger executions = new AtomicInteger();
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> executions.incrementAndGet(), path -> {
			throw new AssertionError("Metadata must not be read");
		});
		try (var config = mockStatic(BrtsFileConfig.class)) {
			var properties = mock(BrtsFileConfig.class);
			config.when(BrtsFileConfig::getInstance).thenReturn(properties);
			when(properties.parseIntProperty(ShrinkBitrateBudget.MINIMUM_BITRATE_PROPERTY, 1000)).thenReturn(1000);
			assertThatThrownBy(() -> converter.prepare(withPlan(original, skip)))
					.isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("Only audio-conversion or video-conversion plans");
			assertThatThrownBy(() -> converter.convert(withPlan(original, manual)))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("0 kbps")
					.hasMessageContaining("1000 kbps");
		}
		assertThat(executions).hasValue(0);
		assertThat(original.destinationRoot()).doesNotExist();
	}

	@Test
	void audioOnlyPreparationDoesNotConsultInvalidVideoMinimum() throws Exception {
		var original = request();
		var audioConfig = new M2tsShrinkConfig();
		audioConfig.setAudioDownconversions(Map.of(0x1102, M2tsShrinkConfig.AudioDownconversion.AC3_192_KBPS_STEREO));
		var plan = new M2tsShrinkPlanner(() -> {
			throw new AssertionError("Video threshold was consulted");
		}).plan(original.inventory(), "00001", audioConfig, 3_000_000, Engine.FFMPEG);
		assertThat(plan.decision()).isEqualTo(M2tsShrinkPlan.Decision.AUDIO_CONVERSION_FITS_ESTIMATE);
		var request = new M2tsConversionRequest(original.inventory(), plan, audioConfig, original.destinationRoot(),
				null, "00001", false);
		try (var config = mockStatic(BrtsFileConfig.class)) {
			config.when(BrtsFileConfig::getInstance).thenThrow(new AssertionError("Video configuration was consulted"));
			var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
				throw new AssertionError("executed");
			}, path -> metadata());
			var prepared = converter.prepare(request);
			assertThat(prepared.videoBitrateKbps()).isZero();
			var batch = JsonMapperFactory.get().readValue(prepared.batchDescriptor().toFile(),
					BatchRunDescriptor.class);
			assertThat(batch.getSteps()).extracting(s -> s.getCommand()).containsExactly("m2ts-extract",
					"audio-convert", "m2ts-create");
		}
	}

	@Test
	void minimumConfigurationDefaultsParsesAndRejectsOutOfRangeValues() {
		try (var config = mockStatic(BrtsFileConfig.class, CALLS_REAL_METHODS)) {
			var properties = mock(BrtsFileConfig.class);
			config.when(BrtsFileConfig::getInstance).thenReturn(properties);
			when(properties.parseIntProperty(anyString(), anyInt())).thenCallRealMethod();
			for (String value : List.of("", "not-a-number")) {
				when(properties.getProperty(ShrinkBitrateBudget.MINIMUM_BITRATE_PROPERTY)).thenReturn(value);
				assertThat(ShrinkBitrateBudget.minimumBitrateKbps()).isEqualTo(1000);
			}
			when(properties.getProperty(ShrinkBitrateBudget.MINIMUM_BITRATE_PROPERTY)).thenReturn(null);
			assertThat(ShrinkBitrateBudget.minimumBitrateKbps()).isEqualTo(1000);
			for (int value : List.of(1, 750, 40_000)) {
				when(properties.getProperty(ShrinkBitrateBudget.MINIMUM_BITRATE_PROPERTY))
						.thenReturn(Integer.toString(value));
				assertThat(ShrinkBitrateBudget.minimumBitrateKbps()).isEqualTo(value);
			}
			for (int value : List.of(-1, 0, 40_001)) {
				when(properties.getProperty(ShrinkBitrateBudget.MINIMUM_BITRATE_PROPERTY))
						.thenReturn(Integer.toString(value));
				assertThatThrownBy(ShrinkBitrateBudget::minimumBitrateKbps).isInstanceOf(IllegalArgumentException.class)
						.hasMessageContaining(ShrinkBitrateBudget.MINIMUM_BITRATE_PROPERTY)
						.hasMessageContaining("40000");
			}
		}
	}

	@ParameterizedTest
	@EnumSource(Engine.class)
	void cachedPreparationReusesPinnedMetadataAndArtifactsWithValidationPreflight(Engine engine) throws Exception {
		var request = cachedRequest(false);
		AtomicInteger executions = new AtomicInteger();
		var converter = cachedConverter(engine, executions);
		var cache = ExtractionCache.validate(request.extractionCache());
		var sourceIdentity = ExtractionCache.identity(request.inventory().m2tsPath());
		var timingIdentity = ExtractionCache.identity(cache.directory().resolve("timing.json"));
		var prepared = converter.prepare(request);
		assertThat(executions).hasValue(0);
		assertThat(prepared.workspace().getParent())
				.isEqualTo(request.destinationRoot().resolve(".brts-shrink/00001/jobs"));
		assertThat(prepared.workspace().getFileName().toString()).matches("[0-9a-f]{64}");
		assertThat(prepared.workspace().resolve("extracted")).doesNotExist();
		assertThat(prepared.workspace().resolve("converted")).isDirectory();
		assertThat(prepared.outputPath()).doesNotExist();
		assertThat(prepared.outputClpi()).doesNotExist();
		Path referenceFile = prepared.workspace().resolve("cache-reference.json");
		assertThat(JsonMapperFactory.get().readValue(referenceFile.toFile(), ExtractionCache.Reference.class))
				.isEqualTo(request.extractionCache());
		var batch = JsonMapperFactory.get().readValue(prepared.batchDescriptor().toFile(), BatchRunDescriptor.class);
		assertThat(batch.getPreflightSteps()).hasSize(1);
		assertThat(batch.getPreflightSteps().getFirst().toCommandTokens()).containsExactly("m2ts-extract", "--input",
				request.inventory().m2tsPath().toString(), "--output", cache.directory().toString(),
				"--preserve-timing", "--cache-reference", referenceFile.toString(), "--validate-cache-only");
		assertThat(batch.getSteps()).extracting(s -> s.getCommand()).containsExactly("video-convert", "m2ts-create");
		assertThat(batch.getSteps().getFirst().toCommandTokens()).containsSubsequence("--input",
				cache.directory().resolve("cached_1011.264").toString(), "--output",
				prepared.workspace().resolve("converted/cached_1011.264").toString(), "--codec", "H264_AVC", "--engine",
				engine.name(), "--bitrate-kbps", Integer.toString(prepared.videoBitrateKbps()), "--source-frame-rate",
				"24/1");
		assertThat(batch.getSteps().getLast().toCommandTokens()).containsExactly("m2ts-create", "--descriptor",
				prepared.muxDescriptor().toString(), "--output", prepared.outputPath().getParent().toString(), "--clpi",
				prepared.outputClpi().getParent().toString());
		var mux = JsonMapperFactory.get().readValue(prepared.muxDescriptor().toFile(), M2tsDescriptor.class);
		assertThat(mux.getExtractionCacheReference()).isEqualTo(request.extractionCache());
		assertThat(mux.getTimingManifest()).isEqualTo(cache.directory().resolve("timing.json").toString());
		assertThat(mux.getSourceM2tsSha256()).isNull();
		assertThat(mux.getSourceClpiSha256()).isNull();
		assertThat(mux.getMaximumOutputBytes()).isEqualTo(request.shrinkPlan().targetBytes());
		assertThat(mux.getStreams()).extracting(s -> s.getPid()).containsExactly(0x1011, 0x1102, 0x1200);
		assertThat(mux.getStreams().get(1).getFile())
				.isEqualTo(cache.directory().resolve("cached_1102.dts").toString());
		assertThat(mux.getStreams().get(2).getFile())
				.isEqualTo(cache.directory().resolve("cached_1200.pgs").toString());
		assertThat(ExtractionCache.identity(request.inventory().m2tsPath())).isEqualTo(sourceIdentity);
		assertThat(ExtractionCache.identity(cache.directory().resolve("timing.json"))).isEqualTo(timingIdentity);
		assertThat(ExtractionCache.validate(request.extractionCache()).reference())
				.isEqualTo(request.extractionCache());
	}

	@Test
	void cachedShaOptInPinsHashesInDescriptorWithoutMutatingUnhashedTiming() throws Exception {
		var request = cachedRequest(true);
		var cache = ExtractionCache.validate(request.extractionCache());
		assertThat(cache.timing().sourceSha256()).isNull();
		byte[] timing = Files.readAllBytes(cache.directory().resolve("timing.json"));
		var prepared = cachedConverter(Engine.FFMPEG, new AtomicInteger()).prepare(request);
		var mux = JsonMapperFactory.get().readValue(prepared.muxDescriptor().toFile(), M2tsDescriptor.class);
		assertThat(mux.getSourceM2tsSha256()).isEqualTo(SourceFingerprint.sha256(request.inventory().m2tsPath()));
		assertThat(mux.getSourceClpiSha256()).isEqualTo(SourceFingerprint.sha256(request.inventory().clpiPath()));
		assertThat(Files.readAllBytes(cache.directory().resolve("timing.json"))).containsExactly(timing);
		ExtractionCache.validate(request.extractionCache());
	}

	@Test
	void cachedJobKeyIsStableAndSeparatesTargetsEnginesAndHashPolicy() throws Exception {
		var request = cachedRequest(false);
		var converter = cachedConverter(Engine.FFMPEG, new AtomicInteger());
		var prepared = converter.prepare(request);
		Files.delete(prepared.batchDescriptor());
		Files.delete(prepared.muxDescriptor());
		Files.delete(prepared.workspace().resolve("cache-reference.json"));
		assertThat(converter.prepare(request).workspace()).isEqualTo(prepared.workspace());
		var otherPlan = new M2tsShrinkPlanner().plan(request.inventory(), "00001", request.config(), 170_000,
				Engine.FFMPEG);
		var otherTarget = new M2tsConversionRequest(request.inventory(), otherPlan, request.config(),
				request.destinationRoot(), null, "00001", false, request.extractionCache());
		var targetJob = converter.prepare(otherTarget);
		assertThat(targetJob.workspace()).isNotEqualTo(prepared.workspace());
		for (Engine engine : Engine.values()) {
			if (engine != Engine.FFMPEG) {
				assertThat(cachedConverter(engine, new AtomicInteger()).prepare(request).workspace())
						.isNotEqualTo(prepared.workspace()).isNotEqualTo(targetJob.workspace());
			}
		}
		var hashed = new M2tsConversionRequest(request.inventory(), request.shrinkPlan(), request.config(),
				request.destinationRoot(), null, "00001", true, request.extractionCache());
		assertThat(converter.prepare(hashed).workspace()).isNotEqualTo(prepared.workspace());
		var explicitSelection = new M2tsShrinkConfig();
		explicitSelection.setAudioPids(List.of(0x1102));
		explicitSelection.setSubtitlePids(List.of(0x1200));
		var configured = new M2tsConversionRequest(request.inventory(), request.shrinkPlan(), explicitSelection,
				request.destinationRoot(), null, "00001", false, request.extractionCache());
		assertThat(converter.prepare(configured).workspace()).isNotEqualTo(prepared.workspace());
		var convertedConfig = new M2tsShrinkConfig();
		convertedConfig
				.setAudioDownconversions(Map.of(0x1102, M2tsShrinkConfig.AudioDownconversion.AC3_192_KBPS_STEREO));
		var convertedPlan = new M2tsShrinkPlanner().plan(request.inventory(), "00001", convertedConfig, 1_000_000,
				Engine.FFMPEG);
		var convertedRequest = new M2tsConversionRequest(request.inventory(), convertedPlan, convertedConfig,
				request.destinationRoot(), null, "00001", false, request.extractionCache());
		assertThat(converter.prepare(convertedRequest).workspace()).isNotEqualTo(prepared.workspace());
	}

	@Test
	void cachedExplicitWorkspaceIsUsedAndDescriptorsCannotBeOverwritten() throws Exception {
		var request = cachedRequest(false);
		Path work = request.destinationRoot().resolve("explicit job");
		var explicit = withWorkspace(request, work);
		var converter = cachedConverter(Engine.FFMPEG, new AtomicInteger());
		var prepared = converter.prepare(explicit);
		assertThat(prepared.workspace()).isEqualTo(work);
		byte[] mux = Files.readAllBytes(prepared.muxDescriptor());
		byte[] batch = Files.readAllBytes(prepared.batchDescriptor());
		byte[] pin = Files.readAllBytes(work.resolve("cache-reference.json"));
		assertThatThrownBy(() -> converter.prepare(explicit)).isInstanceOf(IOException.class)
				.hasMessageContaining("already exist");
		assertThat(Files.readAllBytes(prepared.muxDescriptor())).containsExactly(mux);
		assertThat(Files.readAllBytes(prepared.batchDescriptor())).containsExactly(batch);
		assertThat(Files.readAllBytes(work.resolve("cache-reference.json"))).containsExactly(pin);
	}

	@ParameterizedTest
	@ValueSource(strings = { "cache-reference.json", "m2ts-descriptor.json", "batch-run.json" })
	void cachedPreparationRejectsAnyExistingDescriptorIncludingDanglingSymlinks(String file) throws Exception {
		var request = cachedRequest(false);
		Path work = request.destinationRoot().resolve("explicit");
		Files.createDirectories(work);
		Files.createSymbolicLink(work.resolve(file), temp.resolve("missing"));
		assertThatThrownBy(
				() -> cachedConverter(Engine.FFMPEG, new AtomicInteger()).prepare(withWorkspace(request, work)))
				.isInstanceOf(IOException.class).hasMessageContaining("already exist");
		assertThat(work.resolve("converted")).doesNotExist();
		assertThat(Files.isSymbolicLink(work.resolve(file))).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = { "source", "clpi", "timing.json", "cached_1102.dts", "cache.json" })
	void staleCacheFailsBeforeJobDirectoryCreationOrExecutor(String artifact) throws Exception {
		var request = cachedRequest(false);
		Path directory = Path.of(request.extractionCache().manifest()).getParent();
		Path path = switch (artifact) {
		case "source" -> request.inventory().m2tsPath();
		case "clpi" -> request.inventory().clpiPath();
		default -> directory.resolve(artifact);
		};
		Files.setLastModifiedTime(path, FileTime.fromMillis(Files.getLastModifiedTime(path).toMillis() + 10_000));
		AtomicInteger executions = new AtomicInteger();
		assertThatThrownBy(() -> cachedConverter(Engine.FFMPEG, executions).convert(request))
				.isInstanceOf(IOException.class).hasMessageContaining("Invalid extraction cache");
		assertThat(executions).hasValue(0);
		assertThat(request.destinationRoot().resolve(".brts-shrink/00001")).doesNotExist();
		assertThat(request.destinationRoot().resolve("BDMV")).doesNotExist();
	}

	@ParameterizedTest
	@ValueSource(strings = { "bytes", "duration", "count", "language", "bitrate", "codec", "duplicate", "missing" })
	void cachedPreparationRejectsInconsistentInventoryBeforeWriting(String mismatch) throws Exception {
		var request = cachedRequest(false);
		var inventory = request.inventory();
		var tracks = new ArrayList<>(inventory.tracks());
		var audio = tracks.get(1);
		switch (mismatch) {
		case "count" -> tracks.set(1, new M2tsShrinkInventory.Track(audio.pid(), audio.codingType(), audio.language(),
				audio.declaredBitrateKbps(), audio.sourcePacketCount() + 1));
		case "language" -> tracks.set(1, new M2tsShrinkInventory.Track(audio.pid(), audio.codingType(), "deu",
				audio.declaredBitrateKbps(), audio.sourcePacketCount()));
		case "bitrate" -> tracks.set(1, new M2tsShrinkInventory.Track(audio.pid(), audio.codingType(), audio.language(),
				768, audio.sourcePacketCount()));
		case "codec" -> tracks.set(1, new M2tsShrinkInventory.Track(audio.pid(), StreamCodingType.DOLBY_AC3,
				audio.language(), audio.declaredBitrateKbps(), audio.sourcePacketCount()));
		case "duplicate" -> tracks.add(audio);
		case "missing" -> tracks.remove(1);
		default -> {
		}
		}
		var changed = new M2tsShrinkInventory(inventory.m2tsPath(), inventory.clpiPath(),
				inventory.sourceBytes() + (mismatch.equals("bytes") ? 192 : 0),
				inventory.duration90k() + (mismatch.equals("duration") ? 1 : 0), tracks);
		var changedRequest = new M2tsConversionRequest(changed, request.shrinkPlan(), request.config(),
				request.destinationRoot(), null, "00001", false, request.extractionCache());
		assertThatThrownBy(() -> cachedConverter(Engine.FFMPEG, new AtomicInteger()).prepare(changedRequest))
				.isInstanceOf(IOException.class).hasMessageContaining("cache");
		assertThat(request.destinationRoot().resolve(".brts-shrink/00001")).doesNotExist();
		assertThat(request.destinationRoot().resolve("BDMV")).doesNotExist();
	}

	@ParameterizedTest
	@ValueSource(strings = { "source", "clpi", "target" })
	void cachedPreparationRequiresExactSourcePairAndTargetRoot(String mismatch) throws Exception {
		var request = cachedRequest(false);
		var inventory = request.inventory();
		Path source = inventory.m2tsPath();
		Path clpi = inventory.clpiPath();
		Path root = request.destinationRoot();
		if (mismatch.equals("target")) {
			root = temp.resolve("different output");
		} else {
			Path other = temp.resolve("other disc/BDMV")
					.resolve(mismatch.equals("source") ? "STREAM/00001.m2ts" : "CLIPINF/00001.clpi");
			Files.createDirectories(other.getParent());
			Files.copy(mismatch.equals("source") ? source : clpi, other);
			if (mismatch.equals("source"))
				source = other;
			else
				clpi = other;
		}
		var changed = new M2tsShrinkInventory(source, clpi, inventory.sourceBytes(), inventory.duration90k(),
				inventory.tracks());
		var changedRequest = new M2tsConversionRequest(changed, request.shrinkPlan(), request.config(), root, null,
				"00001", false, request.extractionCache());
		assertThatThrownBy(() -> cachedConverter(Engine.FFMPEG, new AtomicInteger()).prepare(changedRequest))
				.isInstanceOf(IOException.class).hasMessageContaining("identity mismatch");
		assertThat(temp.resolve("different output")).doesNotExist();
		assertThat(request.destinationRoot().resolve(".brts-shrink/00001")).doesNotExist();
	}

	@Test
	void cachedPreparationRequiresExactCoverageForBothPlanAndConfig() throws Exception {
		var request = cachedRequest(false);
		var config = new M2tsShrinkConfig();
		config.setAudioPids(List.of());
		var plan = new M2tsShrinkPlanner().plan(request.inventory(), "00001", config, 150_000, Engine.FFMPEG);
		var extraCoverage = new M2tsConversionRequest(request.inventory(), plan, config, request.destinationRoot(),
				null, "00001", false, request.extractionCache());
		var stalePlan = new M2tsConversionRequest(request.inventory(), request.shrinkPlan(), config,
				request.destinationRoot(), null, "00001", false, request.extractionCache());
		for (var invalid : List.of(extraCoverage, stalePlan)) {
			assertThatThrownBy(() -> cachedConverter(Engine.FFMPEG, new AtomicInteger()).prepare(invalid))
					.isInstanceOf(IOException.class).hasMessageContaining("PID coverage");
		}
		assertThat(request.destinationRoot().resolve(".brts-shrink/00001")).doesNotExist();
	}

	@Test
	void cachedPreparationRejectsMissingSelectedPidEvenForOtherwiseValidCache() throws Exception {
		var request = cachedRequest(false, List.of(0x1011, 0x1200));
		ExtractionCache.validate(request.extractionCache());
		assertThatThrownBy(() -> cachedConverter(Engine.FFMPEG, new AtomicInteger()).prepare(request))
				.isInstanceOf(IOException.class).hasMessageContaining("PID coverage");
		assertThat(request.destinationRoot().resolve(".brts-shrink/00001")).doesNotExist();
	}

	@Test
	void cachedPreparationHonorsEmptySelectionAndStillChecksRemovedTrackCounts() throws Exception {
		var original = cachedRequest(false, List.of(0x1011));
		var config = new M2tsShrinkConfig();
		config.setAudioPids(List.of());
		config.setSubtitlePids(List.of());
		var plan = new M2tsShrinkPlanner().plan(original.inventory(), "00001", config, 150_000, Engine.FFMPEG);
		var request = new M2tsConversionRequest(original.inventory(), plan, config, original.destinationRoot(), null,
				"00001", false, original.extractionCache());
		var prepared = cachedConverter(Engine.FFMPEG, new AtomicInteger()).prepare(request);
		var descriptor = JsonMapperFactory.get().readValue(prepared.muxDescriptor().toFile(), M2tsDescriptor.class);
		assertThat(descriptor.getStreams()).extracting(s -> s.getPid()).containsExactly(0x1011);
		var tracks = new ArrayList<>(request.inventory().tracks());
		var audio = tracks.get(1);
		tracks.set(1, new M2tsShrinkInventory.Track(audio.pid(), audio.codingType(), audio.language(),
				audio.declaredBitrateKbps(), audio.sourcePacketCount() + 1));
		var inventory = new M2tsShrinkInventory(request.inventory().m2tsPath(), request.inventory().clpiPath(),
				request.inventory().sourceBytes(), request.inventory().duration90k(), tracks);
		Path otherWork = request.destinationRoot().resolve("bad counts");
		var invalid = new M2tsConversionRequest(inventory, plan, config, request.destinationRoot(), otherWork, "00001",
				false, request.extractionCache());
		assertThatThrownBy(() -> cachedConverter(Engine.FFMPEG, new AtomicInteger()).prepare(invalid))
				.isInstanceOf(IOException.class).hasMessageContaining("metadata/counts");
		assertThat(otherWork).doesNotExist();
	}

	@Test
	void legacyAndCachedWorkspacesMustStayInsideTargetIncludingSymlinkAncestors() throws Exception {
		var legacy = request();
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
		}, path -> metadata());
		Path outside = temp.resolve("outside work");
		assertThatThrownBy(() -> converter.prepare(withWorkspace(legacy, outside))).isInstanceOf(IOException.class)
				.hasMessageContaining("inside target root");
		assertThat(legacy.destinationRoot()).doesNotExist();
		assertThat(outside).doesNotExist();
		var cached = cachedRequest(false);
		assertThatThrownBy(
				() -> cachedConverter(Engine.FFMPEG, new AtomicInteger()).prepare(withWorkspace(cached, outside)))
				.isInstanceOf(IOException.class).hasMessageContaining("inside target root");
		Files.createDirectories(outside);
		Path link = Files.createSymbolicLink(cached.destinationRoot().resolve("escape"), outside);
		for (var request : List.of(legacy, cached)) {
			assertThatThrownBy(() -> converter.prepare(withWorkspace(request, link.resolve("job"))))
					.isInstanceOf(IOException.class).hasMessageContaining("inside target root");
		}
		assertThat(outside.resolve("job")).doesNotExist();
	}

	@Test
	void cachedWorkspaceCannotOverlapImmutableCache() throws Exception {
		var request = cachedRequest(false);
		Path directory = Path.of(request.extractionCache().manifest()).getParent();
		for (Path work : List.of(directory, directory.resolve("job"), directory.getParent())) {
			assertThatThrownBy(
					() -> cachedConverter(Engine.FFMPEG, new AtomicInteger()).prepare(withWorkspace(request, work)))
					.isInstanceOf(IOException.class).hasMessageContaining("separate from the immutable");
		}
		assertThat(directory.resolve("job")).doesNotExist();
	}

	@Test
	void cachedImmediateExecutionUsesSameTwoStepBatch() throws Exception {
		var request = cachedRequest(false);
		AtomicInteger executions = new AtomicInteger();
		var converter = new BatchWholeM2tsConverter(Engine.FFMPEG, path -> {
			executions.incrementAndGet();
			var batch = JsonMapperFactory.get().readValue(path.toFile(), BatchRunDescriptor.class);
			assertThat(batch.getPreflightSteps()).hasSize(1);
			assertThat(batch.getSteps()).extracting(s -> s.getCommand()).containsExactly("video-convert",
					"m2ts-create");
			Files.write(request.destinationRoot().resolve("BDMV/STREAM/00001.m2ts"), new byte[192]);
			Files.write(request.destinationRoot().resolve("BDMV/CLIPINF/00001.clpi"), new byte[1]);
		}, path -> {
			throw new AssertionError("Cached preparation must not parse source metadata");
		});
		assertThat(converter.convert(request).outputBytes()).isEqualTo(192);
		assertThat(executions).hasValue(1);
		ExtractionCache.validate(request.extractionCache());
	}

	private BatchWholeM2tsConverter cachedConverter(Engine engine, AtomicInteger executions) {
		return new BatchWholeM2tsConverter(engine, path -> executions.incrementAndGet(), path -> {
			throw new AssertionError("Cached preparation must not parse source metadata");
		});
	}

	private M2tsConversionRequest withWorkspace(M2tsConversionRequest request, Path workspace) {
		return new M2tsConversionRequest(request.inventory(), request.shrinkPlan(), request.config(),
				request.destinationRoot(), workspace, request.clipId(), request.computeSha256(),
				request.extractionCache());
	}

	private M2tsConversionRequest withPlan(M2tsConversionRequest request, M2tsShrinkPlan plan) {
		return new M2tsConversionRequest(request.inventory(), plan, request.config(), request.destinationRoot(),
				request.workspace(), request.clipId(), request.computeSha256(), request.extractionCache());
	}

	/** Deliberately invalid transport bytes: preparation must use the persisted metadata, never a transport probe. */
	private M2tsConversionRequest cachedRequest(boolean hashes) throws IOException {
		return cachedRequest(hashes, List.of(0x1011, 0x1102, 0x1200));
	}

	private M2tsConversionRequest cachedRequest(boolean hashes, List<Integer> selected) throws IOException {
		return cachedRequest(hashes, selected, false, false);
	}

	private M2tsConversionRequest cachedRequest(boolean hashes, List<Integer> selected, boolean lpcm, boolean malformed)
			throws IOException {
		return cachedRequest(hashes, selected, lpcm, malformed, "valid");
	}

	private M2tsConversionRequest cachedRequest(boolean hashes, List<Integer> selected, boolean lpcm, boolean malformed,
			String hashScenario) throws IOException {
		var original = request();
		Files.write(original.inventory().m2tsPath(), new byte[1112 * 192]);
		var tracks = new ArrayList<>(original.inventory().tracks());
		if (lpcm)
			tracks.set(1, new M2tsShrinkInventory.Track(0x1102, StreamCodingType.LPCM, "eng", null, 100, 2, 48_000));
		var inventory = new M2tsShrinkInventory(original.inventory().m2tsPath().toRealPath(),
				original.inventory().clpiPath().toRealPath(), 1112 * 192L, original.inventory().duration90k(), tracks);
		var info = metadata();
		if (lpcm) {
			info.getStreams().get(1).setCodingType(StreamCodingType.LPCM);
			info.getStreams().get(1).setStreamTypeByte(0x80);
		}
		info.setSourcePath(inventory.m2tsPath().toString());
		info.setTotalPackets(1112);
		for (var stream : info.getStreams()) {
			stream.setLanguage(inventory.track(stream.getPid()).language());
		}
		Path root = original.destinationRoot();
		Path directory = root.resolve(".brts-shrink/cache/00001/fixture");
		Files.createDirectories(directory);
		List<M2tsTimingManifest.StreamTiming> streams = new ArrayList<>();
		Map<String, ExtractionCache.Identity> artifacts = new LinkedHashMap<>();
		for (var stream : info.getStreams()) {
			if (!selected.contains(stream.getPid())) {
				continue;
			}
			String extension = stream.getCodingType().isVideo() ? "264"
					: stream.getCodingType().isAudio() ? "dts" : "pgs";
			String name = String.format("cached_%04x.%s", stream.getPid(), extension);
			byte[] data = new byte[] { 1, 2, 3 };
			if (lpcm && stream.getPid() == 0x1102) {
				data = new byte[964];
				data[0] = 3;
				data[1] = (byte) (malformed ? 0xbf : 0xc0);
				data[2] = 0x31;
				data[3] = 0x40;
			}
			Files.write(directory.resolve(name), data);
			streams.add(new M2tsTimingManifest.StreamTiming(stream.getPid(), name, stream.getCodingType(), 90_000L,
					null, List.of(new M2tsTimingManifest.PesTiming(0, 0, 90_000L, null)), List.of()));
			var identity = ExtractionCache.identity(directory.resolve(name));
			artifacts.put(name,
					new ExtractionCache.Identity(name, identity.size(), identity.modified(), identity.fileKey()));
		}
		String sourceHash = !lpcm || hashScenario.equals("missing") ? null
				: hashScenario.equals("invalid") ? "invalid"
						: hashScenario.equals("different") ? "f".repeat(64)
								: SourceFingerprint.sha256(inventory.m2tsPath());
		var timing = new M2tsTimingManifest(2, inventory.m2tsPath().toString(), inventory.sourceBytes(), 90_000L,
				streams, sourceHash, Map.of(0x1011, 1000L, 0x1102, 100L, 0x1200, 10L, 0, 2L));
		M2tsTiming.write(directory.resolve("timing.json"), timing);
		var timingIdentity = ExtractionCache.identity(directory.resolve("timing.json"));
		artifacts.put("timing.json", new ExtractionCache.Identity("timing.json", timingIdentity.size(),
				timingIdentity.modified(), timingIdentity.fileKey()));
		var manifest = new ExtractionCache.Manifest(ExtractionCache.VERSION, root.toRealPath().toString(),
				ExtractionCache.identity(inventory.m2tsPath()), ExtractionCache.identity(inventory.clpiPath()), info,
				selected, artifacts, inventory.duration90k(), sourceHash);
		ExtractionCache.write(directory.resolve(ExtractionCache.FILE_NAME), manifest);
		var reference = ExtractionCache.reference(directory.resolve(ExtractionCache.FILE_NAME));
		ExtractionCache.validate(reference);
		var plan = new M2tsShrinkPlanner().plan(inventory, "00001", original.config(), 180_000, Engine.FFMPEG);
		return new M2tsConversionRequest(inventory, plan, original.config(), root, null, "00001", hashes, reference);
	}

	private M2tsConversionRequest request() throws IOException {
		Path source = temp.resolve("source disc/BDMV/STREAM/00001.m2ts");
		Path clpi = temp.resolve("source disc/BDMV/CLIPINF/00001.clpi");
		Files.createDirectories(source.getParent());
		Files.createDirectories(clpi.getParent());
		Files.write(source, new byte[192]);
		Files.write(clpi, new byte[1]);
		var inventory = new M2tsShrinkInventory(source, clpi, 2_000_000, 90_000, List.of(
				new M2tsShrinkInventory.Track(0x1011, StreamCodingType.H264_AVC, null, null, 1000),
				new M2tsShrinkInventory.Track(0x1102, StreamCodingType.DTS, "eng", null, 100, 2, 48_000),
				new M2tsShrinkInventory.Track(0x1200, StreamCodingType.PRESENTATION_GRAPHICS, "fra", null, 10)));
		var config = new M2tsShrinkConfig();
		var plan = new M2tsShrinkPlanner().plan(inventory, "00001", config, 1_000_000, Engine.FFMPEG);
		return new M2tsConversionRequest(inventory, plan, config, temp.resolve("output disc"), null, "00001", true);
	}

	private M2tsConversionRequest withRoot(M2tsConversionRequest request, Path root) {
		return new M2tsConversionRequest(request.inventory(), request.shrinkPlan(), request.config(), root, null,
				"00001", true);
	}

	private M2tsInfo metadata() {
		var info = new M2tsInfo();
		var audio = stream(0x1102, StreamCodingType.DTS);
		audio.setChannels(2);
		audio.setSampleRateHz(48_000);
		info.setStreams(List.of(stream(0x1011, StreamCodingType.H264_AVC), audio,
				stream(0x1200, StreamCodingType.PRESENTATION_GRAPHICS)));
		return info;
	}

	private M2tsStreamInfo stream(int pid, StreamCodingType type) {
		var stream = new M2tsStreamInfo();
		stream.setPid(pid);
		stream.setCodingType(type);
		stream.setStreamTypeByte(type.getCodingTypeByte());
		if (type.isVideo()) {
			stream.setFrameRate(2);
			stream.setVideoFormat(6);
		}
		return stream;
	}

	private M2tsShrinkInventory budgetInventory(long duration, long audioPackets) {
		return new M2tsShrinkInventory(Path.of("source.m2ts"), Path.of("source.clpi"), Long.MAX_VALUE, duration,
				List.of(new M2tsShrinkInventory.Track(0x1011, StreamCodingType.H264_AVC, null, null, 1),
						new M2tsShrinkInventory.Track(0x1102, StreamCodingType.DTS, null, null, audioPackets)));
	}

	private M2tsShrinkPlan budgetPlan(M2tsShrinkInventory inventory, long target) {
		long reserve = target / 50 + (target % 50 == 0 ? 0 : 1);
		return new M2tsShrinkPlan("PLANNED",
				new M2tsShrinkPlan.M2tsShrinkInput("source.m2ts", "source.clpi", "00001", inventory.duration90k()),
				target, reserve, inventory.sourceBytes(), 0, inventory.sourceBytes(), inventory.sourceBytes(),
				M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED, List.of(0x1102), List.of(), List.of(), Map.of(),
				Map.of(), Engine.FFMPEG, List.of());
	}
}
