/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/test/java/org/brts/lowlevel/shrink/MplsShrinkFilterAudioTest.java' is part of BRTS.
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

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;

import org.brts.lowlevel.shrink.MplsShrinkFilter.AudioAttributes;
import org.junit.jupiter.api.Test;

class MplsShrinkFilterAudioTest {

	private static final AudioAttributes AC3 = new AudioAttributes((byte) 0x81, 3, 1);
	private static final AudioAttributes DTS = new AudioAttributes((byte) 0x82, 6, 4);

	@Test
	void changesOnlyCodecAndNibblesAndPreservesLanguageAndUnknownBytes() throws Exception {
		byte[] source = fixture(false, false, 3, 5, audio(1, 0x1100, 0x86, 0x61));
		byte[] before = source.clone();
		byte[] expected = source.clone();
		int attr = stn(source) + 16 + 4;
		expected[attr + 1] = (byte) 0x81;
		expected[attr + 2] = 0x31;
		assertArrayEquals(expected, filter(source, Map.of("00001", Map.of(0x1100, AC3))));
		assertArrayEquals(before, source);
		assertArrayEquals("eng".getBytes(StandardCharsets.US_ASCII), Arrays.copyOfRange(expected, attr + 3, attr + 6));
		assertArrayEquals(source, MplsShrinkFilter.filter(source, Map.of(), false));
		assertArrayEquals(source, filter(source, Map.of("99999", Map.of(0x1100, AC3))));
	}

	@Test
	void changesRateAndLayoutIndependentlyAndAllowsNoOp() throws Exception {
		byte[] source = fixture(false, false, 3, 5, audio(1, 0x1100, 0x82, 0x61));
		int attr = stn(source) + 20;
		byte[] rate = filter(source, Map.of("00001", Map.of(0x1100, DTS)));
		assertEquals(0x64, rate[attr + 2] & 255);
		byte[] layout = filter(source, Map.of("00001", Map.of(0x1100, new AudioAttributes((byte) 0x82, 3, 1))));
		assertEquals(0x31, layout[attr + 2] & 255);
		assertArrayEquals(source,
				filter(source, Map.of("00001", Map.of(0x1100, new AudioAttributes((byte) 0x82, 6, 1)))));
	}

	@Test
	void combinesFilteringAndDolbyVisionRemovalWithAudioRewrite() throws Exception {
		byte[] source = fixture(false, true, 3, 5, audio(1, 0x1100, 0x86, 0x61), audio(1, 0x1101, 0x81, 0x31));
		byte[] filtered = MplsShrinkFilter.filter(source, Map.of("00001", Set.of(0x1101)), true,
				Map.of("00001", Map.of(0x1101, DTS)));
		int stn = stn(filtered);
		assertEquals(1, filtered[stn + 5]);
		assertEquals(0, filtered[stn + 11]);
		assertEquals(0, u16(filtered, u32(filtered, 8) + 8));
		assertEquals(0x1101, u16(filtered, stn + 18));
		assertEquals(0x82, filtered[stn + 21] & 255);
		assertEquals(0x64, filtered[stn + 22] & 255);
		assertArrayEquals(Arrays.copyOfRange(source, u32(source, 12), source.length),
				Arrays.copyOfRange(filtered, u32(filtered, 12), filtered.length));
	}

	@Test
	void rejectsMissingAmbiguousRemovedOutOfMuxAndSecondaryTargets() throws Exception {
		byte[] source = fixture(false, false, 3, 5, audio(1, 0x1100, 0x86, 0x61));
		assertUnsafe(source, Map.of("00001", Map.of(0x1101, AC3)), "missing or ambiguous");
		byte[] duplicate = fixture(false, false, 3, 5, audio(1, 0x1100, 0x86, 0x61), audio(1, 0x1100, 0x81, 0x31));
		assertUnsafe(duplicate, Map.of("00001", Map.of(0x1100, AC3)), "missing or ambiguous");
		assertThrows(IllegalArgumentException.class, () -> MplsShrinkFilter.filter(source, Map.of("00001", Set.of()),
				false, Map.of("00001", Map.of(0x1100, AC3))));
		byte[] external = fixture(false, false, 3, 5, audio(2, 0x1100, 0x86, 0x61));
		assertUnsafe(external, Map.of("00001", Map.of(0x1100, AC3)), "not primary in-mux audio");
		byte[] secondary = fixture(false, false, 3, 5, audio(1, 0x1100, 0x86, 0x61));
		int stn = stn(secondary);
		secondary[stn + 5] = 0;
		secondary[stn + 8] = 1;
		// Secondary streams require their trailing reference-count bytes.
		byte[] withRefs = insert(secondary, stn + 16 + audio(1, 0x1100, 0x86, 0x61).length, new byte[] { 0, 0 });
		grow(withRefs, secondary, 2);
		assertUnsafe(withRefs, Map.of("00001", Map.of(0x1100, AC3)), "not primary in-mux audio");
	}

