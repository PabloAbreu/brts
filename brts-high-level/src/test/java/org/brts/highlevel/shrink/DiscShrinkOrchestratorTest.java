/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-high-level/src/test/java/org/brts/highlevel/shrink/DiscShrinkOrchestratorTest.java' is part of BRTS.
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

package org.brts.highlevel.shrink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.brts.common.m2ts.model.M2tsInfo;
import org.brts.common.m2ts.model.M2tsDescriptor;
import org.brts.common.m2ts.model.M2tsStreamInfo;
import org.brts.common.m2ts.model.M2tsTimingManifest;
import org.brts.common.json.JsonMapperFactory;
import org.brts.common.model.StreamCodingType;
import org.brts.lowlevel.m2ts.PreservingM2tsClipWriter;
import org.brts.lowlevel.model.clpi.ClipInfo;
import org.brts.lowlevel.model.clpi.ClipStream;
import org.brts.lowlevel.model.mpls.MoviePlaylist;
import org.brts.lowlevel.model.mpls.PlayItem;
import org.brts.lowlevel.model.mpls.PlayItemStream;
import org.brts.lowlevel.model.mpls.SubPath;
import org.brts.lowlevel.parser.MoviePlaylistParser;
import org.brts.lowlevel.shrink.BatchWholeM2tsConverter;
import org.brts.lowlevel.shrink.M2tsShrinkCache;
import org.brts.lowlevel.shrink.M2tsShrinkConfig;
import org.brts.lowlevel.shrink.M2tsShrinkInputResolver;
import org.brts.lowlevel.shrink.M2tsShrinkInventory;
import org.brts.lowlevel.shrink.M2tsShrinkPlan;
import org.brts.lowlevel.shrink.M2tsShrinkPlanner;
import org.brts.lowlevel.shrink.MplsShrinkFilter;
import org.brts.lowlevel.shrink.WholeM2tsConverter.M2tsConversionRequest;
import org.brts.lowlevel.utils.video.VideoConversionParams.Engine;
import org.brts.lowlevel.writer.ClipInfoWriter;
import org.brts.lowlevel.writer.MoviePlaylistWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

