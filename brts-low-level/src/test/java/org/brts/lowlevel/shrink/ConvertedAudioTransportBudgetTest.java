/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/test/java/org/brts/lowlevel/shrink/ConvertedAudioTransportBudgetTest.java' is part of BRTS.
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ConvertedAudioTransportBudgetTest {
	@TempDir
	Path temp;

	@ParameterizedTest
	@CsvSource({ "2012,12,179", "2048,12,143", "1006,6,81", "1024,6,63", "167,1,0", "168,2,183" })
	void dtsRoundsEachFrameIncludingPesHeader(int size, int packets, int unused) throws Exception {
		var estimate = measure(ShrinkVideoBudgetTest.dtsFrames(size, 3));
		assertThat(estimate.codec()).isEqualTo("DTS");
		assertThat(estimate.frames()).isEqualTo(3);
		assertThat(estimate.elementaryBytes()).isEqualTo(3L * size);
		assertThat(estimate.transportBytes()).isEqualTo(3L * packets * 192);
		assertThat(estimate.unusedPayloadBytes()).isEqualTo(3L * unused);
	}

	@ParameterizedTest
	@CsvSource({ "0,20,768,5", "0,36,2560,15", "1,0,138,1", "1,1,140,1", "2,0,192,2" })
	void ac3UsesHeaderFrameSizeInsteadOfAssumingPerfectAlignment(int rate, int code, int size, int packets)
			throws Exception {
		byte[] frame = ac3(rate, code, size);
		var estimate = measure(frame);
		assertThat(estimate.codec()).isEqualTo("AC-3");
		assertThat(estimate.transportBytes()).isEqualTo(packets * 192L);
		assertThat(estimate.unusedPayloadBytes()).isEqualTo(packets * 184L - size - 17);
	}

	@Test
	void varyingSizesAreRoundedIndividually() throws Exception {
		var bytes = new ByteArrayOutputStream();
		bytes.write(ShrinkVideoBudgetTest.dtsFrames(167, 1));
		bytes.write(ShrinkVideoBudgetTest.dtsFrames(169, 1));
		assertThat(measure(bytes.toByteArray()).transportBytes()).isEqualTo(3 * 192);
	}

	@Test
	void littleEndianDtsHasSameStoredSize() throws Exception {
		byte[] bytes = ShrinkVideoBudgetTest.dtsFrames(2048, 2);
		for (int i = 0; i < bytes.length; i += 2) {
			byte value = bytes[i];
			bytes[i] = bytes[i + 1];
			bytes[i + 1] = value;
		}
		assertThat(measure(bytes).transportBytes()).isEqualTo(2 * 12 * 192);
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void packed14BitDtsUsesStoredWordLength(boolean little) throws Exception {
		// 1008 unpacked bytes -> 576 stored 14-bit words -> 1152 bytes.
		byte[] unpacked = ShrinkVideoBudgetTest.dtsFrames(1008, 1);
		byte[] packed = new byte[1152];
		for (int word = 0; word < 576; word++) {
			int value = 0;
			for (int bit = 0; bit < 14; bit++) {
				int index = word * 14 + bit;
				value = (value << 1) | ((unpacked[index / 8] >>> (7 - index % 8)) & 1);
			}
			if (word == 1)
				value |= 0xc000; // canonical packed syncword
			packed[word * 2 + (little ? 1 : 0)] = (byte) (value >>> 8);
			packed[word * 2 + (little ? 0 : 1)] = (byte) value;
		}
		assertThat(measure(packed).transportBytes()).isEqualTo(7 * 192);
	}

	@ParameterizedTest
	@ValueSource(ints = { 0, 1, 15, 16, 999, 1001 })
	void rejectsEmptyTruncatedAndTrailingBytes(int length) throws Exception {
		byte[] bytes = Arrays.copyOf(ShrinkVideoBudgetTest.dtsFrames(1000, 1), length);
		assertThatThrownBy(() -> measure(bytes)).isInstanceOf(IOException.class).hasMessageContaining("audio.bin")
				.hasMessageContaining("byte");
	}

	@Test
	void rejectsInvalidHeadersAndCodecChanges() throws Exception {
		assertThatThrownBy(() -> measure(new byte[100])).isInstanceOf(IOException.class)
				.hasMessageContaining("syncword");
		byte[] invalidAc3 = ac3(3, 0, 128);
		assertThatThrownBy(() -> measure(invalidAc3)).isInstanceOf(IOException.class).hasMessageContaining("AC-3");
		byte[] eac3 = ac3(0, 0, 128);
		eac3[5] = (byte) (16 << 3);
		assertThatThrownBy(() -> measure(eac3)).isInstanceOf(IOException.class).hasMessageContaining("AC-3");
		byte[] badDts = ShrinkVideoBudgetTest.dtsFrames(1000, 1);
		badDts[8] = 0;
		assertThatThrownBy(() -> measure(badDts)).isInstanceOf(IOException.class).hasMessageContaining("DTS");
		var bytes = new ByteArrayOutputStream();
		bytes.write(ShrinkVideoBudgetTest.dtsFrames(1000, 1));
		bytes.write(ac3(0, 0, 128));
		assertThatThrownBy(() -> measure(bytes.toByteArray())).isInstanceOf(IOException.class)
				.hasMessageContaining("codec changed");
	}

	private ConvertedAudioTransportBudget.Estimate measure(byte[] bytes) throws IOException {
		Path file = temp.resolve("audio.bin");
		Files.write(file, bytes);
		return ConvertedAudioTransportBudget.measure(file);
	}

	private static byte[] ac3(int rate, int code, int size) {
		byte[] bytes = new byte[size];
		bytes[0] = 0x0b;
		bytes[1] = 0x77;
		bytes[4] = (byte) (rate << 6 | code);
		bytes[5] = 8 << 3;
		return bytes;
	}
}