	@Test
	void rejectsInvalidInputAndSourceAttributes() throws Exception {
		for (int[] invalid : new int[][] { { 0x24, 3, 1 }, { 0x81, 0, 1 }, { 0x81, 3, 0 }, { 0x81, 16, 1 },
				{ 0x81, 3, 16 } })
			assertThrows(IllegalArgumentException.class,
					() -> new AudioAttributes((byte) invalid[0], invalid[1], invalid[2]));
		byte[] source = fixture(false, false, 3, 5, audio(1, 0x1100, 0x86, 0x61));
		byte[] unsupported = source.clone();
		unsupported[stn(source) + 21] = 0x24;
		assertUnsafe(unsupported, Map.of("00001", Map.of(0x1100, AC3)), "unsupported audio attributes");
		byte[] truncated = source.clone();
		truncated[stn(source) + 20] = 1;
		assertThrows(IllegalArgumentException.class, () -> filter(truncated, Map.of("00001", Map.of(0x1100, AC3))));
		assertThrows(IllegalArgumentException.class, () -> filter(source, Map.of("bad", Map.of(0x1100, AC3))));
		assertThrows(IllegalArgumentException.class, () -> filter(source, Map.of("00001", Map.of(0x2000, AC3))));
	}

	@Test
	void sharedMultiAngleStnRequiresIdenticalEffectiveAttributesForPartialSuccess() throws Exception {
		byte[] source = fixture(true, false, 3, 5, audio(1, 0x1100, 0x86, 0x61));
		Map<Integer, AudioAttributes> changed = Map.of(0x1100, AC3);
		assertUnsafe(source, Map.of("00001", changed), "differing multi-angle");
		assertUnsafe(source, Map.of("00001", changed, "00002", Map.of(0x1100, DTS)), "differing multi-angle");
		byte[] result = filter(source, Map.of("00001", changed, "00002", changed));
		assertEquals(0x81, result[stn(result) + 21] & 255);
		IllegalArgumentException preflight = assertThrows(IllegalArgumentException.class, () -> MplsShrinkFilter
				.preflightAudioUpdates(source, Map.of(), false, Map.of("00001", changed, "00002", changed)));
		assertTrue(preflight.getMessage().contains("partial audio success"));
		AudioAttributes original = new AudioAttributes((byte) 0x86, 6, 1);
		assertArrayEquals(source, filter(source, Map.of("00001", Map.of(0x1100, original))));
		assertDoesNotThrow(() -> MplsShrinkFilter.preflightAudioUpdates(source, Map.of(), false,
				Map.of("00001", Map.of(0x1100, original), "00002", Map.of(0x1100, original))));
	}

	@Test
	void dynamicCoreLayoutIsDeferredButActualAnglesMustMatch() throws Exception {
		byte[] source = fixture(true, false, 3, 5, audio(1, 0x1100, 0x81, 0x31));
		AudioAttributes estimate = new AudioAttributes((byte) 0x81, 6, 1);
		Map<String, Map<Integer, AudioAttributes>> updates = Map.of("00001", Map.of(0x1100, estimate));
		Map<String, Set<Integer>> dynamic = Map.of("00001", Set.of(0x1100));
		assertThrows(IllegalArgumentException.class,
				() -> MplsShrinkFilter.preflightAudioUpdates(source, Map.of(), false, updates));
		assertDoesNotThrow(() -> MplsShrinkFilter.preflightAudioUpdates(source, Map.of(), false, updates, dynamic));
		assertUnsafe(source, updates, "differing multi-angle");
		assertDoesNotThrow(() -> filter(source, Map.of("00001", Map.of(0x1100, AC3))));
		AudioAttributes wrongCodec = new AudioAttributes((byte) 0x82, 6, 1);
		assertThrows(IllegalArgumentException.class, () -> MplsShrinkFilter.preflightAudioUpdates(source, Map.of(),
				false, Map.of("00001", Map.of(0x1100, wrongCodec)), dynamic));
	}

