/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/test/java/org/brts/common/mkv/PgsSupPacketWriterTest.java' is part of BRTS.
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

package org.brts.common.mkv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.junit.jupiter.api.Test;

class PgsSupPacketWriterTest {
	@Test
	void framesEverySegmentWithoutChangingTheInputBuffer() throws Exception {
		ByteBuffer packet = ByteBuffer.wrap(new byte[] { 99, 0x14, 0, 2, 42, 43, (byte) 0x80, 0, 0, 99 });
		packet.position(1).limit(9);
		packet.order(ByteOrder.LITTLE_ENDIAN);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		PgsSupPacketWriter.write(out, packet, 90_000, null, "fixture track 4");
		assertThat(packet.position()).isEqualTo(1);
		assertThat(packet.limit()).isEqualTo(9);
		ByteBuffer result = ByteBuffer.wrap(out.toByteArray());
		for (int i = 0; i < 2; i++) {
			assertThat(result.getShort()).isEqualTo((short) 0x5047);
			assertThat(result.getInt()).isEqualTo(90_000);
			assertThat(result.getInt()).isZero();
			assertThat(result.get()).isEqualTo(i == 0 ? (byte) 0x14 : (byte) 0x80);
			int length = result.getShort() & 0xffff;
			assertThat(length).isEqualTo(i == 0 ? 2 : 0);
			if (length > 0) {
				assertThat(result.get()).isEqualTo((byte) 42);
				assertThat(result.get()).isEqualTo((byte) 43);
			}
		}
		assertThat(result.hasRemaining()).isFalse();
	}

	@Test
	void rejectsMalformedPacketsBeforeEmittingAnything() {
		for (byte[] data : new byte[][] { { 0x14 }, { 0x14, 0, 2, 1 }, { (byte) 0x80, 0, 0, 1 }, { 'P', 'G', 0 } }) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			assertThatThrownBy(() -> PgsSupPacketWriter.write(out, ByteBuffer.wrap(data), 0, null, "track 4"))
					.isInstanceOf(IOException.class).hasMessageContaining("track 4").hasMessageContaining("offset");
			assertThat(out.size()).isZero();
		}
	}

	@Test
	void supportsMaximumSegmentSizeAndUnsignedTimestampWrap() throws Exception {
		byte[] data = new byte[65538];
		data[0] = 0x14;
		data[1] = data[2] = (byte) 0xff;
		data[data.length - 1] = 42;
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		PgsSupPacketWriter.write(out, ByteBuffer.wrap(data), (1L << 32) + 123, 100L, "fixture");
		ByteBuffer result = ByteBuffer.wrap(out.toByteArray());
		assertThat(result.getInt(2)).isEqualTo(123);
		assertThat(result.getInt(6)).isEqualTo(100);
		assertThat(out.toByteArray()).endsWith((byte) 42);
		assertThat(out.size()).isEqualTo(data.length + 10);
	}

	@Test
	void rescalesActualMatroskaTicksWithoutIntermediateOverflow() throws Exception {
		assertThat(PgsSupPacketWriter.matroskaPts(500, 1_000_000, "fixture")).isEqualTo(45_000);
		assertThat(PgsSupPacketWriter.matroskaPts(500, 2_000_000, "fixture")).isEqualTo(90_000);
		assertThat(PgsSupPacketWriter.matroskaPts(1, 10_000, "fixture")).isEqualTo(1);
		assertThat(PgsSupPacketWriter.rescale(Long.MAX_VALUE, 90_000, 1_000_000_000, "fixture"))
				.isEqualTo(830_103_483_316_930L);
		assertThatThrownBy(() -> PgsSupPacketWriter.matroskaPts(-1, 1_000_000, "fixture"))
				.isInstanceOf(IOException.class);
		assertThatThrownBy(() -> PgsSupPacketWriter.rescale(Long.MAX_VALUE, 90_000, 1, "fixture"))
				.isInstanceOf(IOException.class).hasMessageContaining("overflow");
	}
}
