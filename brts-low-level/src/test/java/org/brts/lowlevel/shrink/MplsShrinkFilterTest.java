/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/test/java/org/brts/lowlevel/shrink/MplsShrinkFilterTest.java' is part of BRTS.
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.brts.common.test.sampledata.RequiresSamples;
import org.brts.common.test.sampledata.Samples;
import org.junit.jupiter.api.Test;

class MplsShrinkFilterTest {

	@Test
	void preservesUnchangedFileAndFiltersPerClipWithoutTouchingOtherBytes() throws Exception {
		byte[] source = fixture(false, false, false, 0xffff, 3, 5);
		byte[] original = source.clone();
		assertArrayEquals(source, MplsShrinkFilter.filter(source, Map.of(), false));
		byte[] result = MplsShrinkFilter.filter(source, Map.of("00001", Set.of(0x1101, 0x1200)), false);
		assertArrayEquals(original, source);
		int pl = u32(result, 8), mark = u32(result, 12), ext = u32(result, 16);
		assertEquals(u32(source, 12) - 8, mark);
		assertEquals(u32(source, 16) - 8, ext);
		assertEquals(u32(source, 8), pl);
		assertEquals(u32(source, pl) - 8, u32(result, pl));
		assertArrayEquals(Arrays.copyOfRange(source, 0, 12), Arrays.copyOfRange(result, 0, 12));
		assertArrayEquals(Arrays.copyOfRange(source, 20, pl), Arrays.copyOfRange(result, 20, pl));
		assertArrayEquals(Arrays.copyOfRange(source, u32(source, 12), source.length),
				Arrays.copyOfRange(result, mark, result.length));
		int stn = pl + 10 + 2 + 32;
		assertEquals(1, result[stn + 5]);
		assertEquals(1, result[stn + 6]);
		assertEquals(0x1101, u16(result, stn + 16 + 8 + 2));
		assertEquals(0x1200, u16(result, stn + 16 + 8 + 8 + 2));
		assertEquals(7, result[pl + 10 + 2 + 11]); // original RefToSTCID
	}

	@Test
	void removesDvAndRemapsRetainedSubpathReferences() throws Exception {
		byte[] source = fixture(true, false, false, 0xffff, 3, 5);
		byte[] result = MplsShrinkFilter.filter(source, Map.of(), true);
		int pl = u32(result, 8), stn = pl + 44;
		assertEquals(1, u16(result, pl + 8));
		assertEquals(0, result[stn + 11]); // DV count
		int ig = stn + 16 + 8 * 4;
		assertEquals(2, result[ig + 1]);
		assertEquals(0, result[ig + 2]); // old SubPath 1 becomes 0
		int mark = u32(result, 12), ext = u32(result, 16);
		assertArrayEquals(Arrays.copyOfRange(source, u32(source, 12), source.length),
				Arrays.copyOfRange(result, mark, result.length));
		assertTrue(ext < u32(source, 16));
	}

	@Test
	void remapsSecondaryAudioReferencesAndRejectsRemovedTargets() throws Exception {
		byte[] source = fixture(false, true, false, 0xffff, 3, 5);
		byte[] result = MplsShrinkFilter.filter(source, Map.of("00001", Set.of(0x1101, 0x1102, 0x1200)), false);
		int stn = u32(result, 8) + 44;
		int secondary = stn + 16 + 8 * 3;
		assertEquals(0, result[secondary + 10]); // primary audio reference 1 -> 0
		assertThrows(IllegalArgumentException.class,
				() -> MplsShrinkFilter.filter(source, Map.of("00001", Set.of(0x1100, 0x1102, 0x1200)), false));
	}

	@Test
	void rejectsDanglingSubpathMarkAndUnknownExtensionReferences() throws Exception {
		byte[] referenced = fixture(true, false, true, 0xffff, 3, 5);
		assertThrows(IllegalArgumentException.class, () -> MplsShrinkFilter.filter(referenced, Map.of(), true));
		byte[] mark = fixture(false, false, false, 0x1100, 3, 5);
		assertThrows(IllegalArgumentException.class,
				() -> MplsShrinkFilter.filter(mark, Map.of("00001", Set.of(0x1101, 0x1200)), false));
		byte[] extSubpath = fixture(true, false, false, 0xffff, 2, 2);
		assertArrayEquals(extSubpath, MplsShrinkFilter.filter(extSubpath, Map.of(), false));
		assertThrows(IllegalArgumentException.class, () -> MplsShrinkFilter.filter(extSubpath, Map.of(), true));
		byte[] wrongDvPath = fixture(true, false, false, 0xffff, 3, 5);
		int stn = u32(wrongDvPath, 8) + 44;
		int dvEntry = stn + 16 + 4 * 8 + 10;
		wrongDvPath[dvEntry + 2] = 1;
		assertThrows(IllegalArgumentException.class, () -> MplsShrinkFilter.filter(wrongDvPath, Map.of(), true));
	}