	@Test
	void rewritesEveryOccurrenceAndValidatesEachItem() throws Exception {
		byte[] source = fixture(false, false, 3, 5, audio(1, 0x1100, 0x86, 0x61));
		int pl = u32(source, 8), item = pl + 10, end = item + 2 + u16(source, item);
		byte[] repeated = insert(source, end, Arrays.copyOfRange(source, item, end));
		int size = end - item;
		put16(repeated, pl + 6, 2);
		put32(repeated, pl, u32(source, pl) + size);
		put32(repeated, 12, u32(source, 12) + size);
		put32(repeated, 16, u32(source, 16) + size);
		byte[] result = filter(repeated, Map.of("00001", Map.of(0x1100, AC3)));
		assertEquals(0x81, result[stn(source) + 21] & 255);
		assertEquals(0x81, result[stn(source) + size + 21] & 255);
		put16(repeated, stn(source) + size + 18, 0x1101);
		assertUnsafe(repeated, Map.of("00001", Map.of(0x1100, AC3)), "missing or ambiguous");
	}

	@Test
	void primaryAndBackupAreValidatedAndRewrittenIndependently() throws Exception {
		byte[] primary = fixture(false, false, 3, 5, audio(1, 0x1100, 0x86, 0x61));
		byte[] backup = primary.clone();
		backup[25] = 0x55;
		int format = stn(backup) + 22;
		backup[format] = 0x64;
		Map<String, Map<Integer, AudioAttributes>> updates = Map.of("00001", Map.of(0x1100, AC3));
		MplsShrinkFilter.preflightAudioUpdates(primary, Map.of(), false, updates);
		MplsShrinkFilter.preflightAudioUpdates(backup, Map.of(), false, updates);
		byte[] primaryResult = filter(primary, updates), backupResult = filter(backup, updates);
		assertEquals(0, primaryResult[25]);
		assertEquals(0x55, backupResult[25]);
		assertEquals(0x31, primaryResult[format]);
		assertEquals(0x31, backupResult[format]);
		backup[format] = 0;
		assertUnsafe(backup, updates, "unsupported audio attributes");
	}

	@Test
	void unknownExtensionsAndOpaqueTailsAreRejectedOnlyWhenChanged() throws Exception {
		byte[] source = fixture(false, false, 2, 2, audio(1, 0x1100, 0x86, 0x61));
		assertArrayEquals(source,
				filter(source, Map.of("00001", Map.of(0x1100, new AudioAttributes((byte) 0x86, 6, 1)))));
		assertUnsafe(source, Map.of("00001", Map.of(0x1100, AC3)), "unsupported extension");
		byte[] clean = fixture(false, false, 3, 5, audio(1, 0x1100, 0x86, 0x61));
		int item = u32(clean, 8) + 10, end = item + 2 + u16(clean, item);
		byte[] opaque = insert(clean, end, new byte[] { 0x55 });
		put16(opaque, item, u16(clean, item) + 1);
		put32(opaque, u32(clean, 8), u32(clean, u32(clean, 8)) + 1);
		put32(opaque, 12, u32(clean, 12) + 1);
		put32(opaque, 16, u32(clean, 16) + 1);
		assertArrayEquals(opaque, MplsShrinkFilter.filter(opaque, Map.of(), false));
		assertUnsafe(opaque, Map.of("00001", Map.of(0x1100, AC3)), "trailing data");
	}

	private static byte[] filter(byte[] source, Map<String, Map<Integer, AudioAttributes>> updates) {
		return MplsShrinkFilter.filter(source, Map.of(), false, updates);
	}

