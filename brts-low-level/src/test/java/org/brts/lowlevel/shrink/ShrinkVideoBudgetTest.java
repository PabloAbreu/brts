/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/test/java/org/brts/lowlevel/shrink/ShrinkVideoBudgetTest.java' is part of BRTS.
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

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.brts.common.json.JsonMapperFactory;
import org.brts.common.model.StreamCodingType;
import org.brts.lowlevel.utils.video.VideoConversionParams.Engine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ShrinkVideoBudgetTest {
	@TempDir
	Path temp;

	@Test
	void measuresFilesOnEveryExecutionWithoutChangingDescriptor() throws Exception {
		Path audio = temp.resolve("audio.dts");
		var budget = new ShrinkVideoBudget(1_000_000, 20_000, 90_000, 1920, Map.of(0x1100, audio.toString()));
		String json = JsonMapperFactory.get().writeValueAsString(budget);
		var restored = JsonMapperFactory.get().readValue(json, ShrinkVideoBudget.class);
		assertThatThrownBy(restored::calculate).isInstanceOf(IOException.class).hasMessageContaining("4352");
		Files.write(audio, dtsFrames(1000, 100));
		int first = restored.calculate();
		assertThat(first).isEqualTo(ShrinkBitrateBudget.availableBitrateKbps(1_000_000, 20_000, 90_000,
				BigInteger.valueOf(1920 + 100L * 6 * 192)));
		Files.write(audio, dtsFrames(1000, 50));
		assertThat(restored.calculate()).isGreaterThan(first);
		assertThat(JsonMapperFactory.get().writeValueAsString(restored)).isEqualTo(json);
	}

	@Test
	void lowerDtsCoreSizeRaisesVideoBudgetAndIgnoresRemovedStreams() throws Exception {
		Path audio = temp.resolve("audio.dts");
		Files.write(audio, dtsFrames(1000, 96));
		var inventory = inventory();
		var config = new M2tsShrinkConfig();
		config.setAudioPids(List.of(0x1100));
		config.setSubtitlePids(List.of(0x1200));
		config.setAudioDownconversions(Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.DTS));
		var plan = new M2tsShrinkPlanner().plan(inventory, "00001", config, 1_000_000, Engine.FFMPEG);
		Set<Integer> keep = Set.of(0x1011, 0x1100, 0x1200);
		var budget = ShrinkVideoBudget.create(inventory, plan, keep, Map.of(0x1100, audio.toString()));
		assertThat(budget.fixedNonvideoTransportBytes()).isEqualTo(1920);
		assertThat(budget.calculate()).isGreaterThan(ShrinkBitrateBudget.calculate(inventory, plan, keep));
	}

	@Test
	void belowMinimumEstimateCanRecoverAfterAudioReduction() throws Exception {
		Path audio = temp.resolve("audio.dts");
		Files.write(audio, dtsFrames(1000, 96));
		var config = new M2tsShrinkConfig();
		config.setAudioPids(List.of(0x1100));
		config.setSubtitlePids(List.of(0x1200));
		config.setAudioDownconversions(Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.DTS));
		var plan = new M2tsShrinkPlanner().plan(inventory(), "00001", config, 300_000, Engine.FFMPEG);
		assertThat(plan.decision()).isEqualTo(M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED);
		assertThat(ShrinkBitrateBudget.availableBitrateKbps(inventory(), plan, Set.of(0x1100, 0x1200)))
				.isLessThan(1000);
		assertThat(ShrinkVideoBudget.create(inventory(), plan, Set.of(0x1100, 0x1200), Map.of(0x1100, audio.toString()))
				.calculate()).isGreaterThanOrEqualTo(1000);
	}

	@Test
	void rejectsEmptyAudioSymlinksAndInsufficientBudget() throws Exception {
		Path audio = Files.createFile(temp.resolve("audio.dts"));
		var budget = new ShrinkVideoBudget(100_000, 2000, 90_000, 0, Map.of(0x1100, audio.toString()));
		assertThatThrownBy(budget::calculate).isInstanceOf(IOException.class).hasMessageContaining("empty");
		Files.write(audio, dtsFrames(1000, 100));
		assertThatThrownBy(budget::calculate).isInstanceOf(IOException.class).hasMessageContaining("below minimum");
		Path link = Files.createSymbolicLink(temp.resolve("link.dts"), audio);
		assertThatThrownBy(
				() -> new ShrinkVideoBudget(1_000_000, 20_000, 90_000, 0, Map.of(0x1100, link.toString())).calculate())
				.isInstanceOf(IOException.class);
	}

	@Test
	void sumsMultipleMeasuredStreamsAndPreservesPeakCapWithoutOverflow() throws Exception {
		Path first = temp.resolve("first.dts"), second = temp.resolve("second.dts");
		Files.write(first, dtsFrames(1000, 96));
		Files.write(second, dtsFrames(2000, 96));
		var files = Map.of(0x1100, first.toString(), 0x1101, second.toString());
		var budget = new ShrinkVideoBudget(1_000_000, 20_000, 90_000, 1920, files);
		long retained = 1920 + 96L * (6 + 11) * 192;
		assertThat(budget.calculate()).isEqualTo(
				ShrinkBitrateBudget.availableBitrateKbps(1_000_000, 20_000, 90_000, BigInteger.valueOf(retained)));
		assertThat(new ShrinkVideoBudget(Long.MAX_VALUE, 0, 90_000, 1920, files).calculate()).isEqualTo(40_000);
	}

	@Test
	void copiedAudioUsesSourcePacketsWhileConvertedAudioUsesFrames() throws Exception {
		Path audio = temp.resolve("audio.dts");
		Files.write(audio, dtsFrames(2012, 20));
		var config = new M2tsShrinkConfig();
		config.setAudioDownconversions(Map.of(0x1100, M2tsShrinkConfig.AudioDownconversion.DTS));
		var inventory = inventory();
		var plan = new M2tsShrinkPlanner().plan(inventory, "00001", config, 1_000_000, Engine.FFMPEG);
		var budget = ShrinkVideoBudget.create(inventory, plan, Set.of(0x1011, 0x1100, 0x1101, 0x1200),
				Map.of(0x1100, audio.toString()));
		assertThat(budget.fixedNonvideoTransportBytes()).isEqualTo(110L * 192);
		assertThat(budget.calculate()).isEqualTo(ShrinkBitrateBudget.availableBitrateKbps(1_000_000, 20_000, 90_000,
				BigInteger.valueOf((110L + 20 * 12) * 192)));
	}

	/** Framing fixture: 512 samples at 48 kHz, arbitrary payload (not a decodable/CRC-checked stream). */
	static byte[] dtsFrames(int size, int count) {
		byte[] bytes = new byte[size * count];
		for (int offset = 0; offset < bytes.length; offset += size) {
			bytes[offset] = 0x7f;
			bytes[offset + 1] = (byte) 0xfe;
			bytes[offset + 2] = (byte) 0x80;
			bytes[offset + 3] = 1;
			bytes[offset + 5] = (byte) (15 << 2 | (size - 1) >>> 12);
			bytes[offset + 6] = (byte) ((size - 1) >>> 4);
			bytes[offset + 7] = (byte) ((size - 1) << 4);
			bytes[offset + 8] = 13 << 2;
		}
		return bytes;
	}

	private M2tsShrinkInventory inventory() {
		return new M2tsShrinkInventory(temp.resolve("00001.m2ts"), temp.resolve("00001.clpi"), 2_000_000, 90_000,
				List.of(new M2tsShrinkInventory.Track(0x1011, StreamCodingType.H264_AVC, null, null, 8000),
						new M2tsShrinkInventory.Track(0x1100, StreamCodingType.DTS_HD_MASTER_AUDIO, "eng", null, 2000),
						new M2tsShrinkInventory.Track(0x1101, StreamCodingType.DTS, "fra", null, 100),
						new M2tsShrinkInventory.Track(0x1200, StreamCodingType.PRESENTATION_GRAPHICS, "eng", null,
								10)));
	}
}
