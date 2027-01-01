/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/main/java/org/brts/lowlevel/shrink/ConvertedAudioTransportBudget.java' is part of BRTS.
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

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Estimates preservation tsMuxeR audio transport: one core syncframe per PES, PTS-only header plus the three-byte
 * --new-audio-pes extension, and no PCR on audio. PSI/PCR and residual reserves stay separate. This validates framing,
 * not codec payloads or CRCs; normal conversion/preservation validation still applies.
 */
final class ConvertedAudioTransportBudget {
	private static final int HEADER_BYTES = 16;
	private static final int PES_HEADER_BYTES = 17;
	private static final int[] AC3_BITRATES = { 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448,
			512, 576, 640 };
	private static final int[] AC3_WORDS_44100 = { 69, 87, 104, 121, 139, 174, 208, 243, 278, 348, 417, 487, 557, 696,
			835, 975, 1114, 1253, 1393 };

	private ConvertedAudioTransportBudget() {
	}

	record Estimate(String codec, long frames, long elementaryBytes, long transportBytes, long unusedPayloadBytes) {
	}

	static Estimate measure(Path file) throws IOException {
		long length = Files.size(file);
		long offset = 0, frames = 0, transport = 0, unused = 0;
		String codec = null;
		byte[] header = new byte[HEADER_BYTES];
		try (var in = new BufferedInputStream(Files.newInputStream(file))) {
			while (true) {
				int read = in.readNBytes(header, 0, header.length);
				if (read == 0)
					break;
				if (read != header.length)
					throw invalid(file, offset, "Truncated audio frame header");
				String current = u(header[0]) == 0x0b && u(header[1]) == 0x77 ? "AC-3" : "DTS";
				if (codec != null && !codec.equals(current))
					throw invalid(file, offset, "Audio codec changed");
				codec = current;
				int size = codec.equals("AC-3") ? ac3Size(header, file, offset) : dtsSize(header, file, offset);
				if (size < HEADER_BYTES)
					throw invalid(file, offset, "Invalid audio frame size " + size);
				if (size > length - offset)
					throw invalid(file, offset, "Truncated audio frame (expected " + size + " bytes)");
				try {
					in.skipNBytes(size - HEADER_BYTES);
				} catch (EOFException e) {
					throw invalid(file, offset, "Truncated audio frame (expected " + size + " bytes)");
				}
				long packets = (size + PES_HEADER_BYTES + 183L) / 184;
				transport = Math.addExact(transport, packets * 192);
				unused = Math.addExact(unused, packets * 184 - size - PES_HEADER_BYTES);
				offset = Math.addExact(offset, size);
				frames++;
			}
		} catch (ArithmeticException e) {
			throw new IOException("Converted audio transport budget overflow: " + file, e);
		}
		if (frames == 0)
			throw invalid(file, 0, "Missing or empty converted audio");
		if (offset != length || Files.size(file) != length)
			throw invalid(file, offset, "Converted audio size changed while scanning");
		return new Estimate(codec, frames, offset, transport, unused);
	}

	private static int ac3Size(byte[] h, Path file, long offset) throws IOException {
		int rate = u(h[4]) >>> 6, code = u(h[4]) & 63, bsid = u(h[5]) >>> 3;
		if (rate == 3 || code >= 38 || bsid > 10)
			throw invalid(file, offset, "Invalid or unsupported AC-3 header (E-AC-3 is not a conversion output)");
		return switch (rate) {
		case 0 -> AC3_BITRATES[code / 2] * 4;
		case 1 -> (AC3_WORDS_44100[code / 2] + (code & 1)) * 2;
		default -> AC3_BITRATES[code / 2] * 6;
		};
	}

	private static int dtsSize(byte[] h, Path file, long offset) throws IOException {
		int sync = u(h[0]) << 24 | u(h[1]) << 16 | u(h[2]) << 8 | u(h[3]);
		boolean packed = sync == 0x1fffe800 || sync == 0xff1f00e8;
		boolean little = sync == 0xfe7f0180 || sync == 0xff1f00e8;
		if (!packed && sync != 0x7ffe8001 && sync != 0xfe7f0180)
			throw invalid(file, offset, "Unsupported audio syncword (expected AC-3 or DTS core)");
		byte[] normalized = h;
		if (packed || little) {
			normalized = new byte[HEADER_BYTES];
			int bits = 0, value = 0, out = 0;
			for (int i = 0; i < HEADER_BYTES; i += 2) {
				int word = little ? u(h[i + 1]) << 8 | u(h[i]) : u(h[i]) << 8 | u(h[i + 1]);
				if (!packed) {
					normalized[i] = (byte) (word >>> 8);
					normalized[i + 1] = (byte) word;
				} else {
					value = (value << 14) | (word & 0x3fff);
					bits += 14;
					while (bits >= 8) {
						bits -= 8;
						normalized[out++] = (byte) (value >>> bits);
					}
				}
			}
		}
		int size = ((u(normalized[5]) & 3) << 12 | u(normalized[6]) << 4 | u(normalized[7]) >>> 4) + 1;
		int blocks = ((u(normalized[4]) & 1) << 6 | u(normalized[5]) >>> 2) + 1;
		int rate = (u(normalized[8]) >>> 2) & 15;
		if (blocks < 6 || (rate != 1 && rate != 2 && rate != 3 && rate != 6 && rate != 7 && rate != 8 && rate != 11
				&& rate != 12 && rate != 13 && rate != 14 && rate != 15))
			throw invalid(file, offset, "Invalid DTS core header");
		// Match tsMuxeR's 14-bit unpacked-length to stored-word conversion.
		return packed ? size * 8 / 14 * 2 : size;
	}

	private static int u(byte value) {
		return value & 255;
	}

	private static IOException invalid(Path file, long offset, String message) {
		return new IOException(message + ": " + file + " at byte " + offset);
	}
}
