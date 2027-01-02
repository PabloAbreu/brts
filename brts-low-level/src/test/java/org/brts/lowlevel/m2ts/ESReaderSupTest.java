/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/test/java/org/brts/lowlevel/m2ts/ESReaderSupTest.java' is part of BRTS.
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.brts.common.m2ts.M2tsTiming;
import org.brts.common.m2ts.model.M2tsDescriptor;
import org.brts.lowlevel.pgs.PgsSupReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ESReaderSupTest {
	@TempDir
	Path temp;

	@Test
	void stripsHeadersAndRetainsPerSegmentTimestamps() throws Exception {
		Path file = sup(new long[] { 45_000, 45_000, 90_000 }, new Long[] { null, 44_000L, null });
		assertThat(PgsSupReader.parseSegments(file)).hasSize(3);
		try (ESReader reader = new ESReader(entry(file), file)) {
			assertThat(reader.hasSupTiming()).isTrue();
			assertThat(reader.hasBFrames()).isFalse();
			assertThat(reader.getSupPts(0)).isEqualTo(45_000);
			assertThat(reader.getSupDts(0)).isNull();
			assertThat(reader.getSupDts(1)).isEqualTo(44_000);
			assertThat(reader.getSupPts(2)).isEqualTo(90_000);
			for (int i = 0; i < 3; i++)
				assertThat(reader.nextFrame()).containsExactly((byte) 0x80, (byte) 0, (byte) 0);
			assertThat(reader.isDone()).isTrue();
		}
	}

	@Test
	void unwrapsUnsignedTimestampRollover() throws Exception {
		Path file = sup(new long[] { (1L << 32) - 10, 20 }, new Long[] { null, null });
		try (ESReader reader = new ESReader(entry(file), file)) {
			assertThat(reader.getSupPts(1)).isEqualTo((1L << 32) + 20);
		}
	}

	@Test
	void rejectsTruncationAndKeepsBarePgsSupported() throws Exception {
		Path file = sup(new long[] { 1 }, new Long[] { null });
		byte[] bytes = Files.readAllBytes(file);
		Files.write(file, java.util.Arrays.copyOf(bytes, bytes.length - 1));
		assertThatThrownBy(() -> new ESReader(entry(file), file)).isInstanceOf(IOException.class)
				.hasMessageContaining("offset 0");
		Files.write(file, new byte[] { (byte) 0x80, 0, 0 });
		try (ESReader reader = new ESReader(entry(file), file)) {
			assertThat(reader.hasSupTiming()).isFalse();
			assertThat(reader.nextFrame()).containsExactly((byte) 0x80, (byte) 0, (byte) 0);
		}
	}

	@Test
	void javaMuxerWritesTimedBarePesAndDrainsEqualTimeSegments() throws Exception {
		Path file = sup(new long[] { 45_000, 45_000, 90_000 }, new Long[] { null, null, 89_000L });
		M2tsDescriptor descriptor = new M2tsDescriptor();
		descriptor.setStreams(List.of(entry(file)));
		descriptor.setInitialPtsOffsetTicks(9_000L);
		M2tsWriter writer = new M2tsWriter();
		writer.shouldWriteNullPackets = false;
		Path output = temp.resolve("result.m2ts");
		writer.write(descriptor, output);
		byte[] transport = Files.readAllBytes(output);
		java.util.ArrayList<Long> pts = new java.util.ArrayList<>();
		for (int pos = 0; pos < transport.length; pos += 192) {
			int header = pos + 4;
			int pid = ((transport[header + 1] & 0x1f) << 8) | (transport[header + 2] & 0xff);
			if (pid != 0x1200 || (transport[header + 1] & 0x40) == 0)
				continue;
			int start = header + 4;
			if ((transport[header + 3] & 0x20) != 0)
				start += 1 + (transport[start] & 0xff);
			int p = start + 9;
			long timestamp = ((transport[p] & 0x0eL) << 29) | ((transport[p + 1] & 0xffL) << 22)
					| ((transport[p + 2] & 0xfeL) << 14) | ((transport[p + 3] & 0xffL) << 7)
					| ((transport[p + 4] & 0xfeL) >> 1);
			pts.add(timestamp);
			int payload = start + 9 + (transport[start + 8] & 0xff) + 1; // private substream id
			assertThat(transport[payload]).isEqualTo((byte) 0x80);
		}
		assertThat(pts).containsExactly(54_000L, 54_000L, 99_000L);
	}

	private Path sup(long[] pts, Long[] dts) throws Exception {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		for (int i = 0; i < pts.length; i++)
			M2tsTiming.writeSupSegment(bytes, pts[i], dts[i], 0x80, new byte[0], 0, 0);
		Path file = temp.resolve("input.pgs");
		Files.write(file, bytes.toByteArray());
		return file;
	}

	private M2tsDescriptor.StreamEntry entry(Path file) {
		M2tsDescriptor.StreamEntry entry = new M2tsDescriptor.StreamEntry();
		entry.setStreamTypeByte(0x90);
		entry.setPid(0x1200);
		entry.setFile(file.toString());
		return entry;
	}
}
