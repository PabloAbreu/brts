/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-high-level/src/test/java/org/brts/highlevel/shrink/DiscShrinkAtcIntegrationTest.java' is part of BRTS.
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
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.brts.common.m2ts.model.M2tsInfo;
import org.brts.common.m2ts.model.M2tsStreamInfo;
import org.brts.common.model.StreamCodingType;
import org.brts.common.model.Timestamp;
import org.brts.common.test.sampledata.RequiresSamples;
import org.brts.common.test.sampledata.Samples;
import org.brts.lowlevel.model.clpi.ClipInfo;
import org.brts.lowlevel.model.clpi.ClipInfo.AtcDelta;
import org.brts.lowlevel.model.clpi.ClipInfo.AtcSequence;
import org.brts.lowlevel.model.clpi.ClipInfo.StcSequence;
import org.brts.lowlevel.model.clpi.ClipStream;
import org.brts.lowlevel.model.clpi.EpMap;
import org.brts.lowlevel.model.mpls.MoviePlaylist;
import org.brts.lowlevel.model.mpls.PlayItem;
import org.brts.lowlevel.model.mpls.PlayItemStream;
import org.brts.lowlevel.model.mpls.SubPath;
import org.brts.lowlevel.parser.ClipInfoParser;
import org.brts.lowlevel.parser.MoviePlaylistParser;
import org.brts.lowlevel.shrink.BatchWholeM2tsConverter;
import org.brts.lowlevel.shrink.M2tsShrinkCache;
import org.brts.lowlevel.shrink.M2tsShrinkInputResolver;
import org.brts.lowlevel.shrink.M2tsShrinkInventory;
import org.brts.lowlevel.shrink.M2tsShrinkPlan;
import org.brts.lowlevel.shrink.M2tsShrinkPlanner;
import org.brts.lowlevel.shrink.MplsShrinkFilter;
import org.brts.lowlevel.utils.video.VideoConversionParams.Engine;
import org.brts.lowlevel.writer.ClipInfoWriter;
import org.brts.lowlevel.writer.MoviePlaylistWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DiscShrinkAtcIntegrationTest {
	@Test
	void filtersOriginalPlaylistsAndBackupsAndDropsDvFromUnchangedItems(@TempDir Path temp) throws Exception {
		Path source = fixture(temp);
		Path output = temp.resolve("output");
		byte[] original = Files.readAllBytes(source.resolve("BDMV/PLAYLIST/00010.mpls"));
		byte[] unrelated = Files.readAllBytes(source.resolve("BDMV/PLAYLIST/00011.mpls"));
		byte[] expected = MplsShrinkFilter.filter(original, Map.of("00001", Set.of(0x1011)), true);
		var result = runConversion(source, output, null, false);
		assertThat(result.withinLimit()).isTrue();
		assertThat(result.diagnostics()).anyMatch(s -> s.contains("2 ATC-delta record(s) retained unchanged")
				&& s.contains("clock continuity is unverified"));
		assertThat(Files.readAllBytes(output.resolve("BDMV/PLAYLIST/00010.mpls"))).isEqualTo(expected);
		assertThat(Files.readAllBytes(output.resolve("BDMV/BACKUP/PLAYLIST/00010.mpls"))).isEqualTo(expected);
		assertThat(Files.readAllBytes(output.resolve("BDMV/PLAYLIST/00011.mpls"))).isEqualTo(unrelated);
		assertThat(Files.readAllBytes(output.resolve("BDMV/BACKUP/PLAYLIST/00011.mpls"))).isEqualTo(unrelated);
		for (String relative : List.of("BDMV/CLIPINF/00001.clpi", "BDMV/BACKUP/CLIPINF/00001.clpi")) {
			ClipInfo shrunk = new ClipInfoParser().parse(output.resolve(relative));
			assertThat(shrunk.isAtcDelta()).as(relative).isTrue();
			assertThat(shrunk.getAtcDeltas()).as(relative).extracting(AtcDelta::getDelta).containsExactly(0x8000_0001L,
					0xffff_ffffL);
			assertThat(shrunk.getAtcDeltas()).as(relative).extracting(AtcDelta::getFileId).containsExactly("01234",
					"ABCDE");
			assertThat(shrunk.getAtcDeltas()).as(relative).extracting(AtcDelta::getFileCode).containsExactly("M2TS",
					"CLPI");
		}
		assertThat(output.resolve("BDMV/STREAM/00001.m2ts")).hasContent("reduced");
		assertThat(output.resolve("BDMV/STREAM/00002.m2ts")).hasContent("original stream 2");
		var playlist = new MoviePlaylistParser().parse(output.resolve("BDMV/PLAYLIST/00010.mpls"));
		assertThat(playlist.getSubPaths()).isEmpty();
		assertThat(playlist.getPlayItems().get(0).getStreams()).extracting(PlayItemStream::getPid)
				.containsExactly(0x1011);
		assertThat(playlist.getPlayItems().get(1).getStreams()).extracting(PlayItemStream::getPid)
				.containsExactly(0x1011, 0x1100);
		assertThat(result.actualBytes()).isEqualTo(treeBytes(output));
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void restoresEverythingOnFilterOrPartialWriteFailure(boolean filterFailure, @TempDir Path temp) throws Exception {
		Path source = fixture(temp);
		Path output = temp.resolve("output");
		var result = runConversion(source, output, filterFailure ? null : new AtomicInteger(), filterFailure);
		for (String relative : List.of("BDMV/STREAM/00001.m2ts", "BDMV/CLIPINF/00001.clpi",
				"BDMV/BACKUP/CLIPINF/00001.clpi", "BDMV/PLAYLIST/00010.mpls", "BDMV/BACKUP/PLAYLIST/00010.mpls",
				"BDMV/PLAYLIST/00011.mpls")) {
			assertThat(Files.readAllBytes(output.resolve(relative))).as(relative)
					.isEqualTo(Files.readAllBytes(source.resolve(relative)));
		}
		assertThat(result.diagnostics()).anyMatch(s -> s.contains("metadata update failed")
				&& s.contains("all changed M2TS/CLPI pairs") && s.contains("injected"));
		assertThat(result.actualBytes()).isEqualTo(treeBytes(source)).isEqualTo(treeBytes(output));
	}

	@Test
	void unsafeBackupPlaylistBlocksReferencedClipBeforeBudgeting(@TempDir Path temp) throws Exception {
		Path source = fixture(temp);
		Path backup = source.resolve("BDMV/BACKUP/PLAYLIST/00010.mpls");
		byte[] data = Files.readAllBytes(backup);
		// Add a mark targeting the audio PID that the hypothetical preflight removes.
		int mark = ByteBuffer.wrap(data).getInt(12);
		byte[] modified = new byte[data.length + 14];
		System.arraycopy(data, 0, modified, 0, data.length);
		ByteBuffer b = ByteBuffer.wrap(modified);
		b.putInt(mark, 16).putShort(mark + 4, (short) 1);
		b.put(mark + 7, (byte) 1).putShort(mark + 8, (short) 0).putShort(mark + 14, (short) 0x1100);
		Files.write(backup, modified);
		Path output = temp.resolve("output");
		long bytes = treeBytes(source);
		assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("Unsafe clips must not be reduced");
		}, DiscShrinkAtcIntegrationTest::metadata).shrink(source, output, descriptor(), bytes - 1, Engine.FFMPEG))
				.isInstanceOf(IOException.class).hasMessageContaining("unreachable before copying")
				.hasMessageContaining("BACKUP/PLAYLIST/00010.mpls binary preflight failed")
				.hasMessageContaining("mark references removed PID");
		assertThat(output).isEmptyDirectory();
	}

	@Test
	void invalidAtcTopologyIsFixedBeforeBudgeting(@TempDir Path temp) throws Exception {
		Path source = fixture(temp);
		writeAtc(source.resolve("BDMV/CLIPINF/00001.clpi"), 0x1001);
		Path output = temp.resolve("output");
		assertThatThrownBy(() -> new DiscShrinkOrchestrator(path -> {
			throw new AssertionError("Invalid ATC topology must not be reduced");
		}, DiscShrinkAtcIntegrationTest::metadata).shrink(source, output, descriptor(), treeBytes(source) - 1,
				Engine.FFMPEG)).isInstanceOf(IOException.class).hasMessageContaining("unreachable before copying")
				.hasMessageContaining("ATC-delta preservation unsupported").hasMessageContaining("PCR PID");
		assertThat(output).isEmptyDirectory();
	}

	@Test
	void reportsRestoredSizeWhenMetadataFailureExceedsBudget(@TempDir Path temp) throws Exception {
		Path source = fixture(temp);
		Path output = temp.resolve("output");
		long originalSize = treeBytes(source);
		assertThatThrownBy(() -> runConversion(source, output, new AtomicInteger(), false, originalSize - 1))
				.isInstanceOf(IOException.class).hasMessageContaining("actual=" + originalSize)
				.hasMessageContaining("excess=1 bytes").hasMessageContaining("metadata update failed")
				.hasMessageContaining("clips changed=0");
		assertThat(treeBytes(output)).isEqualTo(originalSize);
	}

	@Test
	void restoresSuccessfulAndFailedClipsWhenLaterMetadataPublicationFails(@TempDir Path temp) throws Exception {
		Path source = fixture(temp);
		Files.writeString(source.resolve("BDMV/STREAM/00003.m2ts"), "third original");
		Files.writeString(source.resolve("BDMV/CLIPINF/00003.clpi"), "third clpi");
		Path output = temp.resolve("output");
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var plan = mock(M2tsShrinkPlan.class);
		when(plan.decision()).thenReturn(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(eq(source), any()))
					.thenAnswer(i -> eligibleMetadata(source, i.getArgument(1)).inventory());
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), any(), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(any(), any(), any(), anyLong(), eq(Engine.FFMPEG))).thenReturn(plan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(i -> {
				if (context.getCount() == 1) {
					Files.writeString(output.resolve("BDMV/STREAM/00001.m2ts"), "reduced");
					Files.writeString(output.resolve("BDMV/CLIPINF/00001.clpi"), "generated clpi");
					return null;
				}
				Files.writeString(output.resolve("BDMV/STREAM/00003.m2ts"), "partial");
				throw new IOException("injected conversion failure");
			}).when(mock).convert(any());
		})) {
			var result = new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> id.equals("00003") ? eligibleMetadata(root, id) : metadata(root, id), (path, bytes) -> {
				Files.write(path, bytes);
				throw new IOException("injected publication failure");
			}).shrink(source, output, descriptor(), 100_000, Engine.FFMPEG);
			assertThat(converters.constructed()).hasSize(2);
			assertThat(result.diagnostics()).anyMatch(s -> s.contains("00003.m2ts reduction failed"))
					.anyMatch(s -> s.contains("metadata update failed"));
			assertThat(result.actualBytes()).isEqualTo(treeBytes(source)).isEqualTo(treeBytes(output));
			for (String relative : List.of("BDMV/STREAM/00001.m2ts", "BDMV/CLIPINF/00001.clpi",
					"BDMV/STREAM/00003.m2ts", "BDMV/CLIPINF/00003.clpi", "BDMV/PLAYLIST/00010.mpls",
					"BDMV/BACKUP/PLAYLIST/00010.mpls", "BDMV/BACKUP/CLIPINF/00001.clpi")) {
				assertThat(Files.readAllBytes(output.resolve(relative))).as(relative)
						.isEqualTo(Files.readAllBytes(source.resolve(relative)));
			}
		}
	}

	@Test
	@RequiresSamples({ "AV3/BDMV/PLAYLIST/00800.mpls", "AV3/BDMV/PLAYLIST/01661.mpls" })
	void filtersAvatarSamplePlaylistsThroughOrchestrator(@TempDir Path temp) throws Exception {
		Path samplePlaylistDir = Samples.sample("AV3/BDMV/PLAYLIST");
		Path source = temp.resolve("source");
		for (String dir : List.of("BDMV/STREAM", "BDMV/CLIPINF", "BDMV/PLAYLIST", "BDMV/BACKUP/PLAYLIST"))
			Files.createDirectories(source.resolve(dir));
		Set<String> ids = new HashSet<>();
		for (String name : List.of("00800", "01661")) {
			Path playlist = source.resolve("BDMV/PLAYLIST/" + name + ".mpls");
			Files.copy(samplePlaylistDir.resolve(name + ".mpls"), playlist);
			Files.copy(playlist, source.resolve("BDMV/BACKUP/PLAYLIST/" + name + ".mpls"));
			for (var item : new MoviePlaylistParser().parse(playlist).getPlayItems())
				ids.add(item.getClipName());
		}
		String selected = "00294";
		assertThat(ids).contains(selected);
		for (String id : ids) {
			Files.writeString(source.resolve("BDMV/STREAM/" + id + ".m2ts"), "original");
			Files.writeString(source.resolve("BDMV/CLIPINF/" + id + ".clpi"), "original clpi");
		}
		Path output = temp.resolve("output");
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var plan = mock(M2tsShrinkPlan.class);
		when(plan.decision()).thenReturn(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		try (var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(source, selected)).thenAnswer(i -> eligibleMetadata(source, selected).inventory());
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), eq(selected), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(any(), eq(selected), any(), anyLong(), eq(Engine.FFMPEG))).thenReturn(plan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(i -> {
				Files.writeString(output.resolve("BDMV/STREAM/" + selected + ".m2ts"), "reduced");
				Files.writeString(output.resolve("BDMV/CLIPINF/" + selected + ".clpi"), "new clpi");
				return null;
			}).when(mock).convert(any());
		})) {
			var result = new DiscShrinkOrchestrator(path -> {
			}, (root, id) -> id.equals(selected) ? eligibleMetadata(root, id) : metadata(root, id)).shrink(source,
					output, descriptor(), 1_000_000, Engine.FFMPEG);
			assertThat(result.withinLimit()).isTrue();
			assertThat(converters.constructed()).hasSize(1);
			for (String name : List.of("00800", "01661")) {
				byte[] original = Files.readAllBytes(source.resolve("BDMV/PLAYLIST/" + name + ".mpls"));
				byte[] expected = MplsShrinkFilter.filter(original, Map.of(selected, Set.of(0x1011)), true);
				assertThat(Files.readAllBytes(output.resolve("BDMV/PLAYLIST/" + name + ".mpls"))).isEqualTo(expected);
				assertThat(Files.readAllBytes(output.resolve("BDMV/BACKUP/PLAYLIST/" + name + ".mpls")))
						.isEqualTo(expected);
			}
		}
	}

	private static M2tsShrinkInputResolver.Metadata eligibleMetadata(Path root, String id) throws IOException {
		var original = metadata(root, id);
		var inventory = original.inventory();
		return new M2tsShrinkInputResolver.Metadata(new M2tsShrinkInventory(inventory.m2tsPath(), inventory.clpiPath(),
				inventory.sourceBytes(), 900_000, inventory.tracks()), original.info(), ClipInfo.APPLICATION_TYPE_MOVIE,
				false);
	}

	private static DiscShrinkOrchestrator.Result runConversion(Path source, Path output, AtomicInteger writes,
			boolean filterFailure) throws Exception {
		return runConversion(source, output, writes, filterFailure, 100_000);
	}

	private static DiscShrinkOrchestrator.Result runConversion(Path source, Path output, AtomicInteger writes,
			boolean filterFailure, long target) throws Exception {
		var prepared = mock(M2tsShrinkCache.Prepared.class, RETURNS_DEEP_STUBS);
		var plan = mock(M2tsShrinkPlan.class);
		when(plan.decision()).thenReturn(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		AtomicBoolean converted = new AtomicBoolean();
		try (var filter = mockStatic(MplsShrinkFilter.class, invocation -> {
			if (filterFailure && converted.get())
				throw new IllegalArgumentException("injected filter failure");
			return invocation.callRealMethod();
		}); var resolvers = mockConstruction(M2tsShrinkInputResolver.class, (mock, context) -> {
			when(mock.resolve(eq(source), eq("00001"))).thenAnswer(i -> metadata(source, "00001").inventory());
		}); var caches = mockConstruction(M2tsShrinkCache.class, (mock, context) -> {
			when(mock.prepare(eq(source), eq("00001"), any(), eq(output), any())).thenReturn(prepared);
		}); var planners = mockConstruction(M2tsShrinkPlanner.class, (mock, context) -> {
			when(mock.plan(any(), eq("00001"), any(), anyLong(), eq(Engine.FFMPEG))).thenReturn(plan);
		}); var converters = mockConstruction(BatchWholeM2tsConverter.class, (mock, context) -> {
			doAnswer(i -> {
				Files.writeString(output.resolve("BDMV/STREAM/00001.m2ts"), "reduced");
				Files.copy(source.resolve("BDMV/CLIPINF/00001.clpi"), output.resolve("BDMV/CLIPINF/00001.clpi"));
				converted.set(true);
				return null;
			}).when(mock).convert(any());
		})) {
			DiscShrinkOrchestrator.MetadataPublisher publisher = (path, bytes) -> {
				Files.write(path, bytes);
				if (writes != null && writes.incrementAndGet() == 2)
					throw new IOException("injected write failure");
			};
			var result = new DiscShrinkOrchestrator(path -> {
				throw new AssertionError("Conversion is mocked");
			}, DiscShrinkAtcIntegrationTest::metadata, publisher).shrink(source, output, descriptor(), target,
					Engine.FFMPEG);
			assertThat(converters.constructed()).hasSize(1);
			return result;
		}
	}

	private static DiscShrinkDescriptor descriptor() {
		var descriptor = new DiscShrinkDescriptor();
		descriptor.setAudioLanguages(List.of());
		return descriptor;
	}

	private static Path fixture(Path temp) throws Exception {
		Path source = temp.resolve("source");
		for (String dir : List.of("BDMV/STREAM", "BDMV/CLIPINF", "BDMV/PLAYLIST", "BDMV/BACKUP/CLIPINF",
				"BDMV/BACKUP/PLAYLIST"))
			Files.createDirectories(source.resolve(dir));
		Files.writeString(source.resolve("BDMV/STREAM/00001.m2ts"), "original stream 1");
		Files.writeString(source.resolve("BDMV/STREAM/00002.m2ts"), "original stream 2");
		writeAtc(source.resolve("BDMV/CLIPINF/00001.clpi"), 0x1011);
		Files.writeString(source.resolve("BDMV/CLIPINF/00002.clpi"), "unchanged clpi");
		Files.writeString(source.resolve("BDMV/BACKUP/CLIPINF/00001.clpi"), "original distinct backup");
		writePlaylist(source.resolve("BDMV/PLAYLIST/00010.mpls"), true);
		writePlaylist(source.resolve("BDMV/PLAYLIST/00011.mpls"), false);
		for (String id : List.of("00010", "00011"))
			Files.copy(source.resolve("BDMV/PLAYLIST/" + id + ".mpls"),
					source.resolve("BDMV/BACKUP/PLAYLIST/" + id + ".mpls"));
		return source;
	}

	private static void writePlaylist(Path path, boolean dv) throws Exception {
		var playlist = new MoviePlaylist();
		List<PlayItem> items = new ArrayList<>();
		for (String id : dv ? List.of("00001", "00002") : List.of("00002")) {
			var item = new PlayItem();
			item.setClipName(id);
			item.setOutTimeTicks(10000);
			var video = stream(0x1011, StreamCodingType.H265_HEVC, 1);
			var audio = stream(0x1100, StreamCodingType.DOLBY_AC3, 1);
			item.setStreams(
					dv ? List.of(video, audio, stream(0x1015, StreamCodingType.H265_HEVC, 4)) : List.of(video, audio));
			items.add(item);
		}
		playlist.setPlayItems(items);
		if (dv) {
			var subitem = new SubPath.SubPlayItem();
			subitem.setClipName("00001");
			var subpath = new SubPath();
			subpath.setSubPathType(10);
			subpath.setSubPlayItems(List.of(subitem));
			playlist.setSubPaths(List.of(subpath));
		}
		new MoviePlaylistWriter().write(playlist, path);
		byte[] bytes = Files.readAllBytes(path);
		ByteBuffer b = ByteBuffer.wrap(bytes);
		int item = b.getInt(8) + 10;
		for (int i = 0; i < items.size(); i++) {
			bytes[item + 2 + 11] = (byte) (7 + i); // Preserve non-default RefToSTCID.
			if (dv) {
				int stn = item + 34;
				bytes[stn + 4] = 1; // Writer groups the type-4 entry as video; encode it as DV instead.
				bytes[stn + 11] = 1;
			}
			item += 2 + Short.toUnsignedInt(b.getShort(item));
		}
		Files.write(path, bytes);
	}

	private static PlayItemStream stream(int pid, StreamCodingType type, int origin) {
		var stream = new PlayItemStream();
		stream.setPid(pid);
		stream.setCodingType(type);
		stream.setStreamType(origin);
		stream.setLanguage("eng");
		return stream;
	}

	private static M2tsShrinkInputResolver.Metadata metadata(Path root, String id) throws IOException {
		List<M2tsShrinkInventory.Track> tracks = List.of(
				new M2tsShrinkInventory.Track(0x1011, StreamCodingType.H265_HEVC, null, null, 0),
				new M2tsShrinkInventory.Track(0x1015, StreamCodingType.H265_HEVC, null, null, 0),
				new M2tsShrinkInventory.Track(0x1100, StreamCodingType.DOLBY_AC3, "eng", null, 0));
		List<M2tsStreamInfo> streams = new ArrayList<>();
		for (var track : tracks) {
			var stream = new M2tsStreamInfo();
			stream.setPid(track.pid());
			stream.setCodingType(track.codingType());
			streams.add(stream);
		}
		var info = new M2tsInfo();
		info.setPcrPid(0x1011);
		info.setStreams(streams);
		Path media = root.resolve("BDMV/STREAM/" + id + ".m2ts");
		return new M2tsShrinkInputResolver.Metadata(
				new M2tsShrinkInventory(media, root.resolve("BDMV/CLIPINF/" + id + ".clpi"), Files.size(media),
						id.equals("00001") ? 900_000 : 0, tracks),
				info, ClipInfo.APPLICATION_TYPE_MOVIE, id.equals("00001"));
	}

	private static void writeAtc(Path path, int pcr) throws IOException {
		var stc = new StcSequence();
		stc.setPcrPid(pcr);
		stc.setPresentationStartTime45kHz(4096);
		stc.setPresentationEndTime45kHz(8192);
		var atc = new AtcSequence();
		atc.setStcSequences(List.of(stc));
		var clip = new ClipInfo();
		clip.setAtcDelta(true);
		clip.setAtcDeltas(List.of(delta(0x8000_0001L, "01234", "M2TS"), delta(0xffff_ffffL, "ABCDE", "CLPI")));
		clip.setAtcSequences(List.of(atc));
		clip.setTsRecordingStartPts(Timestamp.ofTicks(8192));
		clip.setTsRecordingEndPts(Timestamp.ofTicks(16384));
		clip.setDuration(Timestamp.ofTicks(8192));
		var video = new ClipStream();
		video.setPid(0x1011);
		video.setCodingType(StreamCodingType.H265_HEVC);
		video.setVideoFormat(6);
		video.setFrameRate(3);
		video.setAspectRatio(3);
		clip.setStreams(List.of(video));
		var entry = new EpMap.EpMapEntry();
		entry.setSpn(4);
		entry.setPtsTicks(8192);
		var epStream = new EpMap.EpMapStream();
		epStream.setPid(0x1011);
		epStream.setEntries(List.of(entry));
		var map = new EpMap();
		map.setStreams(List.of(epStream));
		clip.setEpMap(map);
		try (var out = Files.newOutputStream(path)) {
			new ClipInfoWriter().write(clip, out);
		}
	}

	private static AtcDelta delta(long value, String fileId, String fileCode) {
		var delta = new AtcDelta();
		delta.setDelta(value);
		delta.setFileId(fileId);
		delta.setFileCode(fileCode);
		return delta;
	}

	private static long treeBytes(Path root) throws IOException {
		try (var files = Files.walk(root)) {
			long size = 0;
			for (Path file : files.filter(Files::isRegularFile).toList())
				size += Files.size(file);
			return size;
		}
	}
}
