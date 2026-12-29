/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/test/java/org/brts/lowlevel/m2ts/PreservingM2tsClipWriterTest.java' is part of BRTS.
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

package org.brts.lowlevel.m2ts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.brts.common.json.JsonMapperFactory;
import org.brts.common.m2ts.ExtractionCache;
import org.brts.common.m2ts.BlurayLpcmInspector;
import org.brts.common.m2ts.M2tsTiming;
import org.brts.common.m2ts.SourceFingerprint;
import org.brts.common.m2ts.model.M2tsDescriptor;
import org.brts.common.m2ts.model.M2tsInfo;
import org.brts.common.m2ts.model.M2tsStreamInfo;
import org.brts.common.m2ts.model.M2tsTimingManifest.PesTiming;
import org.brts.common.m2ts.model.M2tsTimingManifest.SegmentTiming;
import org.brts.common.m2ts.model.M2tsTimingManifest.StreamTiming;
import org.brts.common.model.StreamCodingType;
import org.brts.common.model.Timestamp;
import org.brts.common.utils.AudioUtils.AudioInfo;
import org.brts.lowlevel.clpi.ClpiRegenOptions;
import org.brts.lowlevel.model.clpi.ClipInfo;
import org.brts.lowlevel.model.clpi.ClipStream;
import org.brts.lowlevel.model.clpi.EpMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

class PreservingM2tsClipWriterTest {
	@TempDir
	Path temp;

	@Test
	void transformedTrueHdCoreUsesActualMetadataAndEncodesRemainStrict() throws Exception {
		Path audio = Files.writeString(temp.resolve("audio.ac3"), "audio");
		Path metadata = temp.resolve("audio.json");
		var entry = new M2tsDescriptor.StreamEntry();
		entry.setPid(0x1100);
		entry.setFile(audio.toString());
		entry.setAudioMetadataFile(metadata.toString());
		entry.setSourceStreamTypeByte(0x83);
		entry.setStreamTypeByte(0x81);
		entry.setAudioConversionMode("TRUEHD_AC3_CORE");
		var descriptor = new M2tsDescriptor();
		descriptor.setStreams(List.of(entry));
		for (int channels : List.of(1, 2, 6)) {
			writeAudioMetadata(metadata, new AudioInfo(10, 0x81, channels, 48_000, 448), "TRUEHD_AC3_CORE");
			PreservingM2tsClipWriter.resolveAudioTransformationMetadata(descriptor);
			assertThat(entry.getChannels()).isEqualTo(channels);
			assertThat(entry.getBitrateKbps()).isEqualTo(448);
			assertThat(entry.getSampleRateHz()).isEqualTo(48_000);
		}
		entry.setSourceStreamTypeByte(0x86);
		assertThatThrownBy(() -> PreservingM2tsClipWriter.resolveAudioTransformationMetadata(descriptor))
				.isInstanceOf(IOException.class).hasMessageContaining("requires a TrueHD source");
		entry.setSourceStreamTypeByte(0x83);
		entry.setAudioConversionMode("AC3_640_KBPS_5_1");
		assertThatThrownBy(() -> PreservingM2tsClipWriter.resolveAudioTransformationMetadata(descriptor))
				.isInstanceOf(IOException.class).hasMessageContaining("metadata mode");
		writeAudioMetadata(metadata, new AudioInfo(10, 0x81, 6, 48_000, 448), "AC3_640_KBPS_5_1");
		assertThatThrownBy(() -> PreservingM2tsClipWriter.resolveAudioTransformationMetadata(descriptor))
				.isInstanceOf(IOException.class).hasMessageContaining("requested profile");
		writeAudioMetadata(metadata, new AudioInfo(10, 0x81, 6, 48_000, 640), "AC3_640_KBPS_5_1");
		PreservingM2tsClipWriter.resolveAudioTransformationMetadata(descriptor);
		entry.setAudioConversionMode("TRUEHD_AC3_CORE");
		for (AudioInfo invalid : List.of(new AudioInfo(10, 0x82, 2, 48_000, 448),
				new AudioInfo(10, 0x81, 2, 44_100, 448), new AudioInfo(10, 0x81, 0, 48_000, 448),
				new AudioInfo(10, 0x81, 2, 48_000, 0))) {
			writeAudioMetadata(metadata, invalid, "TRUEHD_AC3_CORE");
			assertThatThrownBy(() -> PreservingM2tsClipWriter.resolveAudioTransformationMetadata(descriptor))
					.isInstanceOf(IOException.class);
		}
	}

	private static void writeAudioMetadata(Path path, AudioInfo info, String mode) throws IOException {
		com.fasterxml.jackson.databind.node.ObjectNode metadata = JsonMapperFactory.get().valueToTree(info);
		metadata.put("conversionMode", mode);
		JsonMapperFactory.get().writeValue(path.toFile(), metadata);
	}

	@Test
	void acceptsSingleAvcOrHevcSourceVideo() throws Exception {
		for (var type : List.of(StreamCodingType.H264_AVC, StreamCodingType.H265_HEVC)) {
			PreservingM2tsClipWriter.validateSourceVideo(sourceInfo(stream(0x1011, type)), video(0x1011, type));
		}
	}

	@Test
	void acceptsIgnoredHevcDolbyVisionCompanion() throws Exception {
		var source = sourceInfo(stream(0x1015, StreamCodingType.H265_HEVC), stream(0x1100, StreamCodingType.DOLBY_AC3),
				stream(0x1011, StreamCodingType.H265_HEVC), stream(0x1200, StreamCodingType.PRESENTATION_GRAPHICS));
		PreservingM2tsClipWriter.validateSourceVideo(source, video(0x1011, StreamCodingType.H265_HEVC));
	}