	private static void assertUnsafe(byte[] source, Map<String, Map<Integer, AudioAttributes>> updates,
			String message) {
		byte[] before = source.clone();
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> filter(source, updates));
		assertTrue(e.getMessage().contains(message), e.getMessage());
		assertArrayEquals(before, source);
	}

	private static byte[] fixture(boolean angles, boolean dv, int ext1, int ext2, byte[]... audio) throws IOException {
		byte[] stn = block16(out -> {
			out.writeShort(0x3344);
			out.write(new byte[] { 0, (byte) audio.length, 0, 0, 0, 0, 0, (byte) (dv ? 1 : 0) });
			out.writeInt(0x01020304);
			for (byte[] stream : audio)
				out.write(stream);
			if (dv)
				out.write(new byte[] { 4, 4, 0, 0x10, 0x15, 1, 0x24 });
		});
		byte[] item = block16(out -> {
			out.writeBytes("00001M2TS");
			out.writeShort(angles ? 0x0011 : 1);
			out.writeByte(7);
			out.writeInt(123);
			out.writeInt(456);
			out.writeLong(0x0102030405060708L);
			out.writeInt(0x11223344);
			if (angles) {
				out.writeByte(2);
				out.writeByte(0x43);
				out.writeBytes("00002M2TS");
				out.writeByte(9);
			}
			out.write(stn);
		});
		byte[] playlist = block32(out -> {
			out.writeShort(0x1234);
			out.writeShort(1);
			out.writeShort(dv ? 1 : 0);
			out.write(item);
			if (dv)
				out.write(block32(o -> o.write(new byte[] { 0, 10, 0, 0, 0, 0 })));
		});
		byte[] marks = block32(out -> out.writeShort(0));
		byte[] metadata = block32(out -> out.writeInt(0));
		byte[] ext = block32(out -> {
			out.writeInt(24);
			out.write(new byte[3]);
			out.writeByte(1);
			out.writeShort(ext1);
			out.writeShort(ext2);
			out.writeInt(24);
			out.writeInt(metadata.length);
			out.write(metadata);
		});
		return bytes(out -> {
			out.writeBytes("MPLS0300");
			out.writeInt(58);
			out.writeInt(58 + playlist.length);
			out.writeInt(58 + playlist.length + marks.length);
			out.write(new byte[20]);
			out.writeInt(14);
			out.write(new byte[14]);
			out.write(playlist);
			out.write(marks);
			out.write(ext);
		});
	}

	private static byte[] audio(int type, int pid, int codec, int format) throws IOException {
		return bytes(out -> {
			out.writeByte(type == 2 ? 5 : 3);
			out.writeByte(type);
			if (type == 2)
				out.writeShort(0);
			out.writeShort(pid);
			out.writeByte(7);
			out.writeByte(codec);
			out.writeByte(format);
			out.writeBytes("eng");
			out.writeShort(0xabcd);
		});
	}

	private static int stn(byte[] b) {
		int item = u32(b, 8) + 10;
		return item + 34 + ((b[item + 12] & 0x10) != 0 ? 12 : 0);
	}

	private static void grow(byte[] result, byte[] source, int amount) {
		int pl = u32(source, 8), item = pl + 10, stn = stn(source);
		put16(result, stn, u16(source, stn) + amount);
		put16(result, item, u16(source, item) + amount);
		put32(result, pl, u32(source, pl) + amount);
		put32(result, 12, u32(source, 12) + amount);
		put32(result, 16, u32(source, 16) + amount);
	}

	private interface Writer {
		void write(DataOutputStream out) throws IOException;
	}

	private static byte[] bytes(Writer writer) throws IOException {
		ByteArrayOutputStream b = new ByteArrayOutputStream();
		writer.write(new DataOutputStream(b));
		return b.toByteArray();
	}

	private static byte[] block16(Writer writer) throws IOException {
		byte[] b = bytes(writer);
		return bytes(out -> {
			out.writeShort(b.length);
			out.write(b);
		});
	}

	private static byte[] block32(Writer writer) throws IOException {
		byte[] b = bytes(writer);
		return bytes(out -> {
			out.writeInt(b.length);
			out.write(b);
		});
	}

	private static int u16(byte[] b, int p) {
		return (b[p] & 255) << 8 | b[p + 1] & 255;
	}

	private static int u32(byte[] b, int p) {
		return u16(b, p) << 16 | u16(b, p + 2);
	}

	private static void put16(byte[] b, int p, int n) {
		b[p] = (byte) (n >>> 8);
		b[p + 1] = (byte) n;
	}

	private static void put32(byte[] b, int p, int n) {
		put16(b, p, n >>> 16);
		put16(b, p + 2, n);
	}

	private static byte[] insert(byte[] b, int p, byte[] data) {
		byte[] result = new byte[b.length + data.length];
		System.arraycopy(b, 0, result, 0, p);
		System.arraycopy(data, 0, result, p, data.length);
		System.arraycopy(b, p, result, p + data.length, b.length - p);
		return result;
	}
}
