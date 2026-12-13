/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/main/java/org/brts/common/utils/TrueHdAc3Extractor.java' is part of BRTS.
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

package org.brts.common.utils;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** Separates complete AC-3 syncframes from a frame-aligned Blu-ray TrueHD/AC-3 elementary stream. */
final class TrueHdAc3Extractor {
	private static final int[] BITRATES = { 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448,
			512, 576, 640 };
	private static final int[] WORDS_44100 = { 69, 87, 104, 121, 139, 174, 208, 243, 278, 348, 417, 487, 557, 696, 835,
			975, 1114, 1253, 1393 };

	private TrueHdAc3Extractor() {
	}

	static void extract(Path source, Path destination) throws IOException {
		try (InputStream in = new BufferedInputStream(Files.newInputStream(source));
				OutputStream out = new BufferedOutputStream(Files.newOutputStream(destination))) {
			byte[] frame = new byte[8190]; // TrueHD's 12-bit length is in 16-bit words.
			long offset = 0;
			long cores = 0;
			for (;;) {
				int headerSize = in.readNBytes(frame, 0, 6);
				if (headerSize == 0)
					break;
				if (headerSize != 6)
					throw error(source, offset, "Truncated access-unit header");
				boolean ac3 = (frame[0] & 0xff) == 0x0b && (frame[1] & 0xff) == 0x77;
				int size = ac3 ? ac3Size(frame, source, offset) : ((((frame[0] & 0x0f) << 8) | (frame[1] & 0xff)) * 2);
				if (size < 8 || size > frame.length)
					throw error(source, offset, "Invalid access-unit length " + size);
				if (in.readNBytes(frame, 6, size - 6) != size - 6)
					throw error(source, offset, "Truncated " + (ac3 ? "AC-3 frame" : "TrueHD access unit"));
				if (ac3) {
					// Validate both protected regions. Never silently accept a sync-like TrueHD header as AC-3.
					int split = ((size >> 2) + (size >> 4)) * 2;
					if (crc16(frame, 2, split) != 0 || crc16(frame, split, size) != 0)
						throw error(source, offset, "Invalid or ambiguous AC-3 frame CRC");
					out.write(frame, 0, size);
					cores++;
				}
				offset += size;
			}
			if (cores == 0)
				throw error(source, offset, "No embedded AC-3 frames found");
		}
	}

	private static int ac3Size(byte[] frame, Path source, long offset) throws IOException {
		int codes = frame[4] & 0xff;
		int fscod = codes >>> 6;
		int sizeCode = codes & 0x3f;
		int bsid = (frame[5] & 0xff) >>> 3;
		if (fscod >= 3 || sizeCode >= 38 || bsid > 10)
			throw error(source, offset, "Invalid or ambiguous AC-3 frame header");
		int bitrate = BITRATES[sizeCode >>> 1];
		return switch (fscod) {
		case 0 -> bitrate * 4;
		case 1 -> (WORDS_44100[sizeCode >>> 1] + (sizeCode & 1)) * 2;
		default -> bitrate * 6;
		};
	}

	private static int crc16(byte[] bytes, int from, int to) {
		int crc = 0;
		for (int i = from; i < to; i++) {
			crc ^= (bytes[i] & 0xff) << 8;
			for (int bit = 0; bit < 8; bit++)
				crc = ((crc << 1) ^ ((crc & 0x8000) != 0 ? 0x8005 : 0)) & 0xffff;
		}
		return crc;
	}

	private static IOException error(Path source, long offset, String message) {
		return new IOException(message + " in '" + source + "' at byte " + offset);
	}
}