	@Test
	void rejectsOtherSecondaryVideoTopologies() {
		var hevc = StreamCodingType.H265_HEVC;
		var avc = StreamCodingType.H264_AVC;
		for (var source : List.of(sourceInfo(stream(0x1011, hevc), stream(0x1016, hevc)),
				sourceInfo(stream(0x1011, avc), stream(0x1015, hevc)),
				sourceInfo(stream(0x1011, hevc), stream(0x1015, avc)),
				sourceInfo(stream(0x1015, hevc), stream(0x1016, hevc)),
				sourceInfo(stream(0x1011, hevc), stream(0x1015, hevc), stream(0x1016, hevc)))) {
			assertThatThrownBy(() -> PreservingM2tsClipWriter.validateSourceVideo(source, video(0x1011, hevc)))
					.isInstanceOf(IOException.class).hasMessageContaining("Secondary/multiview video is unsupported");
		}
	}

	@Test
	void sourceComparisonExcludesOnlyCompanionWithoutChangingOutputOptions() throws Exception {
		var source = sourceInfo(stream(0x1015, StreamCodingType.H265_HEVC), stream(0x1100, StreamCodingType.DOLBY_AC3),
				stream(0x1011, StreamCodingType.H265_HEVC), stream(0x1200, StreamCodingType.PRESENTATION_GRAPHICS));
		var output = new ClpiRegenOptions();
		var metadata = new ClpiRegenOptions.VideoOverrides();
		metadata.setAspectRatio(3);
		output.getVideoStreams().put(0x1011, metadata);
		var options = PreservingM2tsClipWriter.sourceRegenOptions(source, video(0x1011, StreamCodingType.H265_HEVC),
				output);
		assertThat(options.getExcludedStreamPids()).containsExactly(0x1015);
		assertThat(output.getExcludedStreamPids()).isEmpty();
		assertThat(options.getVideoStreams()).containsExactlyEntriesOf(output.getVideoStreams());
		assertThat(options.getVideoStreams()).isNotSameAs(output.getVideoStreams());
		assertThatThrownBy(() -> PreservingM2tsClipWriter.sourceRegenOptions(
				sourceInfo(stream(0x1011, StreamCodingType.H265_HEVC), stream(0x1016, StreamCodingType.H265_HEVC)),
				video(0x1011, StreamCodingType.H265_HEVC), output)).isInstanceOf(IOException.class);
		var single = PreservingM2tsClipWriter.sourceRegenOptions(sourceInfo(stream(0x1011, StreamCodingType.H264_AVC)),
				video(0x1011, StreamCodingType.H264_AVC), output);
		assertThat(single.getExcludedStreamPids()).isEmpty();
	}

	@Test
	void rejectsRetainingDolbyVisionCompanionInsteadOfPrimary() {
		var source = sourceInfo(stream(0x1011, StreamCodingType.H265_HEVC), stream(0x1015, StreamCodingType.H265_HEVC));
		assertThatThrownBy(
				() -> PreservingM2tsClipWriter.validateSourceVideo(source, video(0x1015, StreamCodingType.H265_HEVC)))
				.isInstanceOf(IOException.class).hasMessageContaining("Secondary/multiview video is unsupported");
	}

	@Test
	void descriptorContractRoundTripsAdditiveFields() throws Exception {
		var descriptor = new M2tsDescriptor();
		descriptor.setSourceM2ts("/source/00001.m2ts");
		descriptor.setSourceClpi("/source/00001.clpi");
		descriptor.setTimingManifest("/work/timing.json");
		descriptor.setMaximumOutputBytes(123_456L);
		descriptor.setExtractionCacheReference(new ExtractionCache.Reference("/work/cache.json",
				new ExtractionCache.Identity("/work/cache.json", 123, "2026-01-01T00:00:00Z", null)));
		byte[] json = JsonMapperFactory.get().writeValueAsBytes(descriptor);
		var result = JsonMapperFactory.get().readValue(json, M2tsDescriptor.class);
		assertThat(result.getSourceM2ts()).isEqualTo(descriptor.getSourceM2ts());
		assertThat(result.getSourceClpi()).isEqualTo(descriptor.getSourceClpi());
		assertThat(result.getTimingManifest()).isEqualTo(descriptor.getTimingManifest());
		assertThat(result.getMaximumOutputBytes()).isEqualTo(123_456L);
		assertThat(result.getExtractionCacheReference()).isEqualTo(descriptor.getExtractionCacheReference());
		assertThat(JsonMapperFactory.get().readTree(json).get("extractionCacheReference").isObject()).isTrue();
		assertThat(JsonMapperFactory.get().readValue("{\"outputName\":\"00001\"}", M2tsDescriptor.class)
				.getExtractionCacheReference()).isNull();
	}

	@Test
	void incompleteExplicitContractFailsBeforeBackendOrPublication() {
		var descriptor = new M2tsDescriptor();
		descriptor.setOutputName("00001");
		descriptor.setTimingManifest("/work/timing.json");
		assertThatThrownBy(() -> new PreservingM2tsClipWriter().write(descriptor, temp.resolve("00001.m2ts"),
				temp.resolve("00001.clpi"))).isInstanceOf(IOException.class).hasMessageContaining("required together");
		assertThat(temp.resolve("00001.m2ts")).doesNotExist();
		assertThat(temp.resolve("00001.clpi")).doesNotExist();
	}

