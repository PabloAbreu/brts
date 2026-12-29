/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/test/java/org/brts/lowlevel/shrink/M2tsShrinkPlannerTest.java' is part of BRTS.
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

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.brts.common.json.JsonMapperFactory;
import org.brts.common.model.StreamCodingType;
import org.brts.lowlevel.utils.video.VideoConversionParams.Engine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class M2tsShrinkPlannerTest {

	private final M2tsShrinkPlanner planner = new M2tsShrinkPlanner();

	@Test
	void defaultMissingAndNullSelectionsRetainAllTracks() throws Exception {
		var inventory = inventory(20_000, track(0x1100, StreamCodingType.DOLBY_AC3, 10),
				track(0x1101, StreamCodingType.DTS, 20), track(0x1200, StreamCodingType.PRESENTATION_GRAPHICS, 5));
		for (var config : List.of(new M2tsShrinkConfig(),
				JsonMapperFactory.get().readValue("{}", M2tsShrinkConfig.class), JsonMapperFactory.get()
						.readValue("{\"audioPids\":null,\"subtitlePids\":null}", M2tsShrinkConfig.class))) {
			var plan = planner.plan(inventory, "00001", config, 30_000, Engine.FFMPEG);

			assertThat(plan.retainedAudioPids()).containsExactly(0x1100, 0x1101);
			assertThat(plan.retainedSubtitlePids()).containsExactly(0x1200);
			assertThat(plan.removedPids()).isEmpty();
			assertThat(plan.exactDroppedTransportBytes()).isZero();
			assertThat(plan.estimatedBytesAfterPidRemoval()).isEqualTo(20_000);
			assertThat(config.getAudioPids()).isNull();
			assertThat(config.getSubtitlePids()).isNull();
		}
	}

	@Test
	void explicitEmptySelectionsDiscardAllTracks() throws Exception {
		var inventory = inventory(20_000, track(0x1100, StreamCodingType.DOLBY_AC3, 10),
				track(0x1200, StreamCodingType.PRESENTATION_GRAPHICS, 5));
		var config = JsonMapperFactory.get().readValue("{\"audioPids\":[],\"subtitlePids\":[]}",
				M2tsShrinkConfig.class);

		var plan = planner.plan(inventory, "00001", config, 30_000, Engine.FFMPEG);

		assertThat(plan.retainedAudioPids()).isEmpty();
		assertThat(plan.retainedSubtitlePids()).isEmpty();
		assertThat(plan.removedPids()).containsExactly(0x1100, 0x1200);
		assertThat(plan.exactDroppedTransportBytes()).isEqualTo(15L * 192);
	}

	@Test
	void audioAndSubtitleSelectionsAreIndependent() throws Exception {
		var inventory = inventory(20_000, track(0x1100, StreamCodingType.DOLBY_AC3, 10),
				track(0x1200, StreamCodingType.PRESENTATION_GRAPHICS, 5));
		var audioOnly = JsonMapperFactory.get().readValue("{\"subtitlePids\":[]}", M2tsShrinkConfig.class);
		var subtitlesOnly = JsonMapperFactory.get().readValue("{\"audioPids\":[]}", M2tsShrinkConfig.class);

		var audioPlan = planner.plan(inventory, "00001", audioOnly, 30_000, Engine.FFMPEG);
		assertThat(audioPlan.retainedAudioPids()).containsExactly(0x1100);
		assertThat(audioPlan.retainedSubtitlePids()).isEmpty();
		assertThat(audioPlan.removedPids()).containsExactly(0x1200);

		var subtitlePlan = planner.plan(inventory, "00001", subtitlesOnly, 30_000, Engine.FFMPEG);
		assertThat(subtitlePlan.retainedAudioPids()).isEmpty();
		assertThat(subtitlePlan.retainedSubtitlePids()).containsExactly(0x1200);
		assertThat(subtitlePlan.removedPids()).containsExactly(0x1100);
	}

	@Test
	void unspecifiedAudioSelectionAllowsOnlyValidRetainedDownconversions() {
		var inventory = inventory(20_000, track(0x1100, StreamCodingType.DTS_HD, 10, 6, 48_000, 1500),
				track(0x1101, StreamCodingType.DOLBY_AC3, 10),
				track(0x1200, StreamCodingType.PRESENTATION_GRAPHICS, 5));
		var config = new M2tsShrinkConfig();
		config.setAudioDownconversions(Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.DTS));
		var plan = planner.plan(inventory, "00001", config, 30_000, Engine.FFMPEG);
		assertThat(plan.retainedAudioPids()).containsExactly(0x1100, 0x1101);
		assertThat(plan.exactDroppedTransportBytes()).isZero();
		assertThat(plan.plannedAudioDownconversions()).containsEntry(0x1100, M2tsShrinkConfig.AudioDownconversion.DTS);

		for (var selection : List.of(List.<Integer>of(), List.of(0x1101))) {
			config.setAudioPids(selection);
			assertThatThrownBy(() -> config.validate(inventory)).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("must be a retained audio PID");
		}
		config.setAudioPids(null);
		for (int pid : List.of(0x1102, 0x1200)) {
			config.setAudioDownconversions(Map.of(pid, M2tsShrinkConfig.AudioDownconversion.DTS));
			assertThatThrownBy(() -> config.validate(inventory)).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("must be a retained audio PID");
		}
		config.setAudioDownconversions(Map.of(0x1101, M2tsShrinkConfig.AudioDownconversion.DTS));
		assertThatThrownBy(() -> config.validate(inventory)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("requires a DTS-HD HRA/MA");
	}

	@Test
	void exactRemovedAudioAndSubtitlePacketsCanProveFitWithSafetyReserve() {
		var inventory = inventory(20_000, track(0x1011, StreamCodingType.H264_AVC, 30),
				track(0x1100, StreamCodingType.DOLBY_AC3, 10), track(0x1101, StreamCodingType.DOLBY_AC3_PLUS, 30),
				track(0x1200, StreamCodingType.PRESENTATION_GRAPHICS, 5));
		M2tsShrinkConfig config = new M2tsShrinkConfig();
		config.setAudioPids(List.of(0x1100));
		config.setSubtitlePids(List.of());

		var plan = planner.plan(inventory, "00001", config, 15_000, Engine.QSVENCC);

		assertThat(plan.decision()).isEqualTo(M2tsShrinkPlan.Decision.AUDIO_PID_REMOVAL_FITS_ESTIMATE);
		assertThat(plan.exactDroppedTransportBytes()).isEqualTo((30L + 5L) * 192);
		assertThat(plan.estimatedBytesAfterPidRemoval()).isEqualTo(20_000 - (35L * 192));
		assertThat(plan.safetyReserveBytes()).isEqualTo(300);
		assertThat(plan.retainedAudioPids()).containsExactly(0x1100);
		assertThat(plan.removedPids()).containsExactlyInAnyOrder(0x1101, 0x1200);
		assertThat(plan.status()).isEqualTo("PLANNED");
	}

	@Test
	void insufficientExactPidRemovalRequiresVideoConversion() {
		var inventory = inventory(100_000, track(0x1011, StreamCodingType.H265_HEVC, 400),
				track(0x1100, StreamCodingType.DOLBY_TRUEHD, 20));
		M2tsShrinkConfig config = new M2tsShrinkConfig();
		config.setAudioPids(List.of());

		var plan = new M2tsShrinkPlanner(() -> 1).plan(inventory, "00002", config, 50_000, Engine.FFMPEG);

		assertThat(plan.decision()).isEqualTo(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		assertThat(plan.exactDroppedTransportBytes()).isEqualTo(20L * 192);
	}

	@Test
	void validatesWhitelistTypeAndDownconversionCompatibility() {
		var inventory = inventory(10_000, track(0x1011, StreamCodingType.H264_AVC, 30),
				track(0x1100, StreamCodingType.DOLBY_AC3, 10, 6, 48_000, 448));
		M2tsShrinkConfig config = new M2tsShrinkConfig();
		config.setAudioPids(List.of(0x1011));
		assertThatThrownBy(() -> planner.plan(inventory, "00001", config, 1_000, Engine.FFMPEG))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("non-audio");

		config.setAudioPids(List.of(0x1100));
		config.setAudioDownconversions(Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.AC3_640_KBPS_5_1));
		assertThat(planner.plan(inventory, "00001", config, 1_000, Engine.FFMPEG).plannedAudioDownconversions())
				.containsEntry(0x1100, M2tsShrinkConfig.AudioDownconversion.AC3_640_KBPS_5_1);
	}

	@ParameterizedTest
	@EnumSource(value = M2tsShrinkConfig.AudioDownconversion.class, names = { "AC3_640_KBPS_5_1",
			"AC3_192_KBPS_STEREO" })
	void rejectsLpcmAc3ConversionWhileAllowingRetentionAndRemoval(M2tsShrinkConfig.AudioDownconversion mode) {
		var inventory = inventory(20_000, track(0x1011, StreamCodingType.H264_AVC, 30),
				track(0x1100, StreamCodingType.LPCM, 10, 6, 48_000, 4608));
		var config = new M2tsShrinkConfig();
		config.setAudioDownconversions(Map.of(0x1100, mode));
		for (boolean explicitSelection : List.of(false, true)) {
			config.setAudioPids(explicitSelection ? List.of(0x1100) : null);
			assertThatThrownBy(() -> planner.plan(inventory, "00001", config, 30_000, Engine.FFMPEG))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("LPCM-to-AC-3")
					.hasMessageContaining("4352").hasMessageContaining("encoder sample alignment")
					.hasMessageContaining("audioDownconversions").hasMessageContaining("audioPids");
		}
		config.setAudioDownconversions(Map.of());
		assertThat(planner.plan(inventory, "00001", config, 30_000, Engine.FFMPEG).retainedAudioPids())
				.containsExactly(0x1100);
		config.setAudioPids(List.of());
		assertThat(planner.plan(inventory, "00001", config, 30_000, Engine.FFMPEG).removedPids()).contains(0x1100);
	}

	@Test
	void audioDownconversionEstimateIsAppliedBeforeVideoBudgeting() {
		var inventory = inventory(326_400, track(0x1011, StreamCodingType.H264_AVC, 100),
				track(0x1100, StreamCodingType.DTS_HD, 1600, 6, 48_000, 2500));
		M2tsShrinkConfig config = new M2tsShrinkConfig();
		config.setAudioPids(List.of(0x1100));
		config.setAudioDownconversions(Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.AC3_192_KBPS_STEREO));

		var plan = planner.plan(inventory, "00003", config, 300_000, Engine.NVENCC);

		assertThat(plan.exactDroppedTransportBytes()).isZero();
		assertThat(plan.estimatedBytesAfterPidRemoval()).isEqualTo(326_400);
		assertThat(plan.estimatedBytesAfterAudioDownconversion()).isLessThan(plan.estimatedBytesAfterPidRemoval());
		assertThat(plan.audioConversionEstimates().get(0x1100).assumedBitrateKbps()).isEqualTo(192);
		assertThat(plan.decision()).isEqualTo(M2tsShrinkPlan.Decision.AUDIO_CONVERSION_FITS_ESTIMATE);
	}

	@Test
	void trueHdCoreHasDistinctModeAndConservativeEstimate() throws Exception {
		var inventory = inventory(326_400, track(0x1011, StreamCodingType.H264_AVC, 100),
				track(0x1100, StreamCodingType.DOLBY_TRUEHD, 1000, 8, 48_000, 4000),
				track(0x1101, StreamCodingType.DTS_HD, 100, 6, 48_000, 1500));
		var config = JsonMapperFactory.get().readValue("{\"audioDownconversions\":{\"4352\":\"TRUEHD_AC3_CORE\"}}",
				M2tsShrinkConfig.class);
		var mode = M2tsShrinkConfig.AudioDownconversion.TRUEHD_AC3_CORE;
		assertThat(mode.getChannels()).isNull();
		assertThat(mode.getStreamTypeByte()).isEqualTo(0x81);
		var plan = planner.plan(inventory, "00001", config, 300_000, Engine.FFMPEG);
		assertThat(plan.plannedAudioDownconversions()).containsEntry(0x1100, mode);
		assertThat(plan.audioConversionEstimates().get(0x1100).assumedBitrateKbps()).isEqualTo(640);
		assertThat(plan.warnings()).anySatisfy(warning -> assertThat(warning).contains("TrueHD AC-3 core", "640"));
		assertThat(JsonMapperFactory.get().writeValueAsString(config)).contains("TRUEHD_AC3_CORE");
		config.setAudioDownconversions(Map.of(0x1101, mode));
		assertThatThrownBy(() -> config.validate(inventory)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("requires a TrueHD PID");
	}

	@Test
	void rejectsDuplicatePids() {
		var inventory = inventory(10_000, track(0x1011, StreamCodingType.H264_AVC, 30),
				track(0x1100, StreamCodingType.DOLBY_AC3, 10));
		M2tsShrinkConfig config = new M2tsShrinkConfig();
		config.setAudioPids(List.of(0x1100, 0x1100));
		assertThatThrownBy(() -> planner.plan(inventory, "00001", config, 1_000, Engine.FFMPEG))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("duplicate PID");
	}

	@ParameterizedTest
	@CsvSource({ "135735, 999, VIDEO_BITRATE_BELOW_MINIMUM", "135871, 1000, VIDEO_CONVERSION_REQUIRED",
			"136008, 1001, VIDEO_CONVERSION_REQUIRED" })
	void videoFloorIsInclusive(long target, int bitrate, M2tsShrinkPlan.Decision decision) {
		var inventory = oneSecondInventory(track(0x1011, StreamCodingType.H264_AVC, 1000));
		var plan = new M2tsShrinkPlanner(() -> 1000).plan(inventory, "00001", new M2tsShrinkConfig(), target,
				Engine.FFMPEG);

		assertThat(ShrinkBitrateBudget.availableBitrateKbps(inventory, plan, Set.of(0x1011))).isEqualTo(bitrate);
		assertThat(plan.decision()).isEqualTo(decision);
		if (bitrate < 1000) {
			assertThat(plan.warnings()).anySatisfy(warning -> assertThat(warning).contains("999 kbps", "1000 kbps",
					"original", "target may not be met"));
		}
	}

	@ParameterizedTest
	@CsvSource({ "998, VIDEO_CONVERSION_REQUIRED", "999, VIDEO_CONVERSION_REQUIRED",
			"1000, VIDEO_BITRATE_BELOW_MINIMUM", "2000, VIDEO_BITRATE_BELOW_MINIMUM" })
	void configurableThresholdChangesDecision(int minimum, M2tsShrinkPlan.Decision decision) {
		var inventory = oneSecondInventory(track(0x1011, StreamCodingType.H264_AVC, 1000));
		var plan = new M2tsShrinkPlanner(() -> minimum).plan(inventory, "00001", new M2tsShrinkConfig(), 135735,
				Engine.FFMPEG);
		assertThat(plan.decision()).isEqualTo(decision);
	}

	@ParameterizedTest
	@ValueSource(ints = { -1, 0, 40001 })
	void invalidConfiguredThresholdIsRejectedForVideo(int minimum) {
		var inventory = oneSecondInventory(track(0x1011, StreamCodingType.H264_AVC, 1000));
		assertThatThrownBy(() -> new M2tsShrinkPlanner(() -> minimum).plan(inventory, "00001", new M2tsShrinkConfig(),
				135871, Engine.FFMPEG)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("between 1 and 40000");
	}

	@Test
	void zeroOrNegativeVideoCapacityIsAnExplicitSkip() {
		var inventory = oneSecondInventory(track(0x1011, StreamCodingType.H264_AVC, 1000),
				track(0x1100, StreamCodingType.DOLBY_AC3, 100));
		for (long target : List.of(1L, 20_000L)) {
			var plan = new M2tsShrinkPlanner(() -> 1000).plan(inventory, "00001", new M2tsShrinkConfig(), target,
					Engine.FFMPEG);
			assertThat(plan.decision()).isEqualTo(M2tsShrinkPlan.Decision.VIDEO_BITRATE_BELOW_MINIMUM);
			assertThat(plan.retainedAudioPids()).containsExactly(0x1100);
			assertThat(plan.warnings()).anySatisfy(warning -> assertThat(warning).contains("0 kbps", "1000 kbps"));
			assertThat(ShrinkBitrateBudget.availableBitrateKbps(inventory, plan, Set.of(0x1100))).isZero();
			assertThatThrownBy(() -> ShrinkBitrateBudget.calculate(inventory, plan, Set.of(0x1100)))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Target cannot");
		}
	}

	@Test
	void retainedAndConvertedAudioAffectVideoDecision() {
		var inventory = oneSecondInventory(track(0x1011, StreamCodingType.H264_AVC, 1000),
				track(0x1100, StreamCodingType.DTS_HD, 600, 6, 48_000, 2500));
		var retained = new M2tsShrinkConfig();
		var removed = new M2tsShrinkConfig();
		removed.setAudioPids(List.of());
		var converted = new M2tsShrinkConfig();
		converted.setAudioDownconversions(Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.AC3_192_KBPS_STEREO));
		var subject = new M2tsShrinkPlanner(() -> 1000);
		var retainedPlan = subject.plan(inventory, "00001", retained, 250_000, Engine.FFMPEG);
		var removedPlan = subject.plan(inventory, "00001", removed, 250_000, Engine.FFMPEG);
		var convertedPlan = subject.plan(inventory, "00001", converted, 250_000, Engine.FFMPEG);
		assertThat(retainedPlan.decision()).isEqualTo(M2tsShrinkPlan.Decision.VIDEO_BITRATE_BELOW_MINIMUM);
		assertThat(removedPlan.decision()).isEqualTo(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		assertThat(convertedPlan.decision()).isEqualTo(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		assertThat(convertedPlan.audioConversionEstimates().get(0x1100).estimatedTransportBytes())
				.isLessThan(600 * 192L);
		assertThat(ShrinkBitrateBudget.availableBitrateKbps(inventory, retainedPlan, Set.of(0x1100))).isLessThan(1000);
		assertThat(ShrinkBitrateBudget.availableBitrateKbps(inventory, convertedPlan, Set.of(0x1100)))
				.isGreaterThanOrEqualTo(1000);
	}

	@Test
	void audioOnlyAndPidRemovalDoNotConsultVideoThreshold() {
		var inventory = oneSecondInventory(track(0x1011, StreamCodingType.H264_AVC, 1000),
				track(0x1100, StreamCodingType.DTS_HD, 600, 6, 48_000, 2500));
		var subject = new M2tsShrinkPlanner(() -> {
			throw new AssertionError("Video threshold was consulted");
		});
		var removal = new M2tsShrinkConfig();
		removal.setAudioPids(List.of());
		assertThat(subject.plan(inventory, "00001", removal, 2_000_000, Engine.FFMPEG).decision())
				.isEqualTo(M2tsShrinkPlan.Decision.AUDIO_PID_REMOVAL_FITS_ESTIMATE);
		var conversion = new M2tsShrinkConfig();
		conversion.setAudioDownconversions(Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.AC3_192_KBPS_STEREO));
		assertThat(subject.plan(inventory, "00001", conversion, 2_000_000, Engine.FFMPEG).decision())
				.isEqualTo(M2tsShrinkPlan.Decision.AUDIO_CONVERSION_FITS_ESTIMATE);
	}

	@Test
	void malformedVideoBudgetStillFailsInsteadOfSkipping() {
		var negativePackets = inventory(1_000_000, track(0x1011, StreamCodingType.H264_AVC, -1));
		assertThatThrownBy(() -> new M2tsShrinkPlanner(() -> 1000).plan(negativePackets, "00001",
				new M2tsShrinkConfig(), 135871, Engine.FFMPEG)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("packet count");
		var invalidDuration = new M2tsShrinkInventory(Path.of("source.m2ts"), Path.of("source.clpi"), 1_000_000, 0,
				List.of(track(0x1011, StreamCodingType.H264_AVC, 1000)));
		assertThatThrownBy(() -> new M2tsShrinkPlanner(() -> 1000).plan(invalidDuration, "00001",
				new M2tsShrinkConfig(), 135871, Engine.FFMPEG)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("duration");
		assertThatThrownBy(() -> new M2tsShrinkPlanner(() -> 1000).plan(invalidDuration, "00001",
				new M2tsShrinkConfig(), 0, Engine.FFMPEG)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("targetBytes");
	}

	@Test
	void maximumConfiguredFloorAllowsTheCappedVideoRate() {
		var inventory = new M2tsShrinkInventory(Path.of("source.m2ts"), Path.of("source.clpi"), Long.MAX_VALUE, 1,
				List.of(track(0x1011, StreamCodingType.H264_AVC, 1)));
		var plan = new M2tsShrinkPlanner(() -> 40_000).plan(inventory, "00001", new M2tsShrinkConfig(),
				Long.MAX_VALUE / 2, Engine.FFMPEG);
		assertThat(plan.decision()).isEqualTo(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		assertThat(ShrinkBitrateBudget.availableBitrateKbps(inventory, plan, Set.of(0x1011))).isEqualTo(40_000);
	}

	private static M2tsShrinkInventory oneSecondInventory(M2tsShrinkInventory.Track... tracks) {
		return new M2tsShrinkInventory(Path.of("source.m2ts"), Path.of("source.clpi"), 1_000_000, 90_000,
				List.of(tracks));
	}

	private static M2tsShrinkInventory inventory(long bytes, M2tsShrinkInventory.Track... tracks) {
		return new M2tsShrinkInventory(Path.of("source.m2ts"), Path.of("source.clpi"), bytes, 900_000, List.of(tracks));
	}

	private static M2tsShrinkInventory.Track track(int pid, StreamCodingType type, long packets) {
		return new M2tsShrinkInventory.Track(pid, type, "eng", null, packets, type != null && type.isAudio() ? 2 : null,
				type != null && type.isAudio() ? 48_000 : null);
	}

	private static M2tsShrinkInventory.Track track(int pid, StreamCodingType type, long packets, int channels,
			int sampleRate, int bitrate) {
		return new M2tsShrinkInventory.Track(pid, type, "eng", bitrate, packets, channels, sampleRate);
	}
}