	@Test
	void rejectsMalformedDataAndUnsupportedSecondaryRemoval() throws Exception {
		byte[] source = fixture(false, true, false, 0xffff, 3, 5);
		assertThrows(IllegalArgumentException.class,
				() -> MplsShrinkFilter.filter(source, Map.of("00001", Set.of(0x1100, 0x1101, 0x1200)), false));
		for (int length : new int[] { 0, 43, 60, source.length - 1 }) {
			byte[] truncated = Arrays.copyOf(source, length);
			assertThrows(IllegalArgumentException.class,
					() -> MplsShrinkFilter.filter(truncated, Map.of("00001", Set.of()), false));
		}
		byte[] invalid = source.clone();
		invalid[u32(invalid, 8) + 44 + 17] = 9;
		assertThrows(IllegalArgumentException.class, () -> MplsShrinkFilter.filter(invalid, Map.of(), false));
	}

	@Test
	void multiAngleRequiresIdenticalClipSelections() throws Exception {
		byte[] source = fixture(false, false, false, 0xffff, 3, 5);
		int pl = u32(source, 8), item = pl + 10, stn = item + 34;
		byte[] angle = bytes(out -> {
			out.writeByte(2);
			out.writeByte(0x43);
			out.writeBytes("00002M2TS");
			out.writeByte(9);
		});
		byte[] multi = insert(source, stn, angle);
		multi[item + 2 + 10] |= 0x10;
		put16(multi, item, u16(source, item) + angle.length);
		put32(multi, pl, u32(source, pl) + angle.length);
		put32(multi, 12, u32(source, 12) + angle.length);
		put32(multi, 16, u32(source, 16) + angle.length);
		Set<Integer> selection = Set.of(0x1101, 0x1200);
		assertThrows(IllegalArgumentException.class,
				() -> MplsShrinkFilter.filter(multi, Map.of("00001", selection), false));
		byte[] result = MplsShrinkFilter.filter(multi, Map.of("00001", selection, "00002", selection), false);
		assertArrayEquals(angle, Arrays.copyOfRange(result, stn, stn + angle.length));
		assertEquals(1, result[stn + angle.length + 5]);
	}

	@Test
	void rejectsOpaqueTailsAndInvalidReferencesOnChangedFiles() throws Exception {
		byte[] source = fixture(false, true, false, 0xffff, 3, 5);
		int pl = u32(source, 8), item = pl + 10, itemEnd = item + 2 + u16(source, item);
		byte[] opaque = insert(source, itemEnd, new byte[] { 0x55 });
		put16(opaque, item, u16(source, item) + 1);
		put32(opaque, pl, u32(source, pl) + 1);
		put32(opaque, 12, u32(source, 12) + 1);
		put32(opaque, 16, u32(source, 16) + 1);
		assertArrayEquals(opaque, MplsShrinkFilter.filter(opaque, Map.of(), false));
		assertThrows(IllegalArgumentException.class,
				() -> MplsShrinkFilter.filter(opaque, Map.of("00001", Set.of(0x1101, 0x1102, 0x1200)), false));
		byte[] badRef = source.clone();
		int stn = pl + 44, secondary = stn + 16 + 8 * 4;
		badRef[secondary + 10] = 2;
		assertThrows(IllegalArgumentException.class, () -> MplsShrinkFilter.filter(badRef, Map.of(), false));
		byte[] badExt = source.clone();
		put32(badExt, u32(badExt, 16) + 16, 0x7fffffff);
		assertThrows(IllegalArgumentException.class, () -> MplsShrinkFilter.filter(badExt, Map.of(), false));
	}

	@Test
	@RequiresSamples({ "AV3/BDMV/PLAYLIST/00800.mpls", "AV3/BDMV/PLAYLIST/01661.mpls" })
	void realAvatarPlaylists() throws Exception {
		Path dir = Samples.sample("AV3/BDMV/PLAYLIST");
		for (String name : new String[] { "00800.mpls", "01661.mpls" }) {
			byte[] source = Files.readAllBytes(dir.resolve(name));
			assertArrayEquals(source, MplsShrinkFilter.filter(source, Map.of(), false));
			int pl = u32(source, 8), count = u16(source, pl + 6), p = pl + 10;
			Map<String, Set<Integer>> selections = new HashMap<>();
			for (int i = 0; i < count; i++) {
				selections.put(new String(source, p + 2, 5, StandardCharsets.US_ASCII), Set.of(0x1106, 0x12a0));
				p += 2 + u16(source, p);
			}
			byte[] result = MplsShrinkFilter.filter(source, selections, true);
			assertEquals(0, u16(result, pl + 8));
			p = pl + 10;
			for (int i = 0; i < count; i++) {
				int stn = p + 34;
				assertEquals(1, result[stn + 4]);
				assertEquals(1, result[stn + 5]);
				assertEquals(1, result[stn + 6]);
				assertEquals(0, result[stn + 11]);
				assertEquals(source[pl + 10 + 2 + 11], result[pl + 10 + 2 + 11]);
				p += 2 + u16(result, p);
			}
			assertEquals(pl + 4 + u32(result, pl), p);
			assertArrayEquals(Arrays.copyOfRange(source, u32(source, 12), source.length),
					Arrays.copyOfRange(result, u32(result, 12), result.length));
			assertEquals(0x00030005, u32(result, u32(result, 16) + 12));
		}
	}