	@Test
	void rejectsTransformedLpcmBeforeBackendOrPublication() {
		var descriptor = new M2tsDescriptor();
		descriptor.setOutputName("00001");
		descriptor.setSourceM2ts("/source/00001.m2ts");
		descriptor.setSourceClpi("/source/00001.clpi");
		descriptor.setTimingManifest("/work/timing.json");
		descriptor.setMaximumOutputBytes(123_456L);
		var entry = new M2tsDescriptor.StreamEntry();
		entry.setPid(0x1100);
		entry.setSourceStreamTypeByte(0x80);
		entry.setStreamTypeByte(0x81);
		descriptor.setStreams(List.of(entry));
		assertThatThrownBy(() -> new PreservingM2tsClipWriter().write(descriptor, temp.resolve("00001.m2ts"),
				temp.resolve("00001.clpi"))).isInstanceOf(IOException.class).hasMessageContaining("sample delay");
		assertThat(temp.resolve("00001.m2ts")).doesNotExist();
		assertThat(temp.resolve("00001.clpi")).doesNotExist();
	}

	@Test
	void normalizesAbsoluteWrappedSupAndKeepsLateClear() throws Exception {
		long origin = (1L << 33) + 1_000;
		long pts = origin + 90_000;
		long clearPts = pts + 324_000_000;
		Path input = temp.resolve("absolute.pgs");
		try (var out = Files.newOutputStream(input)) {
			M2tsTiming.writeSupSegment(out, pts, null, 0x16, new byte[] { 3, 7 }, 0, 2);
			M2tsTiming.writeSupSegment(out, clearPts, null, 0x80, new byte[0], 0, 0);
		}
		var timing = new StreamTiming(0x1203, input.getFileName().toString(), StreamCodingType.PRESENTATION_GRAPHICS,
				pts, null, List.of(new PesTiming(0, 0, pts, null), new PesTiming(1, 15, clearPts, null)),
				List.of(new SegmentTiming(0, 0x16, 2, pts, null), new SegmentTiming(15, 0x80, 0, clearPts, null)));
		PreservingM2tsClipWriter.validateTiming(timing);
		Path normalized = temp.resolve("normalized.sup");
		PreservingM2tsClipWriter.normalizeSup(input, normalized, timing, origin);
		try (var in = new DataInputStream(Files.newInputStream(normalized))) {
			assertThat(in.readUnsignedShort()).isEqualTo(0x5047);
			assertThat(Integer.toUnsignedLong(in.readInt())).isEqualTo(90_000);
			assertThat(in.readInt()).isZero();
			assertThat(in.readUnsignedByte()).isEqualTo(0x16);
			assertThat(in.readUnsignedShort()).isEqualTo(2);
			assertThat(in.readNBytes(2)).containsExactly(new byte[] { 3, 7 });
			assertThat(in.readUnsignedShort()).isEqualTo(0x5047);
			assertThat(Integer.toUnsignedLong(in.readInt())).isEqualTo(324_090_000);
		}
	}

	@Test
	void rejectsSupBeforeVideoOriginAndUnmanifestedRecords() throws Exception {
		Path input = temp.resolve("sub.pgs");
		try (var out = Files.newOutputStream(input)) {
			M2tsTiming.writeSupSegment(out, 100, null, 0x80, new byte[0], 0, 0);
			M2tsTiming.writeSupSegment(out, 200, null, 0x80, new byte[0], 0, 0);
		}
		var timing = new StreamTiming(0x1200, "sub.pgs", StreamCodingType.PRESENTATION_GRAPHICS, 100L, null,
				List.of(new PesTiming(0, 0, 100L, null)), List.of(new SegmentTiming(0, 0x80, 0, 100, null)));
		assertThatThrownBy(() -> PreservingM2tsClipWriter.normalizeSup(input, temp.resolve("early.sup"), timing, 101))
				.isInstanceOf(IOException.class).hasMessageContaining("before video origin");
		assertThatThrownBy(() -> PreservingM2tsClipWriter.normalizeSup(input, temp.resolve("extra.sup"), timing, 0))
				.isInstanceOf(IOException.class).hasMessageContaining("unmanifested");
	}

