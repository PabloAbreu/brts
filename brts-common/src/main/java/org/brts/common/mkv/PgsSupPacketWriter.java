/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/main/java/org/brts/common/mkv/PgsSupPacketWriter.java' is part of BRTS.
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

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;

import org.brts.common.m2ts.M2tsTiming;

/** Converts a container packet of bare PGS segments to timestamped standalone SUP records. */
final class PgsSupPacketWriter {

	private PgsSupPacketWriter() {
	}

	/** Integer rescaling with nearest rounding; the result remains unwrapped until SUP serialization. */
	static long rescale(long timestamp, long numerator, long denominator, String context) throws IOException {
		if (timestamp < 0 || numerator <= 0 || denominator <= 0)
			throw new IOException("Invalid PGS timestamp or time base: " + context);
		try {
			BigInteger divisor = BigInteger.valueOf(denominator);
			return BigInteger.valueOf(timestamp).multiply(BigInteger.valueOf(numerator))
					.add(divisor.divide(BigInteger.TWO)).divide(divisor).longValueExact();
		} catch (ArithmeticException e) {
			throw new IOException("PGS timestamp overflow: " + context, e);
		}
	}

	static long matroskaPts(long ticks, long scaleNs, String context) throws IOException {
		// 90000 / 1000000000 reduces to 9 / 100000.
		try {
			return rescale(ticks, Math.multiplyExact(scaleNs, 9), 100_000, context);
		} catch (ArithmeticException e) {
			throw new IOException("PGS time base overflow: " + context, e);
		}
	}

	static void write(OutputStream out, ByteBuffer packet, long pts, Long dts, String context) throws IOException {
		ByteBuffer data = packet.duplicate();
		int start = data.position();
		// Validate the whole packet before writing any of its records.
		while (data.hasRemaining()) {
			int offset = data.position() - start;
			if (data.remaining() < 3)
				throw invalid(context, offset, "truncated segment header");
			int type = data.get() & 0xff;
			int length = ((data.get() & 0xff) << 8) | (data.get() & 0xff);
			if (type != 0x14 && type != 0x15 && type != 0x16 && type != 0x17 && type != 0x80)
				throw invalid(context, offset, "invalid PGS segment type " + type);
			if (length > data.remaining())
				throw invalid(context, offset, "truncated segment payload, declared length " + length);
			data.position(data.position() + length);
		}
		data.position(start);
		while (data.hasRemaining()) {
			int type = data.get() & 0xff;
			int length = ((data.get() & 0xff) << 8) | (data.get() & 0xff);
			byte[] payload = new byte[length];
			data.get(payload);
			M2tsTiming.writeSupSegment(out, pts, dts, type, payload, 0, length);
		}
	}

	private static IOException invalid(String context, int offset, String detail) {
		return new IOException("Invalid PGS packet in " + context + " at segment offset " + offset + ": " + detail);
	}
}