	private static byte[] fixture(boolean dv, boolean secondary, boolean badReference, int markPid, int ext1, int ext2)
			throws IOException {
		byte[] video = stream(1, 0, 0x1011, 0x24);
		byte[] a0 = stream(1, 0, 0x1100, 0x81), a1 = stream(1, 0, 0x1101, 0x81);
		byte[] pg = stream(1, 0, 0x1200, 0x90);
		byte[] ig = stream(2, badReference ? 0 : 1, 0x1400, 0x91);
		byte[] sa = stream(1, 0, 0x1102, 0x81);
		byte[] vision = stream(4, 0, 0x1015, 0x24);
		byte[] stn = block16(out -> {
			out.writeShort(0x3344);
			out.write(
					new byte[] { 1, 2, 1, (byte) (dv ? 1 : 0), (byte) (secondary ? 1 : 0), 0, 0, (byte) (dv ? 1 : 0) });
			out.writeInt(0x01020304);
			out.write(video);
			out.write(a0);
			out.write(a1);
			out.write(pg);
			if (dv)
				out.write(ig);
			if (secondary) {
				out.write(sa);
				out.write(new byte[] { 1, 0x66, 1, 0x77 });
			}
			if (dv)
				out.write(vision);
		});
		byte[] item = block16(out -> {
			out.writeBytes("00001M2TS");
			out.writeShort(1);
			out.writeByte(7);
			out.writeInt(123);
			out.writeInt(456);
			out.writeLong(0x0102030405060708L);
			out.writeInt(0x11223344);
			out.write(stn);
		});
		byte[] playlist = block32(out -> {
			out.writeShort(0x1234);
			out.writeShort(1);
			out.writeShort(dv ? 2 : 0);
			out.write(item);
			if (dv) {
				out.write(subpath(10));
				out.write(subpath(3));
			}
		});
		byte[] marks = block32(out -> {
			out.writeShort(1);
			out.writeByte(9);
			out.writeByte(1);
			out.writeShort(0);
			out.writeInt(123);
			out.writeShort(markPid);
			out.writeInt(0);
		});
		byte[] metadata = block32(out -> {
			out.writeByte(1);
			out.write(new byte[3]);
			out.write(new byte[28]);
		});
		byte[] extension = block32(out -> {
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
			out.write(new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14 });
			out.write(playlist);
			out.write(marks);
			out.write(extension);
		});
	}

	private static byte[] stream(int type, int subpath, int pid, int coding) throws IOException {
		return bytes(out -> {
			out.writeByte(type == 2 ? 5 : type == 4 ? 4 : 3);
			out.writeByte(type);
			if (type != 1)
				out.writeByte(subpath);
			if (type == 2)
				out.writeByte(0);
			out.writeShort(pid);
			out.writeByte(3);
			out.writeByte(coding);
			out.writeShort(0xabcd);
		});
	}

	private static byte[] subpath(int type) throws IOException {
		byte[] subitem = block16(out -> {
			out.writeBytes("00001M2TS");
			out.writeInt(2);
			out.writeByte(4);
			out.writeInt(123);
			out.writeInt(456);
			out.writeShort(0);
			out.writeInt(123);
		});
		return block32(out -> {
			out.writeByte(0);
			out.writeByte(type);
			out.writeShort(0);
			out.writeByte(0);
			out.writeByte(1);
			out.write(subitem);
		});
	}

	private interface Writer {
		void write(DataOutputStream out) throws IOException;
	}

	private static byte[] bytes(Writer writer) throws IOException {
		ByteArrayOutputStream data = new ByteArrayOutputStream();
		writer.write(new DataOutputStream(data));
		return data.toByteArray();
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

	private static byte[] insert(byte[] source, int p, byte[] data) {
		byte[] result = new byte[source.length + data.length];
		System.arraycopy(source, 0, result, 0, p);
		System.arraycopy(data, 0, result, p, data.length);
		System.arraycopy(source, p, result, p + data.length, source.length - p);
		return result;
	}
}