	@Test
	void rejectsDiscontinuousOrMissingOriginalTiming() {
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateTiming(null)).isInstanceOf(IOException.class)
				.hasMessageContaining("Incomplete");
		var backwards = timing(StreamCodingType.DOLBY_AC3, List.of(100L, 90L));
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateTiming(backwards)).isInstanceOf(IOException.class)
				.hasMessageContaining("Discontinuous");
		var missing = new StreamTiming(0x1100, "audio.ac3", StreamCodingType.DOLBY_AC3, null, null, List.of(),
				List.of());
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateTiming(missing)).isInstanceOf(IOException.class)
				.hasMessageContaining("Incomplete");
	}

	@Test
	void constantShiftMustPreserveCompletePresentationGrid() throws Exception {
		var source = timing(StreamCodingType.H264_AVC, List.of(100_000L, 103_600L, 107_200L));
		var shifted = timing(StreamCodingType.H264_AVC, List.of(0L, 3_600L, 7_200L));
		PreservingM2tsClipWriter.validatePresentation(source, shifted, 100_000, true);
		var dropped = timing(StreamCodingType.H264_AVC, List.of(0L, 7_200L));
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validatePresentation(source, dropped, 100_000, true))
				.isInstanceOf(IOException.class).hasMessageContaining("presentation grid");
	}

	@Test
	void convertedAudioPreservesFirstPtsAndAllowsOnlyOneOutputFrameOfDurationDrift() throws Exception {
		var descriptor = new M2tsDescriptor.StreamEntry();
		descriptor.setPid(0x1100);
		descriptor.setSourceStreamTypeByte(StreamCodingType.DTS_HD.getCodingTypeByte());
		descriptor.setStreamTypeByte(StreamCodingType.DOLBY_AC3.getCodingTypeByte());
		descriptor.setSampleRateHz(48_000);
		var source = timing(StreamCodingType.DTS_HD, List.of(90_000L, 180_000L, 270_000L));
		var converted = timing(StreamCodingType.DOLBY_AC3, List.of(0L, 90_000L, 180_000L));
		PreservingM2tsClipWriter.validateConvertedAudioPresentation(source, converted, 90_000, descriptor);

		var shiftedStart = timing(StreamCodingType.DOLBY_AC3, List.of(1L, 90_001L, 180_001L));
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateConvertedAudioPresentation(source, shiftedStart,
				90_000, descriptor)).isInstanceOf(IOException.class).hasMessageContaining("first PTS")
				.hasMessageContaining("sourceFirst=90000, alignedOutputFirst=90001, shift=90000 ticks");
		var tooShort = timing(StreamCodingType.DOLBY_AC3, List.of(0L, 80_000L, 160_000L));
		assertThatThrownBy(
				() -> PreservingM2tsClipWriter.validateConvertedAudioPresentation(source, tooShort, 90_000, descriptor))
				.isInstanceOf(IOException.class).hasMessageContaining("one codec frame");
	}

	@Test
	void trueHdToAc3ReportsSignedDurationDiscrepancyWithoutRelaxingOneFrameLimit() throws Exception {
		var descriptor = new M2tsDescriptor.StreamEntry();
		descriptor.setPid(0x1100);
		descriptor.setSourceStreamTypeByte(StreamCodingType.DOLBY_TRUEHD.getCodingTypeByte());
		descriptor.setStreamTypeByte(StreamCodingType.DOLBY_AC3.getCodingTypeByte());
		descriptor.setSampleRateHz(48_000);
		var source = timing(StreamCodingType.DOLBY_TRUEHD, List.of(90_000L, 180_000L, 270_000L));
		for (long delta : List.of(0L, -2880L, 2880L)) {
			var output = timing(StreamCodingType.DOLBY_AC3, List.of(0L, 90_000L, 180_000L + delta));
			PreservingM2tsClipWriter.validateConvertedAudioPresentation(source, output, 90_000, descriptor);
		}
		for (long delta : List.of(-2881L, 2881L, -5760L, 5760L)) {
			var output = timing(StreamCodingType.DOLBY_AC3, List.of(0L, 90_000L, 180_000L + delta));
			assertThatThrownBy(() -> PreservingM2tsClipWriter.validateConvertedAudioPresentation(source, output, 90_000,
					descriptor)).isInstanceOf(IOException.class)
					.hasMessageContaining("Converted audio duration differs from source by more than one codec frame")
					.hasMessageContaining("PID=4352, codec=DOLBY_TRUEHD->DOLBY_AC3, sampleRate=48000 Hz")
					.hasMessageContaining("PES PTS spans: source=180000 ticks (2000.000 ms)")
					.hasMessageContaining(String.format(Locale.ROOT, "output=%d ticks (%.3f ms)", 180_000 + delta,
							(180_000 + delta) / 90.0))
					.hasMessageContaining(String.format(Locale.ROOT, "delta(output-source)=%+d ticks (%+.3f ms)", delta,
							delta / 90.0))
					.hasMessageContaining(String.format(Locale.ROOT, "discrepancy=%.3f output codec frames",
							Math.abs(delta) / 2880.0))
					.hasMessageContaining("tolerance=2880 ticks (32.000 ms, one codec frame)");
		}
	}

	@Test
	void convertedAudioLogsDurationsAndAlignedPtsEndpointsAtDebug() throws Exception {
		var descriptor = new M2tsDescriptor.StreamEntry();
		descriptor.setPid(0x1100);
		descriptor.setSourceStreamTypeByte(StreamCodingType.DOLBY_TRUEHD.getCodingTypeByte());
		descriptor.setStreamTypeByte(StreamCodingType.DOLBY_AC3.getCodingTypeByte());
		descriptor.setSampleRateHz(48_000);
		var source = timing(StreamCodingType.DOLBY_TRUEHD, List.of(90_000L, 180_000L, 270_000L));
		var output = timing(StreamCodingType.DOLBY_AC3, List.of(0L, 90_000L, 177_120L));
		Logger logger = (Logger) LoggerFactory.getLogger(PreservingM2tsClipWriter.class);
		Level originalLevel = logger.getLevel();
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			logger.setLevel(Level.DEBUG);
			PreservingM2tsClipWriter.validateConvertedAudioPresentation(source, output, 90_000, descriptor);
			assertThat(appender.list).allMatch(event -> event.getLevel() == Level.DEBUG);
			assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage).anySatisfy(message -> {
				assertThat(message).contains("Converted audio duration validation:", "PID=4352",
						"source=180000 ticks (2000.000 ms)", "output=177120 ticks (1968.000 ms)",
						"delta(output-source)=-2880 ticks (-32.000 ms)", "discrepancy=1.000 output codec frames",
						"tolerance=2880 ticks (32.000 ms, one codec frame)");
			}).anySatisfy(message -> {
				assertThat(message).contains("sourceFirst=90000, sourceLast=270000, outputFirst=90000",
						"outputLast=267120, shift=90000 ticks, sourcePesCount=3, outputPesCount=3",
						"output PTS aligned");
			});
		} finally {
			logger.detachAppender(appender);
			logger.setLevel(originalLevel);
			appender.stop();
		}
	}

	@Test
	void convertedAudioClipUsesDeclaredOutputCodecAndLayout() throws Exception {
		var source = clip(StreamCodingType.H264_AVC);
		var sourceAudio = new ClipStream();
		sourceAudio.setPid(0x1100);
		sourceAudio.setCodingType(StreamCodingType.DTS_HD);
		sourceAudio.setLanguage("eng");
		sourceAudio.setAudioChannelLayout(0x0C);
		sourceAudio.setSampleRate(0x04);
		source.setStreams(List.of(source.getStreams().getFirst(), sourceAudio));
		var output = clip(StreamCodingType.H264_AVC);
		var outputAudio = new ClipStream();
		outputAudio.setPid(0x1100);
		outputAudio.setCodingType(StreamCodingType.DOLBY_AC3);
		outputAudio.setLanguage("eng");
		outputAudio.setAudioChannelLayout(0x03);
		outputAudio.setSampleRate(0x01);
		output.setStreams(List.of(output.getStreams().getFirst(), outputAudio));
		var converted = new M2tsDescriptor.StreamEntry();
		converted.setPid(0x1100);
		converted.setSourceStreamTypeByte(StreamCodingType.DTS_HD.getCodingTypeByte());
		converted.setStreamTypeByte(StreamCodingType.DOLBY_AC3.getCodingTypeByte());
		converted.setChannels(2);
		converted.setSampleRateHz(48_000);
		PreservingM2tsClipWriter.validateClip(source, output, Set.of(0x1011, 0x1100),
				List.of(video(0x1011, StreamCodingType.H264_AVC), converted));
	}

	@Test
	void metaSchedulesSignedAudioDelayAndSourceVideoClock() throws Exception {
		var descriptor = new M2tsDescriptor();
		var video = new M2tsDescriptor.StreamEntry();
		video.setPid(0x1011);
		video.setStreamTypeByte(0x24);
		video.setFrameRateFps(25.0);
		var audio = new M2tsDescriptor.StreamEntry();
		audio.setPid(0x1102);
		audio.setStreamTypeByte(0x81);
		descriptor.setStreams(List.of(video, audio));
		var audioTiming = timing(StreamCodingType.DOLBY_AC3, List.of(81_001L));
		String meta = PreservingM2tsClipWriter.meta(descriptor,
				List.of(temp.resolve("video.hevc"), temp.resolve("audio.ac3")), Map.of(0x1102, audioTiming), 90_000,
				true);
		assertThat(meta).contains("--pcr-on-video-pid", "--start-time=45000", "--blu-ray-v3", "timeshift=-99ms",
				"V_MPEGH/ISO/HEVC");
	}

	@Test
	void acceptsDolbyAndDtsVariantCodecsAndMapsThemForTsMuxer() throws Exception {
		Map<StreamCodingType, String> expectedCodecs = Map.of(StreamCodingType.DOLBY_TRUEHD, "A_AC3",
				StreamCodingType.DTS_HD, "A_DTS", StreamCodingType.DTS_HD_MASTER_AUDIO, "A_DTS",
				StreamCodingType.DTS_EXPRESS, "A_DTS");
		for (var entry : expectedCodecs.entrySet()) {
			assertThat(PreservingM2tsClipWriter.isSupportedPreservationCodec(entry.getKey())).isTrue();
			var descriptor = new M2tsDescriptor();
			var video = video(0x1011, StreamCodingType.H265_HEVC);
			video.setFrameRateFps(25.0);
			var audio = new M2tsDescriptor.StreamEntry();
			audio.setPid(0x1102);
			audio.setStreamTypeByte(entry.getKey().getCodingTypeByte());
			descriptor.setStreams(List.of(video, audio));
			var audioTiming = timing(entry.getKey(), List.of(81_001L));
			String meta = PreservingM2tsClipWriter.meta(descriptor,
					List.of(temp.resolve("video.hevc"), temp.resolve("audio.bin")), Map.of(0x1102, audioTiming), 90_000,
					true);
			assertThat(meta).contains(entry.getValue() + ", ", "timeshift=-99ms");
		}
	}

	@Test
	void writerStillRejectsAudioCodecsOutsidePreservationSupport() {
		for (var type : List.of(StreamCodingType.TEXT_SUBTITLE, StreamCodingType.INTERACTIVE_GRAPHICS)) {
			assertThat(PreservingM2tsClipWriter.isSupportedPreservationCodec(type)).isFalse();
		}
	}

	@Test
	void lpcmRetentionProvesRawBytesSampleClockAndMuxFrameSize() throws Exception {
		assertThat(PreservingM2tsClipWriter.isSupportedPreservationCodec(StreamCodingType.LPCM)).isTrue();
		byte[] packet = new byte[964];
		packet[0] = 3;
		packet[1] = (byte) 0xc0;
		packet[2] = 0x31;
		packet[3] = 0x40;
		byte[] bytes = new byte[packet.length * 2];
		System.arraycopy(packet, 0, bytes, 0, packet.length);
		System.arraycopy(packet, 0, bytes, packet.length, packet.length);
		Path source = Files.write(temp.resolve("source.lpcm"), bytes);
		Path generated = Files.write(temp.resolve("generated.lpcm"), bytes);
		var original = lpcmTiming(90_000, 450, packet.length);
		var output = lpcmTiming(0, 450, packet.length);
		var clpi = new ClipStream();
		clpi.setAudioChannelLayout(3);
		clpi.setSampleRate(1);
		var inspection = BlurayLpcmInspector.inspect(source, original);
		PreservingM2tsClipWriter.validateLpcmClpi(inspection, clpi);
		clpi.setSampleRate(4);
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateLpcmClpi(inspection, clpi))
				.isInstanceOf(IOException.class).hasMessageContaining("CLPI sample rate");
		PreservingM2tsClipWriter.validatePresentation(original, output, 90_000, source, generated);
		var entry = new M2tsDescriptor.StreamEntry();
		entry.setPid(0x1100);
		entry.setStreamTypeByte(0x80);
		var descriptor = new M2tsDescriptor();
		descriptor.setStreams(List.of(entry));
		assertThat(PreservingM2tsClipWriter.meta(descriptor, List.of(source), Map.of(0x1100, original), 90_000, false))
				.contains("A_LPCM", "timeshift=0ms");
		var badClock = lpcmTiming(0, 451, packet.length);
		assertThatThrownBy(
				() -> PreservingM2tsClipWriter.validatePresentation(original, badClock, 90_000, source, generated))
				.isInstanceOf(IOException.class).hasMessageContaining("sample clock");
		bytes[20] = 1;
		Files.write(generated, bytes);
		assertThatThrownBy(
				() -> PreservingM2tsClipWriter.validatePresentation(original, output, 90_000, source, generated))
				.isInstanceOf(IOException.class).hasMessageContaining("Copied LPCM bytes");
		byte[] shortPacket = new byte[] { 0, 4, 0x31, 0x40, 0, 0, 0, 0 };
		Path shortEs = Files.write(temp.resolve("short.lpcm"), shortPacket);
		var shortTiming = new StreamTiming(0x1100, "short.lpcm", StreamCodingType.LPCM, 0L, null,
				List.of(new PesTiming(0, 0, 0L, null)), List.of());
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateLpcmMuxFrames(shortEs, shortTiming,
				BlurayLpcmInspector.inspect(shortEs, shortTiming))).isInstanceOf(IOException.class)
				.hasMessageContaining("5 ms");
	}

	@Test
	void lpcmConversionChecksCompleteSourceAndAc3DurationAndIdentity() throws Exception {
		byte[] lpcm = new byte[6148];
		lpcm[0] = 0x18;
		lpcm[2] = 0x31;
		lpcm[3] = 0x40;
		Path sourceEs = Files.write(temp.resolve("source.lpcm"), lpcm);
		var sourceTiming = new StreamTiming(0x1100, "source.lpcm", StreamCodingType.LPCM, 90_000L, null,
				List.of(new PesTiming(0, 0, 90_000L, null)), List.of());
		byte[] ac3 = new byte[768];
		ac3[0] = 0x0b;
		ac3[1] = 0x77;
		ac3[4] = 20;
		ac3[5] = 0x40;
		Path output = Files.write(temp.resolve("audio.ac3"), ac3);
		var outputTiming = new StreamTiming(0x1100, "audio.ac3", StreamCodingType.DOLBY_AC3, 0L, null,
				List.of(new PesTiming(0, 0, 0L, null)), List.of());
		var entry = new M2tsDescriptor.StreamEntry();
		entry.setPid(0x1100);
		entry.setFile(output.toString());
		entry.setSampleRateHz(48_000);
		entry.setBitrateKbps(192);
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateLpcmConvertedPresentation(sourceEs, sourceTiming,
				output, outputTiming, 90_000, entry)).isInstanceOf(IOException.class)
				.hasMessageContaining("sample delay");
		Path transport = Files.writeString(temp.resolve("source.m2ts"), "source");
		Path metadata = temp.resolve("audio.json");
		entry.setAudioMetadataFile(metadata.toString());
		var json = JsonMapperFactory.get().createObjectNode();
		json.put("identityVersion", 1).put("inputRoute", "m2ts-ffmpeg-pid-inspected-v2").put("inputPid", 0x1100)
				.put("sourcePath", transport.toRealPath().toString())
				.put("sourceSha256", SourceFingerprint.sha256(transport))
				.put("outputSha256", SourceFingerprint.sha256(output));
		json.putObject("sourceAudio").put("streamTypeByte", 0x80).put("channels", 2).put("sampleRateHz", 48_000);
		JsonMapperFactory.get().writeValue(metadata.toFile(), json);
		var inspection = BlurayLpcmInspector.inspect(sourceEs, sourceTiming);
		PreservingM2tsClipWriter.validateLpcmConversionIdentity(entry, transport, inspection);
		json.put("inputRoute", "m2ts-ffmpeg-pid-v1");
		JsonMapperFactory.get().writeValue(metadata.toFile(), json);
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateLpcmConversionIdentity(entry, transport, inspection))
				.isInstanceOf(IOException.class).hasMessageContaining("identity or format mismatch");
		json.put("inputRoute", "m2ts-ffmpeg-pid-inspected-v2");
		json.put("inputPid", 0x1101);
		JsonMapperFactory.get().writeValue(metadata.toFile(), json);
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateLpcmConversionIdentity(entry, transport, inspection))
				.isInstanceOf(IOException.class).hasMessageContaining("identity or format mismatch");
	}

	private static StreamTiming lpcmTiming(long start, long delta, int packetLength) {
		return new StreamTiming(0x1100, "audio.lpcm", StreamCodingType.LPCM, start, null,
				List.of(new PesTiming(0, 0, start, null), new PesTiming(1, packetLength, start + delta, null)),
				List.of());
	}

	@Test
	void wholeStreamSequenceCheckRejectsLaterSpsChanges() throws Exception {
		Path stable = temp.resolve("stable.h264");
		Files.write(stable, new byte[] { 0, 0, 0, 1, 0x67, 0x42, 0x23, (byte) 0x80, 0, 0, 1, 0x65, 7, 8, 0, 0, 1, 0x67,
				0x42, 0x23, (byte) 0x80 });
		PreservationVideoGeometry.validateStableSequence(stable, 0x1b);
		Path changed = temp.resolve("changed.h264");
		byte[] bytes = Files.readAllBytes(stable);
		bytes[bytes.length - 2] = 0x24;
		Files.write(changed, bytes);
		assertThatThrownBy(() -> PreservationVideoGeometry.validateStableSequence(changed, 0x1b))
				.isInstanceOf(IOException.class).hasMessageContaining("changing video sequence");
		Path missing = temp.resolve("missing.hevc");
		Files.write(missing, new byte[] { 0, 0, 1, 0x42, 1, (byte) 0x80 });
		assertThatThrownBy(() -> PreservationVideoGeometry.validateStableSequence(missing, 0x24))
				.isInstanceOf(IOException.class).hasMessageContaining("Missing/truncated");
	}

	@Test
	void wholeStreamSequenceCheckAcceptsHevcTypeZeroNalHeader() throws Exception {
		Path elementary = temp.resolve("type-zero.hevc");
		Files.write(elementary, new byte[] { 0, 0, 1, 0x40, 1, (byte) 0x80, 0, 0, 1, 0x42, 1, (byte) 0x80, 0, 0, 1, 0,
				1, (byte) 0x80 });

		PreservationVideoGeometry.validateStableSequence(elementary, 0x24);
	}

	@Test
	void oversizeIsRejectedWithoutPublishingOrDeletingStage() throws Exception {
		Path stage = temp.resolve("normalized.m2ts");
		Files.write(stage, new byte[384]);
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateSize(stage, 383)).isInstanceOf(IOException.class)
				.hasMessageContaining("maximumOutputBytes");
		assertThat(stage).hasSize(384);
		assertThat(temp.resolve("00001.m2ts")).doesNotExist();
		assertThat(temp.resolve("00001.clpi")).doesNotExist();
		PreservingM2tsClipWriter.validateSize(stage, 384);
	}

	@Test
	void nonzeroBackendExitThrowsAndKeepsDiagnostics() throws Exception {
		Path meta = temp.resolve("input.meta");
		Files.writeString(meta, "test");
		Path log = temp.resolve("mux.log");
		assertThatThrownBy(() -> PreservingM2tsClipWriter.run("/bin/false", meta, temp, log))
				.isInstanceOf(IOException.class).hasMessageContaining("exited 1");
		assertThat(log).exists();
		assertThat(meta).exists();
	}

	@Test
	void interruptionThrowsAndRestoresInterruptFlag() throws Exception {
		Path executable = temp.resolve("blocking-tsmuxer");
		Files.writeString(executable, "#!/bin/sh\nread ignored\n");
		assertThat(executable.toFile().setExecutable(true)).isTrue();
		try {
			Thread.currentThread().interrupt();
			assertThatThrownBy(() -> PreservingM2tsClipWriter.run(executable.toString(), temp.resolve("input.meta"),
					temp, temp.resolve("interrupt.log"))).isInstanceOf(IOException.class)
					.hasMessageContaining("interrupted");
			assertThat(Thread.currentThread().isInterrupted()).isTrue();
		} finally {
			Thread.interrupted();
		}
	}

	@Test
	void clipDiagnosticsReportAllHevcDifferencesAndBothStreamSnapshots() {
		var source = clip(StreamCodingType.H265_HEVC);
		var output = clip(StreamCodingType.H265_HEVC);
		var original = source.getStreams().getFirst();
		var regenerated = output.getStreams().getFirst();
		original.setDynamicRangeType(1);
		original.setColorSpace(2);
		original.setHdrPlusFlag(false);
		regenerated.setDynamicRangeType(0);
		regenerated.setColorSpace(null);
		regenerated.setHdrPlusFlag(true);
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateClip(source, output, Set.of(0x1011)))
				.isInstanceOf(IOException.class).hasMessageContaining("dynamicRangeType: source=1, output=0 (changed)")
				.hasMessageContaining("colorSpace: source=2, output=null (changed)")
				.hasMessageContaining("hdrPlusFlag: source=false, output=true (changed)")
				.hasMessageContaining("sourceStream={pid=4113 (0x1011), codingType=H265_HEVC")
				.hasMessageContaining("outputStream={pid=4113 (0x1011), codingType=H265_HEVC")
				.hasMessageContaining("videoFormat=6, frameRate=3, aspectRatio=3");
	}

	@Test
	void clipValidationTreatsUnprovenHdrPlusAsEncodedFalse() throws Exception {
		var source = clip(StreamCodingType.H265_HEVC);
		var output = clip(StreamCodingType.H265_HEVC);
		source.getStreams().getFirst().setHdrPlusFlag(false);
		output.getStreams().getFirst().setHdrPlusFlag(null);
		PreservingM2tsClipWriter.validateClip(source, output, Set.of(0x1011));
		source.getStreams().getFirst().setHdrPlusFlag(true);
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateClip(source, output, Set.of(0x1011)))
				.isInstanceOf(IOException.class)
				.hasMessageContaining("hdrPlusFlag: source=true, output=null (changed)");
	}

	@Test
	void clipDiagnosticsDistinguishMissingRequiredValuesFromUnsupportedFlags() {
		var source = clip(StreamCodingType.H264_AVC);
		var output = clip(StreamCodingType.H264_AVC);
		source.getStreams().getFirst().setVideoFormat(null);
		output.getStreams().getFirst().setVideoFormat(null);
		source.getStreams().getFirst().setOcFlag(true);
		source.getStreams().getFirst().setCrFlag(true);
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateClip(source, output, Set.of(0x1011)))
				.isInstanceOf(IOException.class)
				.hasMessageContaining("videoFormat: source=null, output=null (required source value is missing)")
				.hasMessageContaining("ocFlag: source=true is unsupported by this pipeline; output=null")
				.hasMessageContaining("crFlag: source=true is unsupported by this pipeline; output=null");
	}

	@Test
	void clipDiagnosticsReportAudioAndLanguageDifferences() {
		var source = clip(StreamCodingType.DOLBY_AC3);
		var output = clip(StreamCodingType.DOLBY_AC3);
		source.getStreams().getFirst().setLanguage("eng");
		source.getStreams().getFirst().setAudioChannelLayout(6);
		source.getStreams().getFirst().setSampleRate(1);
		output.getStreams().getFirst().setLanguage("fra");
		output.getStreams().getFirst().setAudioChannelLayout(3);
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateClip(source, output, Set.of(0x1011)))
				.isInstanceOf(IOException.class).hasMessageContaining("language: source=eng, output=fra")
				.hasMessageContaining("audioChannelLayout: source=6, output=3")
				.hasMessageContaining("sampleRate: source=1, output=null");
	}

	@Test
	void clipDiagnosticsReportStreamCountUnknownPidAndCodec() {
		var source = clip(StreamCodingType.H264_AVC);
		var output = clip(StreamCodingType.H265_HEVC);
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateClip(source, output, Set.of(0x1011, 0x1100)))
				.isInstanceOf(IOException.class).hasMessageContaining("expected=2, output=1")
				.hasMessageContaining("sourceStreams=[{pid=4113").hasMessageContaining("outputStreams=[{pid=4113");
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateClip(source, output, Set.of(0x1011)))
				.isInstanceOf(IOException.class).hasMessageContaining("CLPI codec/PID changed: retained=true")
				.hasMessageContaining("codingType=H264_AVC").hasMessageContaining("codingType=H265_HEVC");
		output.getStreams().getFirst().setPid(0x1015);
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateClip(source, output, Set.of(0x1011)))
				.isInstanceOf(IOException.class).hasMessageContaining("unknown PID 4117")
				.hasMessageContaining("outputStream={pid=4117 (0x1015)").hasMessageContaining("sourceStreams=");
	}

	@Test
	void clipDiagnosticsReportEntryPointStateAndExactPresentationTicks() throws Exception {
		var source = clip(StreamCodingType.H264_AVC);
		var output = clip(StreamCodingType.H264_AVC);
		PreservingM2tsClipWriter.validateClip(source, output, Set.of(0x1011));
		var epMap = output.getEpMap();
		output.setEpMap(null);
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateClip(source, output, Set.of(0x1011)))
				.isInstanceOf(IOException.class).hasMessageContaining("output.epMap=null")
				.hasMessageContaining("output.epMap.streamEntryCounts=null");
		output.setEpMap(epMap);
		output.setTsRecordingStartPts(null);
		output.setTsRecordingEndPts(Timestamp.ofTicks(300));
		output.setDuration(Timestamp.ofTicks(200));
		assertThatThrownBy(() -> PreservingM2tsClipWriter.validateClip(source, output, Set.of(0x1011)))
				.isInstanceOf(IOException.class)
				.hasMessageContaining("tsRecordingStartPts (90 kHz ticks): source=100, output=null")
				.hasMessageContaining("tsRecordingEndPts (90 kHz ticks): source=200, output=300")
				.hasMessageContaining("duration (90 kHz ticks, expected from source end-start): source=100, output=200")
				.hasMessageContaining("source={tsRecordingStartPts=100, tsRecordingEndPts=200, duration=100}")
				.hasMessageContaining("output={tsRecordingStartPts=null, tsRecordingEndPts=300, duration=200}");
	}

	@Test
	void clipValidationStillAcceptsMatchingOptionalNullMetadata() throws Exception {
		for (var type : List.of(StreamCodingType.H264_AVC, StreamCodingType.H265_HEVC, StreamCodingType.DOLBY_AC3,
				StreamCodingType.PRESENTATION_GRAPHICS))
			PreservingM2tsClipWriter.validateClip(clip(type), clip(type), Set.of(0x1011));
	}

	private static ClipInfo clip(StreamCodingType type) {
		var stream = new ClipStream();
		stream.setPid(0x1011);
		stream.setCodingType(type);
		stream.setVideoFormat(6);
		stream.setFrameRate(3);
		stream.setAspectRatio(3);
		var clip = new ClipInfo();
		clip.setStreams(List.of(stream));
		clip.setTsRecordingStartPts(Timestamp.ofTicks(100));
		clip.setTsRecordingEndPts(Timestamp.ofTicks(200));
		clip.setDuration(Timestamp.ofTicks(100));
		var epStream = new EpMap.EpMapStream();
		epStream.setPid(0x1011);
		epStream.setEntries(List.of(new EpMap.EpMapEntry()));
		var epMap = new EpMap();
		epMap.setStreams(List.of(epStream));
		clip.setEpMap(epMap);
		return clip;
	}

	private static M2tsInfo sourceInfo(M2tsStreamInfo... streams) {
		var info = new M2tsInfo();
		info.setStreams(List.of(streams));
		return info;
	}

	private static M2tsStreamInfo stream(int pid, StreamCodingType type) {
		var stream = new M2tsStreamInfo();
		stream.setPid(pid);
		stream.setCodingType(type);
		stream.setStreamTypeByte(type.getCodingTypeByte());
		return stream;
	}

	private static M2tsDescriptor.StreamEntry video(int pid, StreamCodingType type) {
		var video = new M2tsDescriptor.StreamEntry();
		video.setPid(pid);
		video.setStreamTypeByte(type.getCodingTypeByte());
		return video;
	}

	private static StreamTiming timing(StreamCodingType type, List<Long> pts) {
		return new StreamTiming(0x1100, "stream.es", type, pts.getFirst(), null,
				pts.stream().map(p -> new PesTiming(0, 0, p, null)).toList(), List.of());
	}
}
