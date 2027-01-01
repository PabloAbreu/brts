/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/test/java/org/brts/common/m2ts/BlurayLpcmInspectorTest.java' is part of BRTS.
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
package org.brts.common.m2ts;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.brts.common.m2ts.BlurayLpcmInspector.Channel;
import org.brts.common.m2ts.BlurayLpcmInspector.Layout;
import org.brts.common.m2ts.model.M2tsTimingManifest.PesTiming;
import org.brts.common.m2ts.model.M2tsTimingManifest.StreamTiming;
import org.brts.common.model.StreamCodingType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BlurayLpcmInspectorTest {
	private static final int PID = 0x1100;
	@TempDir
	Path temp;

	@Test
	void allFfmpegAssignmentsRatesAndDepthsUseEvenCodedChannels() throws Exception {
		// FFmpeg pcm-bluray.c and channel_layout.h: source order after mapping its masks.
		int[] assignments = { 1, 3, 4, 5, 6, 7, 8, 9, 10, 11 };
		List<List<Channel>> orders = List.of(List.of(Channel.MONO), List.of(Channel.LEFT, Channel.RIGHT),
				List.of(Channel.LEFT, Channel.RIGHT, Channel.CENTER),
				List.of(Channel.LEFT, Channel.RIGHT, Channel.BACK_CENTER),
				List.of(Channel.LEFT, Channel.RIGHT, Channel.CENTER, Channel.BACK_CENTER),
				List.of(Channel.LEFT, Channel.RIGHT, Channel.SIDE_LEFT, Channel.SIDE_RIGHT),
				List.of(Channel.LEFT, Channel.RIGHT, Channel.CENTER, Channel.SIDE_LEFT, Channel.SIDE_RIGHT),
				List.of(Channel.LEFT, Channel.RIGHT, Channel.CENTER, Channel.SIDE_LEFT, Channel.SIDE_RIGHT,
						Channel.LFE),
				List.of(Channel.LEFT, Channel.RIGHT, Channel.CENTER, Channel.SIDE_LEFT, Channel.BACK_LEFT,
						Channel.BACK_RIGHT, Channel.SIDE_RIGHT),
				List.of(Channel.LEFT, Channel.RIGHT, Channel.CENTER, Channel.SIDE_LEFT, Channel.BACK_LEFT,
						Channel.BACK_RIGHT, Channel.SIDE_RIGHT, Channel.LFE));
		int[] coded = { 2, 2, 4, 4, 4, 4, 6, 6, 8, 8 };
		int[] rates = { 48_000, 96_000, 192_000 };
		int[] codes = { 1, 4, 5 };
		Layout[] layouts = Layout.values();
		assertEquals(assignments.length, layouts.length);
		for (int n = 0; n < assignments.length; n++) {
			Layout layout = layouts[n];
			assertEquals(assignments[n], layout.assignment());
			assertEquals(orders.get(n), layout.sourceOrder());
			assertEquals(coded[n], layout.codedChannels());
			for (int r = 0; r < rates.length; r++) {
				for (int bits : new int[] { 16, 20, 24 }) {
					byte[] bytes = packet(assignments[n], codes[r], (bits - 12) / 4,
							coded[n] * (bits == 16 ? 2 : 3) * 7);
					Path es = write(bytes);
					var result = BlurayLpcmInspector.inspect(es, timing(List.of(pes(0, 0, 123L, null)), 123L, null));
					assertEquals(layout, result.format().layout());
					assertEquals(orders.get(n).size(), result.format().channels());
					assertEquals(coded[n], result.format().codedChannels());
					assertEquals(rates[r], result.format().sampleRateHz());
					assertEquals(bits, result.format().bitsPerSample());
					assertEquals(7, result.sampleCount());
					assertEquals(7L * 90_000 / rates[r], result.duration90k());
					assertEquals(7L * 90_000 % rates[r], result.duration90kRemainder());
					assertArrayEquals(bytes, Files.readAllBytes(es));
				}
			}
		}
	}

	@Test
	void twentyBitCountingIsStructuralOnlyAndUsesThreeByteContainers() throws Exception {
		// tsMuxeR interprets depth code 2 as 20 meaningful bits stored in three bytes.
		// Deliberately nonzero low nibbles: the inspector does not validate sample padding.
		byte[] bytes = { 0, 12, 0x31, (byte) 0x80, 0x12, 0x34, 0x5f, 0x67, (byte) 0x89, (byte) 0xab, (byte) 0xcd,
				(byte) 0xef, 0x01, 0x23, 0x45, 0x67 };
		Path es = write(bytes);
		var result = BlurayLpcmInspector.inspectPacket(es, 0, bytes.length, PID);
		assertEquals(20, result.format().bitsPerSample());
		assertEquals(3, result.format().bytesPerSample());
		assertEquals(2, result.samples());
	}

	@Test
	void encoderHeaderLiteralsAndNonFormatFlags() throws Exception {
		// FFmpeg pcm-bluray encoder: 240 stereo samples, 16-bit, 48 kHz.
		byte[] first = new byte[964];
		first[0] = 0x03;
		first[1] = (byte) 0xc0;
		first[2] = 0x31;
		first[3] = 0x60; // depth code 1 plus tsMuxeR's first-frame flag
		byte[] second = first.clone();
		second[3] = 0x40;
		Path es = write(join(first, second));
		var result = BlurayLpcmInspector.inspect(es,
				timing(List.of(pes(0, 0, 0L, null), pes(1, first.length, 450L, null)), 0L, null));
		assertEquals(480, result.sampleCount());
		assertEquals(900, result.duration90k());
	}

	@Test
	void validatesCumulativeFractionalClockAndUnwrappedWrapEpoch() throws Exception {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		List<PesTiming> anchors = new ArrayList<>();
		long start = (1L << 33) - 2;
		long samples = 0;
		for (int i = 0; i < 12; i++) {
			int count = i % 3 + 1;
			anchors.add(pes(i, bytes.size(), i == 4 ? null : start + samples * 90_000 / 192_000, null));
			bytes.write(packet(3, 5, 1, count * 4));
			samples += count;
		}
		Path es = write(bytes.toByteArray());
		var result = BlurayLpcmInspector.inspect(es, timing(anchors, start, null));
		assertEquals(samples, result.sampleCount());
		assertEquals(12, result.packetCount());
		assertEquals(samples * 90_000 / 192_000, result.duration90k());
		List<PesTiming> bad = new ArrayList<>(anchors);
		PesTiming old = bad.get(8);
		bad.set(8, pes(old.packetIndex(), old.outputOffset(), old.pts90k() + 2, null));
		assertFailure(es, timing(bad, start, null), "sample clock");
		bad.set(8, pes(old.packetIndex(), old.outputOffset(), old.pts90k() % (1L << 33), null));
		assertFailure(es, timing(bad, start, null), "sample clock");
	}

	@Test
	void acceptsConsistentFractionalPhaseButRejectsImpossibleCombinations() throws Exception {
		byte[] oneSample = packet(3, 5, 1, 4);
		Path es = write(join(join(oneSample, oneSample), oneSample));
		// 192 kHz gives 15/32 ticks per sample. A 150000/192000 tick phase
		// rounds both the first and second elapsed durations up.
		var rounded = timing(List.of(pes(0, 0, -100L, null), pes(1, 8, -99L, null), pes(2, 16, -99L, null)), -100L,
				null);
		assertEquals(3, BlurayLpcmInspector.inspect(es, rounded).sampleCount());
		// Each timestamp is individually floor/ceiling, but the first needs a high
		// phase and the second a low phase; no continuous sample clock can do both.
		var impossible = timing(List.of(pes(0, 0, -100L, null), pes(1, 8, -99L, null), pes(2, 16, -100L, null)), -100L,
				null);
		assertFailure(es, impossible, "rounding");
		var integralOffByOne = timing(List.of(pes(0, 0, 0L, null), pes(1, 8, 2L, null), pes(2, 16, null, null)), 0L,
				null);
		assertFailure(es, integralOffByOne, "sample clock");
	}

	@Test
	void acceptsEveryFractionalClockPhaseAtEachSupportedRate() throws Exception {
		int[] codes = { 1, 4, 5 };
		int[] rates = { 48_000, 96_000, 192_000 };
		for (int r = 0; r < rates.length; r++) {
			ByteArrayOutputStream bytes = new ByteArrayOutputStream();
			for (int i = 0; i < 32; i++)
				bytes.write(packet(3, codes[r], 1, 4));
			Path es = write(bytes.toByteArray());
			// 192 kHz has the finest fractional grid, 1/32 tick; it includes
			// every distinct rounding pattern of all three supported rates.
			for (int phase = 0; phase < 32; phase++) {
				List<PesTiming> anchors = new ArrayList<>();
				for (int i = 0; i < 32; i++) {
					long pts = 100 + (i * 90_000L + phase * (rates[r] / 32L)) / rates[r];
					anchors.add(pes(i, i * 8L, pts, null));
				}
				assertEquals(32, BlurayLpcmInspector.inspect(es, timing(anchors, 100L, null)).sampleCount());
			}
		}
	}

	@Test
	void packetDiscoveryRequiresExactKnownBoundary() throws Exception {
		byte[] a = packet(1, 1, 3, 12);
		byte[] b = packet(1, 1, 3, 18);
		Path es = write(join(a, b));
		var packet = BlurayLpcmInspector.inspectPacket(es, a.length, a.length + b.length, PID);
		assertEquals(3, packet.samples());
		assertEquals(1, packet.format().channels());
		assertEquals(2, packet.format().codedChannels());
		assertThrows(IOException.class, () -> BlurayLpcmInspector.inspectPacket(es, 0, a.length + b.length, PID));
		assertThrows(IOException.class, () -> BlurayLpcmInspector.inspectPacket(es, -1, a.length, PID));
		assertThrows(IOException.class, () -> BlurayLpcmInspector.inspectPacket(es, 0, 3, PID));
		assertThrows(IOException.class, () -> BlurayLpcmInspector.inspectPacket(es, 0, 1000, PID));
	}

	@Test
	void lengthFieldExcludesHeaderAndAcceptsLargestAlignedPayload() throws Exception {
		// 0xfffc is the largest field value divisible by a four-byte stereo sample frame.
		// This tests the bounded header parser, not the smaller MPEG PES transport limit.
		byte[] bytes = packet(3, 1, 1, 65_532);
		Path es = write(bytes);
		var result = BlurayLpcmInspector.inspectPacket(es, 0, 65_536, PID);
		assertEquals(65_532, result.payloadBytes());
		assertEquals(16_383, result.samples());
		assertThrows(IOException.class, () -> BlurayLpcmInspector.inspectPacket(es, 0, 65_535, PID));
		assertThrows(IOException.class, () -> BlurayLpcmInspector.inspectPacket(es, 0, 65_537, PID));
	}

	@Test
	void integralClockDoesNotPermitAOneTickError() throws Exception {
		byte[] first = packet(3, 1, 1, 16); // four samples = exactly 7.5 ticks at 48 kHz
		byte[] second = packet(3, 1, 1, 16);
		byte[] third = packet(3, 1, 1, 4);
		Path es = write(join(join(first, second), third));
		var valid = timing(List.of(pes(0, 0, 10L, null), pes(1, first.length, 18L, null),
				pes(2, first.length + second.length, 25L, null)), 10L, null);
		assertEquals(9, BlurayLpcmInspector.inspect(es, valid).sampleCount());
		var invalid = timing(List.of(pes(0, 0, 10L, null), pes(1, first.length, 18L, null),
				pes(2, first.length + second.length, 26L, null)), 10L, null);
		assertFailure(es, invalid, "sample clock");
	}

	@Test
	void rejectsReservedCodes() throws Exception {
		for (int assignment : new int[] { 0, 2, 12, 13, 14, 15 })
			assertPacketFailure(packet(assignment, 1, 1, 4), "assignment");
		for (int rate : new int[] { 0, 2, 3, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15 })
			assertPacketFailure(packet(3, rate, 1, 4), "rate");
		assertPacketFailure(packet(3, 1, 0, 4), "depth");
		assertPacketFailure(packet(3, 1, 2, 4), "aligned");
	}

	@Test
	void rejectsTruncationExtraBytesAndUnalignedSamples() throws Exception {
		byte[] good = packet(3, 1, 1, 8);
		assertPacketFailure(Arrays.copyOf(good, 3), "header");
		assertPacketFailure(Arrays.copyOf(good, good.length - 1), "length");
		assertPacketFailure(Arrays.copyOf(good, good.length + 1), "length");
		assertPacketFailure(packet(3, 1, 1, 0), "length");
		assertPacketFailure(packet(1, 1, 3, 9), "aligned");
		byte[] wrongLength = good.clone();
		wrongLength[1]--;
		assertPacketFailure(wrongLength, "length");
	}

	@Test
	void rejectsChangingFormatsAndAmbiguousPesExtents() throws Exception {
		byte[] first = packet(3, 1, 1, 8);
		for (byte[] next : List.of(packet(4, 1, 1, 8), packet(3, 4, 1, 8), packet(3, 1, 3, 12))) {
			Path es = write(join(first, next));
			assertFailure(es, timing(List.of(pes(0, 0, 100L, null), pes(1, first.length, null, null)), 100L, null),
					"format changed");
		}
		Path es = write(join(first, first));
		assertFailure(es, timing(List.of(pes(0, 0, 100L, null)), 100L, null), "length");
		assertFailure(es, timing(List.of(pes(0, 0, 100L, null), pes(1, first.length - 1, null, null)), 100L, null),
				"length");
		assertFailure(es, timing(List.of(pes(0, 0, 100L, null), pes(1, 0, null, null)), 100L, null), "extent");
		assertFailure(es, timing(List.of(pes(0, 0, 100L, null), pes(0, first.length, null, null)), 100L, null),
				"packet index");
		assertFailure(es, timing(List.of(pes(0, 0, 100L, null), pes(1, 999, null, null)), 100L, null), "extent");
	}

	@Test
	void rejectsMissingOrInconsistentTimestampsAndOverflow() throws Exception {
		byte[] p = packet(3, 1, 1, 8);
		Path es = write(join(p, p));
		assertFailure(es, timing(List.of(pes(0, 0, null, null)), null, null), "anchor");
		assertFailure(es, timing(List.of(pes(0, 0, 100L, null)), 101L, null), "anchor");
		assertFailure(es, timing(List.of(pes(0, 0, 100L, 99L), pes(1, p.length, 103L, null)), 100L, 99L), "DTS");
		assertFailure(es, timing(List.of(pes(0, 0, 100L, null), pes(1, p.length, null, 103L)), 100L, 103L), "DTS");
		assertFailure(es, timing(List.of(pes(0, 0, 100L, 100L), pes(1, p.length, 103L, null)), 100L, null),
				"first DTS");
		assertFailure(es,
				timing(List.of(pes(0, 0, Long.MAX_VALUE, null), pes(1, p.length, null, null)), Long.MAX_VALUE, null),
				"overflow");
		var ok = timing(List.of(pes(0, 0, 100L, 100L), pes(1, p.length, 103L, 103L)), 100L, 100L);
		assertEquals(4, BlurayLpcmInspector.inspect(es, ok).sampleCount());
		var laterDts = timing(List.of(pes(0, 0, 100L, null), pes(1, p.length, 103L, 103L)), 100L, 103L);
		assertEquals(4, BlurayLpcmInspector.inspect(es, laterDts).sampleCount());
		var wrongCodec = new StreamTiming(PID, "audio.bin", StreamCodingType.DOLBY_AC3, 100L, null,
				List.of(pes(0, 0, 100L, null)), List.of());
		assertFailure(es, wrongCodec, "non-LPCM");
	}

	private void assertPacketFailure(byte[] bytes, String message) throws Exception {
		Path es = write(bytes);
		IOException ex = assertThrows(IOException.class,
				() -> BlurayLpcmInspector.inspectPacket(es, 0, bytes.length, PID));
		assertTrue(ex.getMessage().contains(message), ex.getMessage());
		assertTrue(ex.getMessage().contains("PID " + PID), ex.getMessage());
	}

	private void assertFailure(Path es, StreamTiming timing, String message) {
		IOException ex = assertThrows(IOException.class, () -> BlurayLpcmInspector.inspect(es, timing));
		assertTrue(ex.getMessage().contains(message), ex.getMessage());
		assertTrue(ex.getMessage().contains("PID " + PID), ex.getMessage());
	}

	private Path write(byte[] bytes) throws IOException {
		Path file = temp.resolve("audio.bin");
		return Files.write(file, bytes);
	}

	private static byte[] packet(int assignment, int rate, int depth, int bytes) {
		byte[] p = new byte[bytes + 4];
		p[0] = (byte) (bytes >>> 8);
		p[1] = (byte) bytes;
		p[2] = (byte) ((assignment << 4) | rate);
		p[3] = (byte) (depth << 6);
		return p;
	}

	private static byte[] join(byte[] a, byte[] b) {
		byte[] out = Arrays.copyOf(a, a.length + b.length);
		System.arraycopy(b, 0, out, a.length, b.length);
		return out;
	}

	private static PesTiming pes(long index, long offset, Long pts, Long dts) {
		return new PesTiming(index, offset, pts, dts);
	}

	private static StreamTiming timing(List<PesTiming> pes, Long firstPts, Long firstDts) {
		return new StreamTiming(PID, "audio.bin", StreamCodingType.LPCM, firstPts, firstDts, pes, List.of());
	}
}