class DiscShrinkOrchestratorTest {

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void belowMinimumKeepsOriginalPairAndMetadataAndStillEnforcesDiscLimit(boolean overLimit, @TempDir Path temp)
			throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		writeAudioClpi(source.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 4);
		writeAudioPlaylist(source.resolve("BDMV/PLAYLIST/00010.mpls"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 4);
		for (String relative : List.of("CLIPINF/00001.clpi", "PLAYLIST/00010.mpls")) {
			Path backup = source.resolve("BDMV/BACKUP").resolve(relative);
			Files.createDirectories(backup.getParent());
			Files.copy(source.resolve("BDMV").resolve(relative), backup);
		}
		long sourceBytes;
		try (var files = Files.walk(source)) {
			sourceBytes = files.filter(Files::isRegularFile).mapToLong(path -> path.toFile().length()).sum();
		}
		long target = overLimit ? sourceBytes - 1 : 100_000;
		var counts = audioMetadata(source, "00001").inventory();
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var clipPlan = mock(M2tsShrinkPlan.class);
		when(clipPlan.decision()).thenReturn(M2tsShrinkPlan.Decision.VIDEO_BITRATE_BELOW_MINIMUM);
		when(clipPlan.warnings())
				.thenReturn(List.of("Calculated video bitrate 999 kbps is below the configured minimum "
						+ "1000 kbps; the target may not be met"));
		int[] metadataWrites = { 0 };
		Logger logger = (Logger) LoggerFactory.getLogger(DiscShrinkOrchestrator.class);
		var appender = new ListAppender<ILoggingEvent>();
		appender.start();
		logger.addAppender(appender);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, "00001")).thenReturn(counts);
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), eq("00001"), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(any(), eq("00001"), any(), anyLong(), eq(Engine.FFMPEG))).thenReturn(clipPlan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class)) {
			var orchestrator = new DiscShrinkOrchestrator(path -> {
				throw new AssertionError("Skipped clips must not execute a batch");
			}, (root, id) -> audioMetadata(root, id), (path, bytes) -> metadataWrites[0]++);
			if (overLimit) {
				assertThatThrownBy(() -> orchestrator.shrink(source, output, audioRule("DTS"), target, Engine.FFMPEG))
						.isInstanceOf(IOException.class).hasMessageContaining("output retained at " + output)
						.hasMessageContaining("clips changed=0, failed reductions=0")
						.hasMessageContaining("Clip 00001.m2ts reduction skipped").hasMessageContaining("999 kbps")
						.hasMessageContaining("1000 kbps");
			} else {
				var result = orchestrator.shrink(source, output, audioRule("DTS"), target, Engine.FFMPEG);
				assertThat(result.withinLimit()).isTrue();
				assertThat(result.diagnostics()).anySatisfy(s -> assertThat(s).contains("00001.m2ts reduction skipped",
						"999 kbps", "1000 kbps", "target may not be met"));
			}
			assertThat(converters.constructed()).isEmpty();
			assertThat(metadataWrites[0]).isZero();
			assertThat(appender.list).anySatisfy(event -> {
				assertThat(event.getLevel()).isEqualTo(Level.WARN);
				assertThat(event.getFormattedMessage()).contains("00001.m2ts reduction skipped", "999 kbps",
						"1000 kbps");
			});
		} finally {
			logger.detachAppender(appender);
			appender.stop();
		}
		for (String relative : List.of("STREAM/00001.m2ts", "CLIPINF/00001.clpi", "PLAYLIST/00010.mpls",
				"BACKUP/CLIPINF/00001.clpi", "BACKUP/PLAYLIST/00010.mpls")) {
			assertThat(Files.readAllBytes(output.resolve("BDMV").resolve(relative)))
					.isEqualTo(Files.readAllBytes(source.resolve("BDMV").resolve(relative)));
		}
		assertThat(output.resolve(".brts-shrink")).doesNotExist();
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void belowMinimumDoesNotChangeMetadataForSkippedClipWhenAnotherClipIsConverted(boolean overLimit,
			@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		writeAudioClpi(source.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 4);
		Files.copy(source.resolve("BDMV/STREAM/00001.m2ts"), source.resolve("BDMV/STREAM/00002.m2ts"));
		Files.copy(source.resolve("BDMV/CLIPINF/00001.clpi"), source.resolve("BDMV/CLIPINF/00002.clpi"));
		writeAudioPlaylist(source.resolve("BDMV/PLAYLIST/00010.mpls"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 4,
				"00001", "00002");
		Path backupPlaylist = source.resolve("BDMV/BACKUP/PLAYLIST/00010.mpls");
		Files.createDirectories(backupPlaylist.getParent());
		Files.copy(source.resolve("BDMV/PLAYLIST/00010.mpls"), backupPlaylist);
		Path backupClpi = source.resolve("BDMV/BACKUP/CLIPINF/00001.clpi");
		Files.createDirectories(backupClpi.getParent());
		Files.copy(source.resolve("BDMV/CLIPINF/00001.clpi"), backupClpi);
		long sourceBytes;
		try (var files = Files.walk(source)) {
			sourceBytes = files.filter(Files::isRegularFile).mapToLong(path -> path.toFile().length()).sum();
		}
		long target = overLimit ? sourceBytes - 7 : 100_000;
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var skipped = mock(M2tsShrinkPlan.class);
		when(skipped.decision()).thenReturn(M2tsShrinkPlan.Decision.VIDEO_BITRATE_BELOW_MINIMUM);
		when(skipped.warnings()).thenReturn(List.of("Calculated video bitrate 999 kbps below minimum 1000 kbps"));
		var converted = mock(M2tsShrinkPlan.class);
		when(converted.decision()).thenReturn(M2tsShrinkPlan.Decision.AUDIO_CONVERSION_FITS_ESTIMATE);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(eq(source), any()))
					.thenAnswer(call -> audioMetadata(source, call.getArgument(1)).inventory());
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), any(), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(any(), eq("00001"), any(), anyLong(), any())).thenReturn(skipped);
			when(mock.plan(any(), eq("00002"), any(), anyLong(), any())).thenReturn(converted);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(call -> {
				var request = (org.brts.lowlevel.shrink.WholeM2tsConverter.M2tsConversionRequest) call.getArgument(0);
				assertThat(request.clipId()).isEqualTo("00002");
				Files.writeString(output.resolve("BDMV/STREAM/00002.m2ts"), "converted");
				writeAudioClpi(output.resolve("BDMV/CLIPINF/00002.clpi"), StreamCodingType.DTS, 6, 4);
				return null;
			}).when(mock).convert(any());
		})) {
			var orchestrator = new DiscShrinkOrchestrator(path -> {
				throw new AssertionError("Conversion is mocked");
			}, (root, id) -> audioMetadata(root, id));
			if (overLimit) {
				assertThatThrownBy(() -> orchestrator.shrink(source, output, audioRule("DTS"), target, Engine.FFMPEG))
						.isInstanceOf(IOException.class).hasMessageContaining("output retained at " + output)
						.hasMessageContaining("clips changed=1, failed reductions=0")
						.hasMessageContaining("00001.m2ts reduction skipped").hasMessageContaining("999 kbps")
						.hasMessageContaining("1000 kbps");
			} else {
				var result = orchestrator.shrink(source, output, audioRule("DTS"), target, Engine.FFMPEG);
				assertThat(result.withinLimit()).isTrue();
				assertThat(result.diagnostics()).anySatisfy(
						s -> assertThat(s).contains("00001.m2ts reduction skipped", "999 kbps", "1000 kbps"));
			}
			assertThat(converters.constructed()).hasSize(1);
		}
		assertOriginalPair(source, output);
		assertThat(Files.readAllBytes(output.resolve("BDMV/BACKUP/CLIPINF/00001.clpi")))
				.isEqualTo(Files.readAllBytes(backupClpi));
		for (String relative : List.of("BDMV/PLAYLIST/00010.mpls", "BDMV/BACKUP/PLAYLIST/00010.mpls")) {
			var items = new MoviePlaylistParser().parse(output.resolve(relative)).getPlayItems();
			assertThat(items.get(0).getStreams().getFirst().getCodingType())
					.isEqualTo(StreamCodingType.DTS_HD_MASTER_AUDIO);
			assertThat(items.get(1).getStreams().getFirst().getCodingType()).isEqualTo(StreamCodingType.DTS);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = { "DTS", "AC3_640_KBPS_5_1", "AC3_192_KBPS_STEREO" })
	void convertsFittingClipAndPublishesActualAttributesToBothPlaylists(String mode, @TempDir Path temp)
			throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		writeAudioClpi(source.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 4);
		writeAudioPlaylist(source.resolve("BDMV/PLAYLIST/00010.mpls"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 4);
		Path backup = source.resolve("BDMV/BACKUP/PLAYLIST/00010.mpls");
		Files.createDirectories(backup.getParent());
		writeAudioPlaylist(backup, StreamCodingType.DTS_HD_MASTER_AUDIO, 3, 1);
		Path backupClpi = source.resolve("BDMV/BACKUP/CLIPINF/00001.clpi");
		Files.createDirectories(backupClpi.getParent());
		Files.copy(source.resolve("BDMV/CLIPINF/00001.clpi"), backupClpi);
		var counts = audioMetadata(source, "00001").inventory();
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var clipPlan = mock(M2tsShrinkPlan.class);
		when(clipPlan.decision()).thenReturn(mode.equals("DTS") ? M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED
				: M2tsShrinkPlan.Decision.AUDIO_CONVERSION_FITS_ESTIMATE);
		StreamCodingType resultType = mode.equals("DTS") ? StreamCodingType.DTS : StreamCodingType.DOLBY_AC3;
		int layout = mode.equals("AC3_640_KBPS_5_1") ? 6 : 3;
		int sample = 1;
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, "00001")).thenReturn(counts);
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), eq("00001"), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(eq(counts), eq("00001"), any(), anyLong(), eq(Engine.FFMPEG))).thenReturn(clipPlan);
		});
				var mpls = mockStatic(MplsShrinkFilter.class, CALLS_REAL_METHODS);
				var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
					doAnswer(invocation -> {
						var request = (org.brts.lowlevel.shrink.WholeM2tsConverter.M2tsConversionRequest) invocation
								.getArgument(0);
						assertThat(request.config().getAudioDownconversions()).containsExactlyEntriesOf(
								Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.valueOf(mode)));
						Files.writeString(output.resolve("BDMV/STREAM/00001.m2ts"), "converted");
						writeAudioClpi(output.resolve("BDMV/CLIPINF/00001.clpi"), resultType, layout, sample);
						return null;
					}).when(mock).convert(any());
				})) {
			var result = new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> audioMetadata(root, id)).shrink(source, output, audioRule(mode), 100_000, Engine.FFMPEG);
			assertThat(result.withinLimit()).isTrue();
			assertThat(converters.constructed()).hasSize(1);
			var expected = mode.equals("DTS") ? new MplsShrinkFilter.AudioAttributes((byte) 0x82, 6, 4)
					: new MplsShrinkFilter.AudioAttributes((byte) 0x81, layout, 1);
			mpls.verify(() -> MplsShrinkFilter.preflightAudioUpdates(any(), any(), eq(false),
					eq(Map.of("00001", Map.of(0x1100, expected))), any()), org.mockito.Mockito.atLeast(2));
			verify(planners.constructed().getFirst()).plan(eq(counts), eq("00001"),
					org.mockito.ArgumentMatchers.argThat(config -> config.getAudioDownconversions()
							.equals(Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.valueOf(mode)))),
					anyLong(), eq(Engine.FFMPEG));
			verify(caches.constructed().getFirst()).prepare(eq(source), eq("00001"),
					org.mockito.ArgumentMatchers.argThat(config -> config.getAudioDownconversions()
							.equals(Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.valueOf(mode)))),
					eq(output), any());
		}
		for (String relative : List.of("BDMV/PLAYLIST/00010.mpls", "BDMV/BACKUP/PLAYLIST/00010.mpls")) {
			var audio = new MoviePlaylistParser().parse(output.resolve(relative)).getPlayItems().getFirst().getStreams()
					.stream().filter(s -> s.getPid() == 0x1100).findFirst().orElseThrow();
			assertThat(audio.getCodingType()).isEqualTo(resultType);
			assertThat(audio.getAudioChannelLayout()).isEqualTo(layout);
			assertThat(audio.getSampleRate()).isEqualTo(sample);
		}
		assertThat(Files.readAllBytes(output.resolve("BDMV/BACKUP/CLIPINF/00001.clpi")))
				.isEqualTo(Files.readAllBytes(output.resolve("BDMV/CLIPINF/00001.clpi")));
	}

	@ParameterizedTest
	@ValueSource(ints = { 1, 3, 6 })
	void publishesActualTrueHdCoreLayout(int layout, @TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		writeAudioClpi(source.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DOLBY_TRUEHD, 6, 1);
		writeAudioPlaylist(source.resolve("BDMV/PLAYLIST/00010.mpls"), StreamCodingType.DOLBY_TRUEHD, 6, 1);
		for (String relative : List.of("CLIPINF/00001.clpi", "PLAYLIST/00010.mpls")) {
			Path backup = source.resolve("BDMV/BACKUP").resolve(relative);
			Files.createDirectories(backup.getParent());
			Files.copy(source.resolve("BDMV").resolve(relative), backup);
		}
		var counts = audioMetadata(source, "00001", StreamCodingType.DOLBY_TRUEHD).inventory();
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var clipPlan = mock(M2tsShrinkPlan.class);
		when(clipPlan.decision()).thenReturn(M2tsShrinkPlan.Decision.AUDIO_CONVERSION_FITS_ESTIMATE);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, "00001")).thenReturn(counts);
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), eq("00001"), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(eq(counts), eq("00001"), any(), anyLong(), eq(Engine.FFMPEG))).thenReturn(clipPlan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(invocation -> {
				M2tsConversionRequest request = invocation.getArgument(0);
				assertThat(request.config().getAudioDownconversions()).containsEntry(0x1100,
						M2tsShrinkConfig.AudioDownconversion.TRUEHD_AC3_CORE);
				Files.writeString(output.resolve("BDMV/STREAM/00001.m2ts"), "converted");
				writeAudioClpi(output.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DOLBY_AC3, layout, 1);
				return null;
			}).when(mock).convert(any());
		})) {
			var result = new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> audioMetadata(root, id, StreamCodingType.DOLBY_TRUEHD)).shrink(source, output,
					audioRule("TRUEHD_AC3_CORE"), 100_000, Engine.FFMPEG);
			assertThat(result.withinLimit()).isTrue();
			assertThat(converters.constructed()).hasSize(1);
		}
		for (String relative : List.of("BDMV/PLAYLIST/00010.mpls", "BDMV/BACKUP/PLAYLIST/00010.mpls")) {
			var stream = new MoviePlaylistParser().parse(output.resolve(relative)).getPlayItems().getFirst()
					.getStreams().getFirst();
			assertThat(stream.getCodingType()).isEqualTo(StreamCodingType.DOLBY_AC3);
			assertThat(stream.getAudioChannelLayout()).isEqualTo(layout);
		}
		assertThat(Files.readAllBytes(output.resolve("BDMV/BACKUP/CLIPINF/00001.clpi")))
				.isEqualTo(Files.readAllBytes(output.resolve("BDMV/CLIPINF/00001.clpi")));
	}

	@ParameterizedTest
	@ValueSource(ints = { 3, 6 })
	void trueHdFixedProfilePublishesOnlyTheRequestedLayout(int layout, @TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		writeAudioClpi(source.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DOLBY_TRUEHD, 6, 1);
		writeAudioPlaylist(source.resolve("BDMV/PLAYLIST/00010.mpls"), StreamCodingType.DOLBY_TRUEHD, 6, 1);
		var counts = audioMetadata(source, "00001", StreamCodingType.DOLBY_TRUEHD).inventory();
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var clipPlan = mock(M2tsShrinkPlan.class);
		when(clipPlan.decision()).thenReturn(M2tsShrinkPlan.Decision.AUDIO_CONVERSION_FITS_ESTIMATE);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, "00001")).thenReturn(counts);
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), eq("00001"), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(eq(counts), eq("00001"), any(), anyLong(), eq(Engine.FFMPEG))).thenReturn(clipPlan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(invocation -> {
				M2tsConversionRequest request = invocation.getArgument(0);
				assertThat(request.config().getAudioDownconversions()).containsEntry(0x1100,
						M2tsShrinkConfig.AudioDownconversion.AC3_640_KBPS_5_1);
				Files.writeString(output.resolve("BDMV/STREAM/00001.m2ts"), "converted");
				writeAudioClpi(output.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DOLBY_AC3, layout, 1);
				return null;
			}).when(mock).convert(any());
		})) {
			var result = new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> audioMetadata(root, id, StreamCodingType.DOLBY_TRUEHD)).shrink(source, output,
					audioRule("AC3_640_KBPS_5_1"), 100_000, Engine.FFMPEG);
			var stream = new MoviePlaylistParser().parse(output.resolve("BDMV/PLAYLIST/00010.mpls")).getPlayItems()
					.getFirst().getStreams().getFirst();
			if (layout == 6) {
				assertThat(stream.getCodingType()).isEqualTo(StreamCodingType.DOLBY_AC3);
				assertThat(stream.getAudioChannelLayout()).isEqualTo(6);
			} else {
				assertOriginalPair(source, output);
				assertThat(stream.getCodingType()).isEqualTo(StreamCodingType.DOLBY_TRUEHD);
				assertThat(result.diagnostics()).anyMatch(s -> s.contains("Output CLPI audio attributes do not match"));
			}
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void unsafeClpiOrBackupPlaylistIsFixedBeforeCopy(boolean badBackup, @TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		if (badBackup) {
			writeAudioClpi(source.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 1);
			writeAudioPlaylist(source.resolve("BDMV/PLAYLIST/00010.mpls"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 1);
			Path backup = source.resolve("BDMV/BACKUP/PLAYLIST/00010.mpls");
			Files.createDirectories(backup.getParent());
			writeAudioPlaylist(backup, StreamCodingType.DTS_HD_MASTER_AUDIO, 0, 0);
		}
		long bytes;
		try (var paths = Files.walk(source)) {
			bytes = paths.filter(Files::isRegularFile).mapToLong(path -> path.toFile().length()).sum();
		}
		Path output = temp.resolve("output");
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class)) {
			assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> audioMetadata(root, id)).shrink(source, output, audioRule("DTS"), bytes - 1,
					Engine.FFMPEG)).isInstanceOf(IOException.class).hasMessageContaining("unreachable before copying")
					.hasMessageContaining("planned fixed=" + bytes + " bytes")
					.hasMessageContaining(badBackup ? "BACKUP/PLAYLIST" : "audio CLPI preflight failed");
			assertThat(resolvers.constructed()).isEmpty();
		}
		assertThat(output).isEmptyDirectory();
	}

	@Test
	void failedOutputAttributeValidationRestoresPairWithoutPlaylistEdits(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		writeAudioClpi(source.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 1);
		writeAudioPlaylist(source.resolve("BDMV/PLAYLIST/00010.mpls"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 1);
		var counts = audioMetadata(source, "00001").inventory();
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var clipPlan = mock(M2tsShrinkPlan.class);
		when(clipPlan.decision()).thenReturn(M2tsShrinkPlan.Decision.AUDIO_CONVERSION_FITS_ESTIMATE);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, "00001")).thenReturn(counts);
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), eq("00001"), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(any(), any(), any(), anyLong(), any())).thenReturn(clipPlan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(invocation -> {
				Files.writeString(output.resolve("BDMV/STREAM/00001.m2ts"), "converted");
				writeAudioClpi(output.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DOLBY_AC3, 6, 1);
				return null;
			}).when(mock).convert(any());
		})) {
			var result = new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> audioMetadata(root, id)).shrink(source, output, audioRule("AC3_192_KBPS_STEREO"), 100_000,
					Engine.FFMPEG);
			assertOriginalPair(source, output);
			assertThat(Files.readAllBytes(output.resolve("BDMV/PLAYLIST/00010.mpls")))
					.isEqualTo(Files.readAllBytes(source.resolve("BDMV/PLAYLIST/00010.mpls")));
			assertThat(result.diagnostics()).anyMatch(s -> s.contains("Output CLPI audio attributes do not match"));
		}
	}

	@Test
	void replansBudgetAfterUnsafeAudioClpi(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		Files.copy(source.resolve("BDMV/STREAM/00001.m2ts"), source.resolve("BDMV/STREAM/00002.m2ts"));
		writeAudioClpi(source.resolve("BDMV/CLIPINF/00002.clpi"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 4);
		long fixed = Files.size(source.resolve("BDMV/STREAM/00001.m2ts"))
				+ Files.size(source.resolve("BDMV/CLIPINF/00001.clpi"))
				+ Files.size(source.resolve("BDMV/CLIPINF/00002.clpi"));
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var clipPlan = mock(M2tsShrinkPlan.class);
		when(clipPlan.decision()).thenReturn(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, "00002")).thenAnswer(call -> audioMetadata(source, "00002").inventory());
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), eq("00002"), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(any(), eq("00002"), any(), eq(8L), any())).thenReturn(clipPlan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(call -> {
				Files.writeString(output.resolve("BDMV/STREAM/00002.m2ts"), "reduced");
				writeAudioClpi(output.resolve("BDMV/CLIPINF/00002.clpi"), StreamCodingType.DTS, 6, 4);
				return null;
			}).when(mock).convert(any());
		})) {
			var result = new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> audioMetadata(root, id)).shrink(source, output, audioRule("DTS"), fixed + 8,
					Engine.FFMPEG);
			assertOriginalPair(source, output);
			verify(planners.constructed().getFirst()).plan(any(), eq("00002"), any(), eq(8L), eq(Engine.FFMPEG));
			assertThat(result.diagnostics())
					.anyMatch(s -> s.contains("00001") && s.contains("audio CLPI preflight failed"));
		}
	}

	@Test
	void irrelevantLanguageRuleDoesNotTriggerAudioPreflightOrConversion(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		var descriptor = audioRule("DTS");
		descriptor.getAudioDowngradeRules().getFirst().setLanguages(List.of("fra"));
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class)) {
			var result = new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> audioMetadata(root, id)).shrink(source, output, descriptor, 100_000, Engine.FFMPEG);
			assertOriginalPair(source, output);
			assertThat(resolvers.constructed()).isEmpty();
			assertThat(result.diagnostics()).noneMatch(s -> s.contains("audio CLPI preflight failed"));
		}
	}

	@Test
	void filteredAudioIsExcludedFromConversionConfig(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		writeAudioClpi(source.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 4);
		var base = audioMetadata(source, "00001");
		var tracks = new ArrayList<>(base.inventory().tracks());
		tracks.add(
				new M2tsShrinkInventory.Track(0x1101, StreamCodingType.DTS_HD_MASTER_AUDIO, "jpn", 2000, 0, 6, 48000));
		var counts = new M2tsShrinkInventory(base.inventory().m2tsPath(), base.inventory().clpiPath(),
				base.inventory().sourceBytes(), base.inventory().duration90k(), tracks);
		var metadata = new M2tsShrinkInputResolver.Metadata(counts, base.info(), base.applicationType(), false);
		var descriptor = audioRule("DTS");
		descriptor.setAudioLanguages(List.of("eng"));
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, "00001")).thenReturn(counts);
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), eq("00001"), any(), eq(output), any())).thenAnswer(call -> {
				M2tsShrinkConfig config = call.getArgument(2);
				assertThat(config.getAudioPids()).containsExactly(0x1100);
				assertThat(config.getAudioDownconversions())
						.containsExactlyEntriesOf(Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.DTS));
				throw new IOException("test extraction failure");
			});
		})) {
			var result = new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> metadata).shrink(source, output, descriptor, 100_000, Engine.FFMPEG);
			assertOriginalPair(source, output);
			assertThat(caches.constructed()).hasSize(1);
			assertThat(result.diagnostics()).anyMatch(s -> s.contains("test extraction failure"));
		}
	}

	@Test
	void preflightsIndividualAndSimultaneousSuccessButPublishesOnlySuccessfulClips(@TempDir Path temp)
			throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		writeAudioClpi(source.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 4);
		Files.copy(source.resolve("BDMV/STREAM/00001.m2ts"), source.resolve("BDMV/STREAM/00002.m2ts"));
		Files.copy(source.resolve("BDMV/CLIPINF/00001.clpi"), source.resolve("BDMV/CLIPINF/00002.clpi"));
		writeAudioPlaylist(source.resolve("BDMV/PLAYLIST/00010.mpls"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 4,
				"00001", "00002");
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var clipPlan = mock(M2tsShrinkPlan.class);
		when(clipPlan.decision()).thenReturn(M2tsShrinkPlan.Decision.AUDIO_CONVERSION_FITS_ESTIMATE);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(eq(source), any()))
					.thenAnswer(call -> audioMetadata(source, call.getArgument(1)).inventory());
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), any(), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(any(), any(), any(), anyLong(), any())).thenReturn(clipPlan);
		});
				var mpls = mockStatic(MplsShrinkFilter.class, CALLS_REAL_METHODS);
				var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
					doAnswer(call -> {
						var request = (org.brts.lowlevel.shrink.WholeM2tsConverter.M2tsConversionRequest) call
								.getArgument(0);
						if (request.clipId().equals("00002")) {
							throw new IOException("encoder failed");
						}
						Files.writeString(output.resolve("BDMV/STREAM/00001.m2ts"), "converted");
						writeAudioClpi(output.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DTS, 3, 1);
						return null;
					}).when(mock).convert(any());
				})) {
			var result = new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> audioMetadata(root, id)).shrink(source, output, audioRule("DTS"), 100_000, Engine.FFMPEG);
			var attributes = new MplsShrinkFilter.AudioAttributes((byte) 0x82, 6, 4);
			var one = Map.of(0x1100, attributes);
			mpls.verify(() -> MplsShrinkFilter.preflightAudioUpdates(any(), any(), eq(false), eq(Map.of("00001", one)),
					any()), org.mockito.Mockito.atLeastOnce());
			mpls.verify(() -> MplsShrinkFilter.preflightAudioUpdates(any(), any(), eq(false), eq(Map.of("00002", one)),
					any()), org.mockito.Mockito.atLeastOnce());
			mpls.verify(() -> MplsShrinkFilter.preflightAudioUpdates(any(), any(), eq(false),
					eq(Map.of("00001", one, "00002", one)), any()), org.mockito.Mockito.atLeastOnce());
			assertThat(result.diagnostics()).anyMatch(s -> s.contains("00002.m2ts reduction failed"));
		}
		assertThat(Files.readAllBytes(output.resolve("BDMV/STREAM/00002.m2ts")))
				.isEqualTo(Files.readAllBytes(source.resolve("BDMV/STREAM/00002.m2ts")));
		var items = new MoviePlaylistParser().parse(output.resolve("BDMV/PLAYLIST/00010.mpls")).getPlayItems();
		assertThat(items.get(0).getStreams().getFirst().getCodingType()).isEqualTo(StreamCodingType.DTS);
		assertThat(items.get(0).getStreams().getFirst().getAudioChannelLayout()).isEqualTo(3);
		assertThat(items.get(1).getStreams().getFirst().getCodingType())
				.isEqualTo(StreamCodingType.DTS_HD_MASTER_AUDIO);
		assertThat(items.get(1).getStreams().getFirst().getSampleRate()).isEqualTo(4);
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void handlesNoReferencesAndRollsBackPartiallyPublishedMetadata(boolean failPublisher, @TempDir Path temp)
			throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		writeAudioClpi(source.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 4);
		if (failPublisher) {
			writeAudioPlaylist(source.resolve("BDMV/PLAYLIST/00010.mpls"), StreamCodingType.DTS_HD_MASTER_AUDIO, 6, 4);
			Path backup = source.resolve("BDMV/BACKUP/PLAYLIST/00010.mpls");
			Files.createDirectories(backup.getParent());
			Files.copy(source.resolve("BDMV/PLAYLIST/00010.mpls"), backup);
		}
		var counts = audioMetadata(source, "00001").inventory();
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var clipPlan = mock(M2tsShrinkPlan.class);
		when(clipPlan.decision()).thenReturn(M2tsShrinkPlan.Decision.AUDIO_CONVERSION_FITS_ESTIMATE);
		int[] writes = { 0 };
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, "00001")).thenReturn(counts);
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), eq("00001"), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(any(), any(), any(), anyLong(), any())).thenReturn(clipPlan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(call -> {
				Files.writeString(output.resolve("BDMV/STREAM/00001.m2ts"), "converted");
				writeAudioClpi(output.resolve("BDMV/CLIPINF/00001.clpi"), StreamCodingType.DTS, 6, 4);
				return null;
			}).when(mock).convert(any());
		})) {
			var orchestrator = new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> audioMetadata(root, id), (path, bytes) -> {
				if (++writes[0] == 2) {
					throw new IOException("publication failed");
				}
				Files.write(path, bytes);
			});
			var result = orchestrator.shrink(source, output, audioRule("DTS"), 100_000, Engine.FFMPEG);
			if (failPublisher) {
				assertThat(writes[0]).isEqualTo(2);
				assertOriginalPair(source, output);
				for (String relative : List.of("BDMV/PLAYLIST/00010.mpls", "BDMV/BACKUP/PLAYLIST/00010.mpls")) {
					assertThat(Files.readAllBytes(output.resolve(relative)))
							.isEqualTo(Files.readAllBytes(source.resolve(relative)));
				}
				assertThat(result.diagnostics())
						.anyMatch(s -> s.contains("all changed M2TS/CLPI pairs") && s.contains("publication failed"));
			} else {
				assertThat(writes[0]).isZero();
				assertThat(output.resolve("BDMV/STREAM/00001.m2ts")).hasContent("converted");
			}
		}
	}

	@Test
	void copiesDiscTreeAndReportsWholeTreeSize(@TempDir Path temp) throws Exception {
		Files.createDirectories(temp.resolve("source/BDMV/STREAM"));
		Files.createDirectories(temp.resolve("source/BDMV/PLAYLIST"));
		Files.createDirectories(temp.resolve("source/BDMV/CLIPINF"));
		Files.writeString(temp.resolve("source/BDMV/index.bdmv"), "index");
		Path output = temp.resolve("output");

		var result = new DiscShrinkOrchestrator(path -> {
			throw new IOException("No clips should require conversion");
		}).shrink(temp.resolve("source"), output, new DiscShrinkDescriptor(), 100, Engine.FFMPEG);

		assertThat(result.withinLimit()).isTrue();
		assertThat(result.actualBytes()).isEqualTo(5);
		assertThat(output.resolve("BDMV/index.bdmv")).hasContent("index");
	}

	@Test
	void dryRunPersistsPlanWithoutCopyingAndResumeLoadsItWithoutDiscovery(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		var discovered = new java.util.concurrent.atomic.AtomicInteger();
		var dryRun = new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("A fitting plan must not execute a conversion");
		}, (root, id) -> {
			discovered.incrementAndGet();
			return metadata(root, 900_000);
		}).shrink(source, output, new DiscShrinkDescriptor(), 10_000, Engine.FFMPEG, true, false);

		assertThat(dryRun.dryRun()).isTrue();
		assertThat(dryRun.planFile()).isEqualTo(output.resolve(".brts-shrink/disc-shrink-plan.json"));
		assertThat(dryRun.planFile()).isRegularFile();
		assertThat(output.resolve("BDMV")).doesNotExist();
		assertThat(discovered.get()).isEqualTo(1);
		assertThat(Files.readString(dryRun.planFile())).contains("\"schemaVersion\" : 1", "00001");
		var planJson = JsonMapperFactory.get().readTree(dryRun.planFile().toFile());
		((com.fasterxml.jackson.databind.node.ObjectNode) planJson.path("plan").path("clips").path("00001"))
				.put("targetBytes", 14);
		JsonMapperFactory.get().writeValue(dryRun.planFile().toFile(), planJson);

		var resumed = new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("Fitting clips must not execute a conversion");
		}, (root, id) -> {
			throw new AssertionError("Resume must not rediscover clips");
		}).shrink(source, output, new DiscShrinkDescriptor(), 10_000, Engine.FFMPEG, false, true);

		assertThat(resumed.dryRun()).isFalse();
		assertThat(resumed.withinLimit()).isTrue();
		assertThat(resumed.diagnostics()).anySatisfy(diagnostic -> assertThat(diagnostic).contains("target=14 bytes"));
		assertOriginalPair(source, output);
		assertThat(output.resolve(".brts-shrink")).doesNotExist();
	}

	@Test
	void lpcmConversionIsFixedInDryRunAndOriginalPairIsCopiedOnResume(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		var descriptor = audioRule("AC3_192_KBPS_STEREO");
		var orchestrator = new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("LPCM conversion must not execute");
		}, (root, id) -> audioMetadata(root, id, StreamCodingType.LPCM));
		var dry = orchestrator.shrink(source, output, descriptor, 10_000, Engine.FFMPEG, true, false);
		var json = JsonMapperFactory.get().readTree(dry.planFile().toFile());
		var clip = json.path("plan").path("clips").path("00001");
		assertThat(clip.path("reducible").asBoolean()).isFalse();
		assertThat(clip.path("note").asText()).contains("LPCM conversion disabled", "sample delay");
		assertThat(json.path("plan").path("fixedBytes").asLong())
				.isEqualTo(Files.size(source.resolve("BDMV/STREAM/00001.m2ts"))
						+ Files.size(source.resolve("BDMV/CLIPINF/00001.clpi")));
		var result = orchestrator.shrink(source, output, descriptor, 10_000, Engine.FFMPEG, false, true);
		assertThat(result.withinLimit()).isTrue();
		assertThat(result.diagnostics()).anyMatch(s -> s.contains("LPCM conversion disabled"));
		assertOriginalPair(source, output);
	}

	@Test
	void lpcmConversionCannotMakeAnUnreachableDiscTargetAppearFeasible(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		long sourceBytes = Files.size(source.resolve("BDMV/STREAM/00001.m2ts"))
				+ Files.size(source.resolve("BDMV/CLIPINF/00001.clpi"));
		assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("LPCM conversion must not execute");
		}, (root, id) -> audioMetadata(root, id, StreamCodingType.LPCM)).shrink(source, output,
				audioRule("AC3_192_KBPS_STEREO"), sourceBytes - 1, Engine.FFMPEG)).isInstanceOf(IOException.class)
				.hasMessageContaining("target is unreachable").hasMessageContaining("LPCM conversion disabled")
				.hasMessageContaining("no files were copied");
		assertThat(output.resolve("BDMV")).doesNotExist();
		assertThat(source.resolve("BDMV/STREAM/00001.m2ts")).hasContent("original stream");
		assertThat(source.resolve("BDMV/CLIPINF/00001.clpi")).hasContent("original clpi");
	}

	@Test
	void resumeRejectsLegacyPlanRequestingLpcmConversion(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		var descriptor = new DiscShrinkDescriptor();
		var orchestrator = new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("LPCM conversion must not execute");
		}, (root, id) -> audioMetadata(root, id, StreamCodingType.LPCM));
		Path planFile = orchestrator.shrink(source, output, descriptor, 10_000, Engine.FFMPEG, true, false).planFile();
		var json = JsonMapperFactory.get().readTree(planFile.toFile());
		var clip = (com.fasterxml.jackson.databind.node.ObjectNode) json.path("plan").path("clips").path("00001");
		clip.putObject("audioDownconversions").put("4352", "AC3_192_KBPS_STEREO");
		JsonMapperFactory.get().writeValue(planFile.toFile(), json);
		assertThatThrownBy(() -> orchestrator.shrink(source, output, descriptor, 10_000, Engine.FFMPEG, false, true))
				.isInstanceOf(IOException.class).hasMessageContaining("Saved clip 00001 requests LPCM conversion")
				.hasMessageContaining("sample delay").hasMessageContaining("--dry-run");
		assertThat(output.resolve("BDMV")).doesNotExist();
	}

	@Test
	void resumeRejectsChangedSourceBeforeCopying(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("No conversion expected");
		}, (root, id) -> metadata(root, 900_000)).shrink(source, output, new DiscShrinkDescriptor(), 10_000,
				Engine.FFMPEG, true, false);
		Files.writeString(source.resolve("BDMV/STREAM/00001.m2ts"), "modified source stream");

		assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("No conversion expected");
		}, (root, id) -> {
			throw new AssertionError("Resume must not rediscover clips");
		}).shrink(source, output, new DiscShrinkDescriptor(), 10_000, Engine.FFMPEG, false, true))
				.isInstanceOf(IOException.class).hasMessageContaining("Source disc files changed");
		assertThat(output.resolve("BDMV")).doesNotExist();
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void resumeAcceptsPlansWithUnchangedClips(boolean mixed, @TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		if (mixed) {
			Files.copy(source.resolve("BDMV/STREAM/00001.m2ts"), source.resolve("BDMV/STREAM/00002.m2ts"));
			Files.copy(source.resolve("BDMV/CLIPINF/00001.clpi"), source.resolve("BDMV/CLIPINF/00002.clpi"));
		}
		Path output = temp.resolve("output");
		var dryRun = new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("No conversion expected");
		}, (root, id) -> metadata(root, mixed && id.equals("00002") ? 900_000 : 0)).shrink(source, output,
				new DiscShrinkDescriptor(), 10_000, Engine.FFMPEG, true, false);
		var json = JsonMapperFactory.get().readTree(dryRun.planFile().toFile());
		assertThat(json.path("plan").path("fixedBytes").asLong())
				.isGreaterThan(json.path("inventory").path("fixedBytes").asLong());
		if (mixed) {
			assertThat(json.path("plan").path("clips").path("00002").path("reducible").asBoolean()).isTrue();
		}

		var result = new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("No conversion expected");
		}, (root, id) -> {
			throw new AssertionError("Resume must not rediscover clips");
		}).shrink(source, output, new DiscShrinkDescriptor(), 10_000, Engine.FFMPEG, false, true);
		assertThat(result.withinLimit()).isTrue();
		assertOriginalPair(source, output);
	}

	@ParameterizedTest
	@ValueSource(strings = { "plan", "inventory", "diagnostics", "sourceFiles", "plan.targetBytes", "plan.clips",
			"inventory.clips", "fixedBytes", "clipTarget", "clipId", "inventoryMismatch" })
	void resumeReportsSpecificPlanProblem(String problem, @TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		var orchestrator = new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("No conversion expected");
		}, (root, id) -> metadata(root, 900_000));
		Path planFile = orchestrator
				.shrink(source, output, new DiscShrinkDescriptor(), 10_000, Engine.FFMPEG, true, false).planFile();
		var json = (com.fasterxml.jackson.databind.node.ObjectNode) JsonMapperFactory.get().readTree(planFile.toFile());
		var plan = (com.fasterxml.jackson.databind.node.ObjectNode) json.path("plan");
		var inventory = (com.fasterxml.jackson.databind.node.ObjectNode) json.path("inventory");
		var clips = (com.fasterxml.jackson.databind.node.ObjectNode) plan.path("clips");
		var clip = (com.fasterxml.jackson.databind.node.ObjectNode) clips.path("00001");
		String expected = switch (problem) {
		case "plan", "inventory", "diagnostics", "sourceFiles" -> {
			json.putNull(problem);
			yield "missing " + problem;
		}
		case "plan.targetBytes" -> {
			plan.put("targetBytes", 9999);
			yield "plan.targetBytes mismatch: plan=9999, expected=10000";
		}
		case "plan.clips" -> {
			plan.putNull("clips");
			yield "missing plan.clips";
		}
		case "inventory.clips" -> {
			inventory.putNull("clips");
			yield "inventory.clips";
		}
		case "fixedBytes" -> {
			plan.put("fixedBytes", plan.path("fixedBytes").asLong() + 1);
			yield "fixed bytes mismatch: plan=";
		}
		case "clipTarget" -> {
			clip.put("targetBytes", -1);
			yield "Invalid target for clip 00001: target=-1";
		}
		case "clipId" -> {
			clip.put("clipId", "00002");
			yield "mismatched clip entry for 00001";
		}
		case "inventoryMismatch" -> {
			clips.remove("00001");
			yield "missing from plan=[00001]";
		}
		default -> throw new AssertionError(problem);
		};
		JsonMapperFactory.get().writeValue(planFile.toFile(), json);

		assertThatThrownBy(() -> orchestrator.shrink(source, output, new DiscShrinkDescriptor(), 10_000, Engine.FFMPEG,
				false, true)).isInstanceOf(IOException.class).hasMessageContaining(expected)
				.hasMessageContaining(planFile.toString()).hasMessageContaining("--dry-run")
				.hasMessageContaining("empty output directory");
		assertThat(output.resolve("BDMV")).doesNotExist();
	}

	@Test
	void rejectsDryRunAndResumeTogetherBeforeAccessingInput(@TempDir Path temp) {
		assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
		}).shrink(temp.resolve("missing-input"), temp.resolve("output"), new DiscShrinkDescriptor(), 100, Engine.FFMPEG,
				true, true)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("--dry-run and --resume are incompatible");
	}

	@Test
	void rejectsFixedFilesOverBudgetBeforeCopying(@TempDir Path temp) throws Exception {
		Files.createDirectories(temp.resolve("source/BDMV/STREAM"));
		Files.createDirectories(temp.resolve("source/BDMV/PLAYLIST"));
		Files.writeString(temp.resolve("source/BDMV/index.bdmv"), "larger than cap");
		Path output = temp.resolve("output");

		assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
		}).shrink(temp.resolve("source"), output, new DiscShrinkDescriptor(), 1, Engine.FFMPEG))
				.isInstanceOf(IOException.class).hasMessageContaining("unreachable before copying or reduction")
				.hasMessageContaining("planned fixed=15 bytes, limit=1 bytes, excess=14 bytes")
				.hasMessageContaining("no files were copied or reduced");
		assertThat(output).isEmptyDirectory();
	}

	@Test
	void acceptsFixedOnlyDiscExactlyAtLimit(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		var result = new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("No conversion expected");
		}, (root, id) -> metadata(root, 0)).shrink(source, temp.resolve("output"), new DiscShrinkDescriptor(),
				Files.size(source.resolve("BDMV/STREAM/00001.m2ts"))
						+ Files.size(source.resolve("BDMV/CLIPINF/00001.clpi")),
				Engine.FFMPEG);
		assertThat(result.withinLimit()).isTrue();
		assertThat(result.actualBytes()).isEqualTo(result.targetBytes());
		assertOriginalPair(source, temp.resolve("output"));
	}

	@ParameterizedTest
	@ValueSource(longs = { 0, 1 })
	void rejectsMixedDiscAfterSurveyWithoutStartingWork(long shortfall, @TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Files.copy(source.resolve("BDMV/STREAM/00001.m2ts"), source.resolve("BDMV/STREAM/00002.m2ts"));
		Files.copy(source.resolve("BDMV/CLIPINF/00001.clpi"), source.resolve("BDMV/CLIPINF/00002.clpi"));
		Path output = temp.resolve("output");
		long fixedBytes = Files.size(source.resolve("BDMV/STREAM/00001.m2ts"))
				+ 2 * Files.size(source.resolve("BDMV/CLIPINF/00001.clpi"));
		List<String> surveyed = new ArrayList<>();
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class);
				var caches = mockConstruction(M2tsShrinkCache.class);
				var converters = mockConstruction(BatchWholeM2tsConverter.class)) {
			assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
				throw new AssertionError("No batch execution expected");
			}, (root, id) -> {
				surveyed.add(id);
				return metadata(root, id, 900_000, ClipInfo.APPLICATION_TYPE_MOVIE, id.equals("00001"));
			}).shrink(source, output, new DiscShrinkDescriptor(), fixedBytes - shortfall, Engine.FFMPEG))
					.isInstanceOf(IOException.class).hasMessageContaining("unreachable before copying or reduction")
					.hasMessageContaining("planned fixed=" + fixedBytes + " bytes, limit=" + (fixedBytes - shortfall))
					.hasMessageContaining(
							shortfall == 0 ? "no bytes remain for nonempty reducible clips" : "excess=1 bytes")
					.hasMessageContaining("nonempty reducible clips=1")
					.hasMessageContaining("Clip 00001.m2ts (15 bytes): unsupported clip topology")
					.hasMessageContaining("ATC-delta preservation unsupported");
			assertThat(surveyed).containsExactly("00001", "00002");
			assertThat(resolvers.constructed()).isEmpty();
			assertThat(caches.constructed()).isEmpty();
			assertThat(converters.constructed()).isEmpty();
		}
		assertThat(output).isEmptyDirectory();
		assertThat(source.resolve("BDMV/STREAM/00001.m2ts")).hasContent("original stream");
		assertThat(source.resolve("BDMV/STREAM/00002.m2ts")).hasContent("original stream");
		assertThat(source.resolve("BDMV/CLIPINF/00001.clpi")).hasContent("original clpi");
		assertThat(source.resolve("BDMV/CLIPINF/00002.clpi")).hasContent("original clpi");
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void copiesUnmanageableClipWithoutParsingFailureAbortingDisc(boolean runtimeFailure, @TempDir Path temp)
			throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		var result = new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("Unmanageable clips must not be converted");
		}, (root, id) -> {
			if (runtimeFailure) {
				throw new IllegalArgumentException("Unsupported metadata");
			}
			throw new IOException("Unreadable CLPI");
		}).shrink(source, output, new DiscShrinkDescriptor(), 10_000, Engine.FFMPEG);

		assertOriginalPair(source, output);
		assertThat(result.actualBytes()).isEqualTo(Files.size(source.resolve("BDMV/STREAM/00001.m2ts"))
				+ Files.size(source.resolve("BDMV/CLIPINF/00001.clpi")));
		assertThat(result.diagnostics()).anyMatch(s -> s.contains("00001") && s.contains("discovery failed"));
	}

	@ParameterizedTest
	@ValueSource(longs = { 0, -1 })
	void copiesDurationlessClipEvenWithOtherwiseSupportedTopology(long duration, @TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		var descriptor = new DiscShrinkDescriptor();
		descriptor.setAudioLanguages(List.of());
		var result = new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("Durationless clips must not be converted");
		}, (root, id) -> metadata(root, duration)).shrink(source, output, descriptor, 10_000, Engine.FFMPEG);

		assertOriginalPair(source, output);
		assertThat(result.withinLimit()).isTrue();
		assertThat(result.diagnostics()).anyMatch(s -> s.contains("00001") && s.contains("without reduction"));
	}

	@Test
	void logsEveryUnsupportedTopologyCondition(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		var base = metadata(source, 0);
		var inventory = new M2tsShrinkInventory(base.inventory().m2tsPath(), base.inventory().clpiPath(),
				base.inventory().sourceBytes(), 0,
				List.of(new M2tsShrinkInventory.Track(0x1012, StreamCodingType.VC1, null, null, 0),
						new M2tsShrinkInventory.Track(0x1013, StreamCodingType.MPEG2_VIDEO, null, null, 0),
						new M2tsShrinkInventory.Track(0x1400, StreamCodingType.INTERACTIVE_GRAPHICS, null, null, 0),
						new M2tsShrinkInventory.Track(0x1101, null, null, null, 0)));
		var menu = new M2tsStreamInfo();
		menu.setPid(0x1400);
		menu.setCodingType(StreamCodingType.INTERACTIVE_GRAPHICS);
		menu.setStreamTypeByte(0x91);
		var unknown = new M2tsStreamInfo();
		unknown.setPid(0x1101);
		unknown.setStreamTypeByte(0xab);
		base.info().setStreams(List.of(menu, unknown));
		base.info().setProgramPidMap(Map.of(1, 0x100, 2, 0x101));
		var metadata = new M2tsShrinkInputResolver.Metadata(inventory, base.info(), ClipInfo.APPLICATION_TYPE_MOVIE + 1,
				true);

		List<String> messages = shrinkAndCaptureDebug(source, temp.resolve("output"), metadata);
		assertOriginalPair(source, temp.resolve("output"));
		assertThat(messages).anySatisfy(s -> assertThat(s).contains("00001.m2ts", "unsupported CLPI application type"))
				.anySatisfy(s -> assertThat(s).contains("00001.m2ts", "ATC-delta"))
				.anySatisfy(s -> assertThat(s).contains("00001.m2ts", "duration", "0 ticks"))
				.anySatisfy(s -> assertThat(s).contains("00001.m2ts", "missing primary", "0x1011"))
				.anySatisfy(s -> assertThat(s).contains("00001.m2ts", "one retained video stream", "found 2"))
				.anySatisfy(s -> assertThat(s).contains("inventory PID 0x1012", "unsupported stream type VC1"))
				.anySatisfy(s -> assertThat(s).contains("inventory PID 0x1013", "unsupported stream type MPEG2_VIDEO"))
				.anySatisfy(s -> assertThat(s).contains("inventory PID 0x1400", "menu stream", "INTERACTIVE_GRAPHICS"))
				.anySatisfy(s -> assertThat(s).contains("inventory PID 0x1101", "unsupported stream type unknown"))
				.anySatisfy(s -> assertThat(s).contains("PMT PID 0x1400", "menu stream", "INTERACTIVE_GRAPHICS"))
				.anySatisfy(s -> assertThat(s).contains("PMT PID 0x1101", "unsupported stream type unknown", "0xab"))
				.anySatisfy(s -> assertThat(s).contains("00001.m2ts", "multiple programs", "2 programs"));
	}

	@Test
	void logsMissingPmtStreams(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		var metadata = metadata(source, 900_000);
		metadata.info().setStreams(null);
		List<String> messages = shrinkAndCaptureDebug(source, temp.resolve("output"), metadata);
		assertOriginalPair(source, temp.resolve("output"));
		assertThat(messages).anySatisfy(s -> assertThat(s).contains("00001.m2ts", "PMT stream metadata is missing"));
	}

	@Test
	void acceptsHevcDolbyVisionCompanionAsOneRetainedVideo(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		var base = metadata(source, 900_000);
		var inventory = new M2tsShrinkInventory(base.inventory().m2tsPath(), base.inventory().clpiPath(),
				base.inventory().sourceBytes(), base.inventory().duration90k(),
				List.of(new M2tsShrinkInventory.Track(0x1011, StreamCodingType.H265_HEVC, null, null, 0),
						new M2tsShrinkInventory.Track(0x1015, StreamCodingType.H265_HEVC, null, null, 0)));
		var metadata = new M2tsShrinkInputResolver.Metadata(inventory, base.info(), ClipInfo.APPLICATION_TYPE_MOVIE,
				false);
		var result = new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("Clip already fits its budget");
		}, (root, id) -> metadata).shrink(source, temp.resolve("output"), new DiscShrinkDescriptor(), 10_000,
				Engine.FFMPEG);
		assertOriginalPair(source, temp.resolve("output"));
		assertThat(result.diagnostics()).noneMatch(s -> s.contains("unsupported clip topology"));
	}

	@Test
	void topologyAcceptsLpcmWithoutAcceptingUnknownOrMenuStreams(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		var base = metadata(source, 900_000);
		var tracks = new ArrayList<>(base.inventory().tracks());
		tracks.add(new M2tsShrinkInventory.Track(0x1105, StreamCodingType.LPCM, "eng", null, 1));
		var inventory = new M2tsShrinkInventory(base.inventory().m2tsPath(), base.inventory().clpiPath(),
				base.inventory().sourceBytes(), base.inventory().duration90k(), tracks);
		var streams = new ArrayList<>(base.info().getStreams());
		var audio = new M2tsStreamInfo();
		audio.setPid(0x1105);
		audio.setCodingType(StreamCodingType.LPCM);
		audio.setStreamTypeByte(0x80);
		streams.add(audio);
		base.info().setStreams(streams);
		var metadata = new M2tsShrinkInputResolver.Metadata(inventory, base.info(), ClipInfo.APPLICATION_TYPE_MOVIE,
				false);
		assertThat(DiscShrinkOrchestrator.supportedTopology(metadata)).isTrue();
		audio.setCodingType(StreamCodingType.INTERACTIVE_GRAPHICS);
		assertThat(DiscShrinkOrchestrator.supportedTopology(metadata)).isFalse();
	}

	private static List<String> shrinkAndCaptureDebug(Path source, Path output,
			M2tsShrinkInputResolver.Metadata metadata) throws IOException {
		Logger logger = (Logger) LoggerFactory.getLogger(DiscShrinkOrchestrator.class);
		Level previousLevel = logger.getLevel();
		var appender = new ListAppender<ILoggingEvent>();
		appender.start();
		logger.addAppender(appender);
		logger.setLevel(Level.DEBUG);
		try {
			new DiscShrinkOrchestrator(path -> {
				throw new AssertionError("Unsupported clips must not be converted");
			}, (root, id) -> metadata).shrink(source, output, new DiscShrinkDescriptor(), 10_000, Engine.FFMPEG);
			return appender.list.stream().filter(event -> event.getLevel() == Level.DEBUG)
					.map(ILoggingEvent::getFormattedMessage).toList();
		} finally {
			logger.detachAppender(appender);
			logger.setLevel(previousLevel);
			appender.stop();
		}
	}

	@Test
	void unreadablePlaylistKeepsAllClipsAndPlaylistUntouched(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Files.writeString(source.resolve("BDMV/PLAYLIST/00010.mpls"), "unsupported playlist");
		Path output = temp.resolve("output");
		var descriptor = new DiscShrinkDescriptor();
		descriptor.setAudioLanguages(List.of());
		var result = new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("Unknown playlist references must prevent conversion");
		}, (root, id) -> metadata(root, 900_000)).shrink(source, output, descriptor, 10_000, Engine.FFMPEG);

		assertOriginalPair(source, output);
		assertThat(output.resolve("BDMV/PLAYLIST/00010.mpls")).hasContent("unsupported playlist");
		assertThat(result.diagnostics()).anyMatch(s -> s.contains("Playlist 00010") && s.contains("all clips"));
	}

	@ParameterizedTest
	@ValueSource(ints = { 1, 2, 3, 4, 5, 6 })
	void unsupportedClpiIsFixedBeforeAllocatingOtherClipBudget(int applicationType, @TempDir Path temp)
			throws Exception {
		Path source = sourcePair(temp);
		Files.copy(source.resolve("BDMV/STREAM/00001.m2ts"), source.resolve("BDMV/STREAM/00002.m2ts"));
		Files.copy(source.resolve("BDMV/CLIPINF/00001.clpi"), source.resolve("BDMV/CLIPINF/00002.clpi"));
		Path output = temp.resolve("output");
		boolean atcDelta = applicationType == ClipInfo.APPLICATION_TYPE_MOVIE;
		long fixedBytes = Files.size(source.resolve("BDMV/STREAM/00001.m2ts"))
				+ Files.size(source.resolve("BDMV/CLIPINF/00001.clpi"))
				+ Files.size(source.resolve("BDMV/CLIPINF/00002.clpi"));
		long eligibleBudget = 8;
		var descriptor = new DiscShrinkDescriptor();
		descriptor.setAudioLanguages(List.of());
		var eligible = metadata(source, "00002", 900_000, ClipInfo.APPLICATION_TYPE_MOVIE, false).inventory();
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var clipPlan = mock(M2tsShrinkPlan.class);
		when(clipPlan.decision()).thenReturn(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, "00002")).thenReturn(eligible);
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), eq("00002"), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(eq(eligible), eq("00002"), any(), eq(eligibleBudget), eq(Engine.FFMPEG)))
					.thenReturn(clipPlan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(invocation -> {
				Files.writeString(output.resolve("BDMV/STREAM/00002.m2ts"), "reduced");
				Files.writeString(output.resolve("BDMV/CLIPINF/00002.clpi"), "new clpi");
				return null;
			}).when(mock).convert(any());
		})) {
			var result = new DiscShrinkOrchestrator(path -> {
				throw new AssertionError("Conversion is mocked");
			}, (root, id) -> metadata(root, id, 900_000,
					id.equals("00001") ? applicationType : ClipInfo.APPLICATION_TYPE_MOVIE,
					id.equals("00001") && atcDelta))
					.shrink(source, output, descriptor, fixedBytes + eligibleBudget, Engine.FFMPEG);

			assertOriginalPair(source, output);
			assertThat(resolvers.constructed()).hasSize(1);
			assertThat(caches.constructed()).hasSize(1);
			assertThat(converters.constructed()).hasSize(1);
			assertThat(planners.constructed()).hasSize(1);
			verify(resolvers.constructed().getFirst()).resolve(source, "00002");
			verify(planners.constructed().getFirst()).plan(eq(eligible), eq("00002"), any(), eq(eligibleBudget),
					eq(Engine.FFMPEG));
			assertThat(output.resolve("BDMV/STREAM/00002.m2ts")).hasContent("reduced");
			assertThat(result.withinLimit()).isTrue();
			assertThat(result.diagnostics()).anyMatch(s -> s.contains("Clip 00001")
					&& s.contains(atcDelta ? "ATC-delta preservation unsupported" : "non-movie CLPI application type"));
		}
	}

	@ParameterizedTest
	@ValueSource(ints = { 0, 1, 2 })
	void restoresBothOriginalFilesAfterFailedAttempt(int publishedFiles, @TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		var descriptor = new DiscShrinkDescriptor();
		descriptor.setAudioLanguages(List.of());
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(any(), eq("00001"))).thenAnswer(invocation -> {
				if (publishedFiles >= 1) {
					Files.writeString(output.resolve("BDMV/STREAM/00001.m2ts"), "partial stream");
				}
				if (publishedFiles >= 2) {
					Files.writeString(output.resolve("BDMV/CLIPINF/00001.clpi"), "partial clip info");
				}
				throw new IOException("Unsupported conversion");
			});
		})) {
			var result = new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> metadata(root, 900_000)).shrink(source, output, descriptor, 10_000, Engine.FFMPEG);

			assertOriginalPair(source, output);
			assertThat(result.diagnostics()).anyMatch(s -> s.contains("00001.m2ts reduction failed")
					&& s.contains("original M2TS/CLPI pair restored") && s.contains("Unsupported conversion"));
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void finalOverrunReportsFailedConversionsAndTheirBudgetImpact(boolean firstClipSucceeds, @TempDir Path temp)
			throws Exception {
		Path source = sourcePair(temp);
		Files.copy(source.resolve("BDMV/STREAM/00001.m2ts"), source.resolve("BDMV/STREAM/00002.m2ts"));
		Files.copy(source.resolve("BDMV/CLIPINF/00001.clpi"), source.resolve("BDMV/CLIPINF/00002.clpi"));
		Path output = temp.resolve("output");
		var descriptor = new DiscShrinkDescriptor();
		descriptor.setAudioLanguages(List.of());
		long fixedBytes = 2 * Files.size(source.resolve("BDMV/CLIPINF/00001.clpi"));
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var clipPlan = mock(M2tsShrinkPlan.class);
		when(clipPlan.decision()).thenReturn(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(eq(source), any())).thenAnswer(invocation -> metadata(source, invocation.getArgument(1),
					900_000, ClipInfo.APPLICATION_TYPE_MOVIE, false).inventory());
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), any(), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(any(), any(), any(), anyLong(), eq(Engine.FFMPEG))).thenReturn(clipPlan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(invocation -> {
				if (firstClipSucceeds && context.getCount() == 1) {
					Files.writeString(output.resolve("BDMV/STREAM/00001.m2ts"), "ok");
					Files.copy(source.resolve("BDMV/CLIPINF/00001.clpi"), output.resolve("BDMV/CLIPINF/00001.clpi"));
					return null;
				}
				throw new IOException("Disc-shrink conversion batch failed",
						new IllegalStateException("Encoder failed"));
			}).when(mock).convert(any());
		})) {
			assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
				throw new AssertionError("Conversion is mocked");
			}, (root, id) -> metadata(root, id, 900_000, ClipInfo.APPLICATION_TYPE_MOVIE, false)).shrink(source, output,
					descriptor, fixedBytes + 8, Engine.FFMPEG)).isInstanceOf(IOException.class)
					.hasMessageContaining("output retained at " + output)
					.hasMessageContaining("excess=" + (firstClipSucceeds ? 9 : 22) + " bytes")
					.hasMessageContaining("clips changed=" + (firstClipSucceeds ? 1 : 0))
					.hasMessageContaining("failed reductions="
							+ (firstClipSucceeds ? "1 (00002.m2ts)" : "2 (00001.m2ts, 00002.m2ts)"))
					.hasMessageContaining("Clip 00002.m2ts reduction failed; original M2TS/CLPI pair restored")
					.hasMessageContaining(
							"IOException: Disc-shrink conversion batch failed -> IllegalStateException: Encoder failed")
					.hasMessageContaining("restored=15 bytes, target=4 bytes, over planned budget=11 bytes");
			assertThat(converters.constructed()).hasSize(2);
			if (firstClipSucceeds) {
				assertThat(output.resolve("BDMV/STREAM/00001.m2ts")).hasContent("ok");
			} else {
				assertOriginalPair(source, output);
			}
			assertThat(output.resolve("BDMV/STREAM/00002.m2ts")).hasContent("original stream");
			assertThat(output.resolve("BDMV/CLIPINF/00002.clpi")).hasContent("original clpi");
		}
	}

	@Test
	void pidFilteringUsesSourceCeilingAndRetainsResultAboveAllocation(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		var descriptor = new DiscShrinkDescriptor();
		descriptor.setAudioLanguages(List.of());
		var metadata = metadata(source, 900_000);
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		when(prepared.cache().directory()).thenReturn(output.resolve(".brts-shrink/cache"));
		when(prepared.cache().manifest().info()).thenReturn(metadata.info());
		when(prepared.cache().timing().streams()).thenReturn(List.of(new M2tsTimingManifest.StreamTiming(0x1011,
				"video.264", StreamCodingType.H264_AVC, 0L, null, List.of(), List.of())));
		var plan = mock(M2tsShrinkPlan.class);
		when(plan.decision()).thenReturn(M2tsShrinkPlan.Decision.AUDIO_PID_REMOVAL_FITS_ESTIMATE);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, "00001")).thenReturn(metadata.inventory());
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), any(), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(any(), any(), any(), anyLong(), any())).thenReturn(plan);
		}); var writers = mockConstruction(PreservingM2tsClipWriter.class, (mock, context) -> {
			doAnswer(call -> {
				M2tsDescriptor mux = call.getArgument(0);
				assertThat(mux.getMaximumOutputBytes()).isEqualTo(15);
				assertThat(mux.getStreams()).extracting(M2tsDescriptor.StreamEntry::getPid).containsExactly(0x1011);
				Files.writeString(call.getArgument(1), "overshoot");
				Files.copy(source.resolve("BDMV/CLIPINF/00001.clpi"), call.<Path>getArgument(2));
				return null;
			}).when(mock).write(any(), any(), any());
		})) {
			assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
				throw new AssertionError("PID filtering must not encode");
			}, (root, id) -> metadata).shrink(source, output, descriptor, 20, Engine.FFMPEG))
					.isInstanceOf(IOException.class).hasMessageContaining("clips changed=1, failed reductions=0")
					.hasMessageContaining("output=9 bytes, target=7 bytes, excess=2 bytes");
			assertThat(writers.constructed()).hasSize(1);
			assertThat(output.resolve("BDMV/STREAM/00001.m2ts")).hasContent("overshoot");
		}
	}

	@Test
	void laterUndershootCompensatesForRetainedClipAboveAllocation(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Files.copy(source.resolve("BDMV/STREAM/00001.m2ts"), source.resolve("BDMV/STREAM/00002.m2ts"));
		Files.copy(source.resolve("BDMV/CLIPINF/00001.clpi"), source.resolve("BDMV/CLIPINF/00002.clpi"));
		Path output = temp.resolve("output");
		var descriptor = new DiscShrinkDescriptor();
		descriptor.setAudioLanguages(List.of());
		long fixed = 2 * Files.size(source.resolve("BDMV/CLIPINF/00001.clpi"));
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var plan = mock(M2tsShrinkPlan.class);
		when(plan.decision()).thenReturn(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		List<String> converted = new ArrayList<>();
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(eq(source), any())).thenAnswer(
					call -> metadata(source, call.getArgument(1), 900_000, ClipInfo.APPLICATION_TYPE_MOVIE, false)
							.inventory());
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), any(), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(any(), any(), any(), anyLong(), any())).thenReturn(plan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(call -> {
				M2tsConversionRequest request = call.getArgument(0);
				assertThat(request.effectiveMaximumOutputBytes()).isEqualTo(15);
				converted.add(request.clipId());
				Files.writeString(output.resolve("BDMV/STREAM/" + request.clipId() + ".m2ts"),
						request.clipId().equals("00001") ? "overshoot" : "ok");
				Files.copy(source.resolve("BDMV/CLIPINF/" + request.clipId() + ".clpi"),
						output.resolve("BDMV/CLIPINF/" + request.clipId() + ".clpi"));
				return null;
			}).when(mock).convert(any());
		})) {
			var result = new DiscShrinkOrchestrator(path -> {
				throw new AssertionError("Conversion is mocked");
			}, (root, id) -> metadata(root, id, 900_000, ClipInfo.APPLICATION_TYPE_MOVIE, false)).shrink(source, output,
					descriptor, fixed + 14, Engine.FFMPEG);
			assertThat(converted).containsExactly("00001", "00002");
			assertThat(result.withinLimit()).isTrue();
			assertThat(result.actualBytes()).isEqualTo(fixed + 11);
			assertThat(result.diagnostics()).anySatisfy(s -> assertThat(s).contains("00001.m2ts completed reduction",
					"output=9 bytes, target=7 bytes, excess=2 bytes"));
			assertThat(output.resolve("BDMV/STREAM/00001.m2ts")).hasContent("overshoot");
			assertThat(output.resolve("BDMV/STREAM/00002.m2ts")).hasContent("ok");
		}
	}

	@Test
	void validConversionLargerThanSourceRestoresOriginalPair(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		var descriptor = new DiscShrinkDescriptor();
		descriptor.setAudioLanguages(List.of());
		var counts = metadata(source, 900_000).inventory();
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var plan = mock(M2tsShrinkPlan.class);
		when(plan.decision()).thenReturn(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, "00001")).thenReturn(counts);
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), any(), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(any(), any(), any(), anyLong(), any())).thenReturn(plan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(call -> {
				Files.write(output.resolve("BDMV/STREAM/00001.m2ts"), new byte[16]);
				Files.writeString(output.resolve("BDMV/CLIPINF/00001.clpi"), "converted clpi");
				return null;
			}).when(mock).convert(any());
		})) {
			assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> metadata(root, 900_000)).shrink(source, output, descriptor, 20, Engine.FFMPEG))
					.isInstanceOf(IOException.class).hasMessageContaining("clips changed=0, failed reductions=1")
					.hasMessageContaining("larger than source");
			assertOriginalPair(source, output);
		}
	}

	@Test
	void finalOverrunDistinguishesCompletedButOversizedReduction(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		var descriptor = new DiscShrinkDescriptor();
		descriptor.setAudioLanguages(List.of());
		var counts = metadata(source, 900_000).inventory();
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var clipPlan = mock(M2tsShrinkPlan.class);
		when(clipPlan.decision()).thenReturn(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, "00001")).thenReturn(counts);
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), eq("00001"), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(eq(counts), eq("00001"), any(), anyLong(), eq(Engine.FFMPEG))).thenReturn(clipPlan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(invocation -> {
				M2tsConversionRequest request = invocation.getArgument(0);
				assertThat(request.effectiveMaximumOutputBytes()).isEqualTo(15);
				Files.writeString(output.resolve("BDMV/STREAM/00001.m2ts"), "still oversized");
				Files.copy(source.resolve("BDMV/CLIPINF/00001.clpi"), output.resolve("BDMV/CLIPINF/00001.clpi"));
				return null;
			}).when(mock).convert(any());
		})) {
			assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
				throw new AssertionError("Conversion is mocked");
			}, (root, id) -> metadata(root, 900_000)).shrink(source, output, descriptor, 20, Engine.FFMPEG))
					.isInstanceOf(IOException.class).hasMessageContaining("clips changed=1, failed reductions=0")
					.hasMessageContaining("Clip 00001.m2ts completed reduction but exceeded its planned budget")
					.hasMessageContaining("output=15 bytes, target=7 bytes, excess=8 bytes")
					.hasMessageNotContaining("pair restored");
			assertThat(output.resolve("BDMV/STREAM/00001.m2ts")).hasContent("still oversized");
		}
	}

	@Test
	void earlyRejectionIncludesDiscoveryDiagnostics(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("Unmanageable clips must not be converted");
		}, (root, id) -> {
			throw new IOException("Unreadable CLPI");
		}).shrink(source, output, new DiscShrinkDescriptor(), 20, Engine.FFMPEG)).isInstanceOf(IOException.class)
				.hasMessageContaining("unreachable before copying or reduction")
				.hasMessageContaining("Clip 00001 was kept unchanged because discovery failed: Unreadable CLPI");
		assertThat(output).isEmptyDirectory();
	}

	@ParameterizedTest
	@ValueSource(ints = { 0, 1, 2 })
	void rejectsProtectedClipsBeforeCopying(int protection, @TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		if (protection == 0) {
			writeIgsPlaylist(source, PlayItemStream.STREAM_TYPE_IN_MUX);
		} else if (protection == 1) {
			Files.writeString(source.resolve("BDMV/PLAYLIST/00010.mpls"), "unreadable playlist");
		}
		long fixedBytes = 0;
		try (var files = Files.walk(source)) {
			for (Path file : files.filter(Files::isRegularFile).toList()) {
				fixedBytes += Files.size(file);
			}
		}
		long limit = fixedBytes - 1;
		assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("Protected clips must not be converted");
		}, (root, id) -> metadata(root, id, 900_000,
				protection == 2 ? ClipInfo.APPLICATION_TYPE_MOVIE + 1 : ClipInfo.APPLICATION_TYPE_MOVIE, false))
				.shrink(source, output, new DiscShrinkDescriptor(), limit, Engine.FFMPEG))
				.isInstanceOf(IOException.class).hasMessageContaining("planned fixed=" + fixedBytes + " bytes")
				.hasMessageContaining("excess=1 bytes")
				.hasMessageContaining(protection == 0 ? "embedded IGS"
						: protection == 1 ? "Playlist 00010 could not be read" : "non-movie CLPI application type")
				.hasMessageContaining("Clip 00001.m2ts (15 bytes)");
		assertThat(output).isEmptyDirectory();
	}

	@Test
	void finalOverrunNamesReductionFailureWithoutExceptionMessage(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		Path output = temp.resolve("output");
		var descriptor = new DiscShrinkDescriptor();
		descriptor.setAudioLanguages(List.of());
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, "00001")).thenThrow(new IllegalStateException());
		})) {
			assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> metadata(root, 900_000)).shrink(source, output, descriptor, 20, Engine.FFMPEG))
					.isInstanceOf(IOException.class).hasMessageContaining("failed reductions=1 (00001.m2ts)")
					.hasMessageContaining("pair restored: IllegalStateException;").hasMessageNotContaining("null");
			assertOriginalPair(source, output);
		}
	}

	@ParameterizedTest
	@ValueSource(ints = { 2, 3 })
	void externalIgsAllowsMainClipReductionAndSurvivesPlaylistRewrite(int streamType, @TempDir Path temp)
			throws Exception {
		Path source = sourcePair(temp);
		writeIgsPlaylist(source, streamType);
		Path output = temp.resolve("output");
		var descriptor = new DiscShrinkDescriptor();
		descriptor.setAudioLanguages(List.of());
		var counts = metadata(source, 900_000).inventory();
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var clipPlan = mock(M2tsShrinkPlan.class);
		when(clipPlan.decision()).thenReturn(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, "00001")).thenReturn(counts);
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), eq("00001"), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(eq(counts), eq("00001"), any(), anyLong(), eq(Engine.FFMPEG))).thenReturn(clipPlan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(invocation -> {
				Files.writeString(output.resolve("BDMV/STREAM/00001.m2ts"), "reduced");
				Files.writeString(output.resolve("BDMV/CLIPINF/00001.clpi"), "new clpi");
				return null;
			}).when(mock).convert(any());
		})) {
			var result = new DiscShrinkOrchestrator(path -> {
				throw new AssertionError("Conversion is mocked");
			}, (root, id) -> metadata(root, 900_000)).shrink(source, output, descriptor, 10_000, Engine.FFMPEG);

			assertThat(converters.constructed()).hasSize(1);
			assertThat(caches.constructed()).hasSize(1);
			assertThat(planners.constructed()).hasSize(1);
			verify(resolvers.constructed().get(0)).resolve(source, "00001");
			assertThat(output.resolve("BDMV/STREAM/00001.m2ts")).hasContent("reduced");
			assertThat(result.diagnostics()).noneMatch(s -> s.contains("Clip 00001"));
			assertThat(result.diagnostics()).anyMatch(s -> s.contains("Clip 00077") && s.contains("embedded IGS"));
		}
		for (String relative : List.of("BDMV/STREAM/00077.m2ts", "BDMV/CLIPINF/00077.clpi")) {
			assertThat(Files.readAllBytes(output.resolve(relative)))
					.isEqualTo(Files.readAllBytes(source.resolve(relative)));
		}
		var playlist = new MoviePlaylistParser().parse(output.resolve("BDMV/PLAYLIST/00010.mpls"));
		assertThat(playlist.getPlayItems().get(0).getStreams()).extracting(PlayItemStream::getPid)
				.containsExactly(0x1011, 0x1400);
		var igs = playlist.getPlayItems().get(0).getStreams().get(1);
		assertThat(igs.getStreamType()).isEqualTo(streamType);
		assertThat(igs.getSubpathId()).isZero();
		assertThat(igs.getSubclipId()).isZero();
		assertThat(playlist.getSubPaths().get(0).getSubPathType()).isEqualTo(3);
		assertThat(playlist.getSubPaths().get(0).getSubPlayItems().get(0).getClipName()).isEqualTo("00077");
	}

	@ParameterizedTest
	@ValueSource(ints = { 0, 1 })
	void inMuxIgsKeepsMainClipUnchanged(int streamType, @TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		writeIgsPlaylist(source, streamType);
		Path output = temp.resolve("output");
		var descriptor = new DiscShrinkDescriptor();
		descriptor.setAudioLanguages(List.of());
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class)) {
			var result = new DiscShrinkOrchestrator(path -> {
				throw new AssertionError("Embedded IGS must not be converted");
			}, (root, id) -> metadata(root, 900_000)).shrink(source, output, descriptor, 10_000, Engine.FFMPEG);

			assertOriginalPair(source, output);
			assertThat(resolvers.constructed()).isEmpty();
			assertThat(result.diagnostics()).anyMatch(s -> s.contains("Clip 00001") && s.contains("embedded IGS"));
		}
	}

	@Test
	void physicalIgsKeepsMainClipUnchangedDespiteExternalPlaylistIgs(@TempDir Path temp) throws Exception {
		Path source = sourcePair(temp);
		writeIgsPlaylist(source, PlayItemStream.STREAM_TYPE_OUT_OF_MUX);
		Path output = temp.resolve("output");
		var descriptor = new DiscShrinkDescriptor();
		descriptor.setAudioLanguages(List.of());
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class)) {
			var result = new DiscShrinkOrchestrator(path -> {
				throw new AssertionError("Physical IGS must not be converted");
			}, (root, id) -> {
				var discovered = metadata(root, 900_000);
				var tracks = new ArrayList<>(discovered.inventory().tracks());
				tracks.add(
						new M2tsShrinkInventory.Track(0x1400, StreamCodingType.INTERACTIVE_GRAPHICS, "fra", null, 0));
				return new M2tsShrinkInputResolver.Metadata(
						new M2tsShrinkInventory(discovered.inventory().m2tsPath(), discovered.inventory().clpiPath(),
								discovered.inventory().sourceBytes(), 900_000, tracks),
						discovered.info(), discovered.applicationType(), discovered.atcDelta());
			}).shrink(source, output, descriptor, 10_000, Engine.FFMPEG);

			assertOriginalPair(source, output);
			assertThat(resolvers.constructed()).isEmpty();
			assertThat(result.diagnostics()).anyMatch(s -> s.contains("Clip 00001") && s.contains("embedded IGS"));
		}
	}

	private static DiscShrinkDescriptor audioRule(String mode) {
		var descriptor = new DiscShrinkDescriptor();
		var rule = new DiscShrinkDescriptor.AudioDowngradeRule();
		rule.setTarget(switch (mode) {
		case "DTS", "TRUEHD_AC3_CORE" -> "CORE";
		case "AC3_640_KBPS_5_1" -> "AC3_5_1";
		case "AC3_192_KBPS_STEREO" -> "AC3_STEREO";
		default -> throw new IllegalArgumentException("Unexpected test operation: " + mode);
		});
		descriptor.setAudioDowngradeRules(List.of(rule));
		return descriptor;
	}

	private static M2tsShrinkInputResolver.Metadata audioMetadata(Path root, String id) throws IOException {
		return audioMetadata(root, id, StreamCodingType.DTS_HD_MASTER_AUDIO);
	}

	private static M2tsShrinkInputResolver.Metadata audioMetadata(Path root, String id, StreamCodingType type)
			throws IOException {
		var base = metadata(root, id, 900_000, ClipInfo.APPLICATION_TYPE_MOVIE, false);
		var tracks = List.of(new M2tsShrinkInventory.Track(0x1011, StreamCodingType.H264_AVC, null, null, 0),
				new M2tsShrinkInventory.Track(0x1100, type, "eng", 2000, 0, 6, 48000));
		base.info().getStreams().get(1).setCodingType(type);
		return new M2tsShrinkInputResolver.Metadata(
				new M2tsShrinkInventory(base.inventory().m2tsPath(), base.inventory().clpiPath(),
						base.inventory().sourceBytes(), base.inventory().duration90k(), tracks),
				base.info(), base.applicationType(), base.atcDelta());
	}

	private static void writeAudioClpi(Path path, StreamCodingType type, int layout, int sample) throws IOException {
		var clip = new ClipInfo();
		var audio = new ClipStream();
		audio.setPid(0x1100);
		audio.setCodingType(type);
		audio.setAudioChannelLayout(layout);
		audio.setSampleRate(sample);
		audio.setLanguage("eng");
		clip.setStreams(List.of(audio));
		try (var out = Files.newOutputStream(path)) {
			new ClipInfoWriter().write(clip, out);
		}
	}

	private static void writeAudioPlaylist(Path path, StreamCodingType type, int layout, int sample)
			throws IOException {
		writeAudioPlaylist(path, type, layout, sample, "00001");
	}

	private static void writeAudioPlaylist(Path path, StreamCodingType type, int layout, int sample, String... ids)
			throws IOException {
		var audio = new PlayItemStream();
		audio.setPid(0x1100);
		audio.setStreamType(PlayItemStream.STREAM_TYPE_IN_MUX);
		audio.setCodingType(type);
		audio.setAudioChannelLayout(layout);
		audio.setSampleRate(sample);
		audio.setLanguage("eng");
		List<PlayItem> items = new ArrayList<>();
		for (String id : ids) {
			var item = new PlayItem();
			item.setClipName(id);
			item.setOutTimeTicks(450_000);
			item.setStreams(List.of(audio));
			items.add(item);
		}
		var playlist = new MoviePlaylist();
		playlist.setPlayItems(items);
		new MoviePlaylistWriter().write(playlist, path);
	}

	private static void writeIgsPlaylist(Path source, int streamType) throws IOException {
		Files.writeString(source.resolve("BDMV/STREAM/00077.m2ts"), "external menu");
		Files.writeString(source.resolve("BDMV/CLIPINF/00077.clpi"), "external menu clpi");
		var video = new PlayItemStream();
		video.setPid(0x1011);
		video.setCodingType(StreamCodingType.H264_AVC);
		var audio = new PlayItemStream();
		audio.setPid(0x1100);
		audio.setCodingType(StreamCodingType.DOLBY_AC3);
		audio.setLanguage("eng");
		var igs = new PlayItemStream();
		igs.setPid(0x1400);
		igs.setCodingType(StreamCodingType.INTERACTIVE_GRAPHICS);
		igs.setStreamType(streamType);
		igs.setLanguage("fra");
		var item = new PlayItem();
		item.setClipName("00001");
		item.setOutTimeTicks(450_000);
		item.setStreams(List.of(video, audio, igs));
		var subItem = new SubPath.SubPlayItem();
		subItem.setClipName("00077");
		subItem.setConnectionCondition(1);
		subItem.setOutTimeTicks(1_875);
		var subPath = new SubPath();
		subPath.setSubPathType(3);
		subPath.setSubPlayItems(List.of(subItem));
		var playlist = new MoviePlaylist();
		playlist.setPlayItems(List.of(item));
		playlist.setSubPaths(List.of(subPath));
		new MoviePlaylistWriter().write(playlist, source.resolve("BDMV/PLAYLIST/00010.mpls"));
	}

	private static Path sourcePair(Path temp) throws IOException {
		Path source = temp.resolve("source");
		Files.createDirectories(source.resolve("BDMV/STREAM"));
		Files.createDirectories(source.resolve("BDMV/CLIPINF"));
		Files.createDirectories(source.resolve("BDMV/PLAYLIST"));
		Files.writeString(source.resolve("BDMV/STREAM/00001.m2ts"), "original stream");
		Files.writeString(source.resolve("BDMV/CLIPINF/00001.clpi"), "original clpi");
		return source;
	}

	private static void assertOriginalPair(Path source, Path output) throws IOException {
		for (String relative : List.of("BDMV/STREAM/00001.m2ts", "BDMV/CLIPINF/00001.clpi")) {
			assertThat(Files.readAllBytes(output.resolve(relative)))
					.isEqualTo(Files.readAllBytes(source.resolve(relative)));
		}
	}

	private static M2tsShrinkInputResolver.Metadata metadata(Path root, long duration) throws IOException {
		return metadata(root, "00001", duration, ClipInfo.APPLICATION_TYPE_MOVIE, false);
	}

	private static M2tsShrinkInputResolver.Metadata metadata(Path root, String id, long duration, int applicationType,
			boolean atcDelta) throws IOException {
		Path m2ts = root.resolve("BDMV/STREAM/" + id + ".m2ts");
		M2tsStreamInfo video = new M2tsStreamInfo();
		video.setPid(0x1011);
		video.setCodingType(StreamCodingType.H264_AVC);
		M2tsStreamInfo audio = new M2tsStreamInfo();
		audio.setPid(0x1100);
		audio.setCodingType(StreamCodingType.DOLBY_AC3);
		M2tsInfo info = new M2tsInfo();
		info.setStreams(List.of(video, audio));
		return new M2tsShrinkInputResolver.Metadata(
				new M2tsShrinkInventory(m2ts, root.resolve("BDMV/CLIPINF/" + id + ".clpi"), Files.size(m2ts), duration,
						List.of(new M2tsShrinkInventory.Track(0x1011, StreamCodingType.H264_AVC, null, null, 0),
								new M2tsShrinkInventory.Track(0x1100, StreamCodingType.DOLBY_AC3, "eng", null, 0))),
				info, applicationType, atcDelta);
	}

	@Test
	void rejectsNonEmptyOutputBeforeCopy(@TempDir Path temp) throws Exception {
		Files.createDirectories(temp.resolve("source/BDMV/STREAM"));
		Files.createDirectories(temp.resolve("source/BDMV/PLAYLIST"));
		Files.createDirectories(temp.resolve("existing"));
		Files.writeString(temp.resolve("existing/keep.txt"), "existing");

		assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
		}).shrink(temp.resolve("source"), temp.resolve("existing"), new DiscShrinkDescriptor(), 100, Engine.FFMPEG))
				.isInstanceOf(IOException.class).hasMessageContaining("empty directory");
		assertThat(temp.resolve("existing/keep.txt")).hasContent("existing");
	}

}
