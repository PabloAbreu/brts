/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/main/java/org/brts/common/m2ts/BlurayLpcmInspector.java' is part of BRTS.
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

import java.io.EOFException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.List;

import org.brts.common.m2ts.model.M2tsTimingManifest.PesTiming;
import org.brts.common.m2ts.model.M2tsTimingManifest.StreamTiming;
import org.brts.common.model.StreamCodingType;

/**
 * Strict inspection of concatenated HDMV LPCM PES payloads, not raw PCM or a transport stream. The four-byte header and
 * channel order follow FFmpeg's pcm-bluray decoder and encoder:
 * https://github.com/FFmpeg/FFmpeg/blob/n7.1/libavcodec/pcm-bluray.c and
 * https://github.com/FFmpeg/FFmpeg/blob/n7.1/libavcodec/pcm-blurayenc.c. Three-byte storage for 20-bit samples follows
 * tsMuxeR's LPCM reader, not FFmpeg's decoder:
 * https://github.com/justdan96/tsMuxer/blob/master/tsMuxer/lpcmStreamReader.cpp. Each PES must contain exactly one
 * complete header and its declared sample bytes. There is no sync word, so arbitrary splits, grouping, or scanning for
 * a plausible header cannot be proven. The extractor's unwrapped PTS is checked on one sample clock with an unknown
 * initial sub-tick phase. Quantization can therefore make a timestamp either the floor or ceiling of the elapsed sample
 * duration, but all anchors must admit the same phase. Untimestamped later PES packets are allowed; distinct DTS is
 * not. No PCM samples are decoded, and padding-channel contents, 20-bit padding bits, or unused header bits are not
 * validated. For depth code 2, sample counting assumes tsMuxeR's three-byte convention; it does not prove 20-bit
 * payload conformance or decodability. FFmpeg's Blu-ray decoder rejects 20-bit input.
 */
public final class BlurayLpcmInspector {

	private static final long CLOCK = 90_000;

	private BlurayLpcmInspector() {
	}

	/** Channel order in the encoded source, using FFmpeg layout names and omitting padding. */
	public enum Channel {
		MONO, LEFT, RIGHT, CENTER, BACK_CENTER, BACK_LEFT, BACK_RIGHT, SIDE_LEFT, SIDE_RIGHT, LFE
	}

	/** Source assignment and meaningful channels; odd channel counts have one extra coded channel. */
	public enum Layout {
		MONO(1, Channel.MONO),
		STEREO(3, Channel.LEFT, Channel.RIGHT),
		SURROUND(4, Channel.LEFT, Channel.RIGHT, Channel.CENTER),
		TWO_ONE(5, Channel.LEFT, Channel.RIGHT, Channel.BACK_CENTER),
		THREE_ONE(6, Channel.LEFT, Channel.RIGHT, Channel.CENTER, Channel.BACK_CENTER),
		TWO_TWO(7, Channel.LEFT, Channel.RIGHT, Channel.SIDE_LEFT, Channel.SIDE_RIGHT),
		FIVE_ZERO(8, Channel.LEFT, Channel.RIGHT, Channel.CENTER, Channel.SIDE_LEFT, Channel.SIDE_RIGHT),
		FIVE_ONE(9, Channel.LEFT, Channel.RIGHT, Channel.CENTER, Channel.SIDE_LEFT, Channel.SIDE_RIGHT, Channel.LFE),
		SEVEN_ZERO(
				10,
				Channel.LEFT,
				Channel.RIGHT,
				Channel.CENTER,
				Channel.SIDE_LEFT,
				Channel.BACK_LEFT,
				Channel.BACK_RIGHT,
				Channel.SIDE_RIGHT),
		SEVEN_ONE(
				11,
				Channel.LEFT,
				Channel.RIGHT,
				Channel.CENTER,
				Channel.SIDE_LEFT,
				Channel.BACK_LEFT,
				Channel.BACK_RIGHT,
				Channel.SIDE_RIGHT,
				Channel.LFE);

		private final int assignment;
		private final List<Channel> sourceOrder;

		Layout(int assignment, Channel... sourceOrder) {
			this.assignment = assignment;
			this.sourceOrder = List.of(sourceOrder);
		}

		public int assignment() {
			return assignment;
		}

		public List<Channel> sourceOrder() {
			return sourceOrder;
		}

		public int channels() {
			return sourceOrder.size();
		}

		public int codedChannels() {
			return (channels() + 1) & ~1;
		}
	}

	public record Format(Layout layout, int sampleRateHz, int bitsPerSample, int bytesPerSample) {
		public int channels() {
			return layout.channels();
		}

		public int codedChannels() {
			return layout.codedChannels();
		}

		public int bytesPerSampleFrame() {
			return codedChannels() * bytesPerSample;
		}
	}

	/** One complete PES payload; offsets are in the concatenated elementary file. */
	public record Packet(long offset, int payloadBytes, long samples, Format format) {
	}

	/** Duration is exactly sampleCount/sampleRateHz seconds; duration90k is its floor in ticks. */
	public record Inspection(int pid, Format format, long sampleCount, long packetCount, long firstPts90k,
			long duration90k, long duration90kRemainder) {
	}

	/**
	 * Inspect exactly one known PES extent. This bounded discovery primitive does not prove a stream's format stability
	 * or timeline. The end must be a known PES boundary, not a guess.
	 */
	public static Packet inspectPacket(Path es, long offset, long endExclusive, int pid) throws IOException {
		try (RandomAccessFile in = new RandomAccessFile(es.toFile(), "r")) {
			return readPacket(in, offset, endExclusive, pid);
		}
	}

	/** Inspect all PES extents and all present PTS anchors; input bytes are never modified. */
	public static Inspection inspect(Path es, StreamTiming timing) throws IOException {
		if (timing == null)
			throw new IOException("LPCM timing is missing for " + es);
		int pid = timing.pid();
		if (pid <= 0 || pid >= 0x1fff || timing.codingType() != StreamCodingType.LPCM)
			throw error(pid, 0, "invalid PID or non-LPCM timing");
		List<PesTiming> pes = timing.pesTimings();
		if (pes == null || pes.isEmpty() || pes.get(0) == null || pes.get(0).outputOffset() != 0
				|| pes.get(0).pts90k() == null || !pes.get(0).pts90k().equals(timing.firstPts90k()))
			throw error(pid, 0, "missing initial PES/PTS anchor");
		if (timing.segments() != null && !timing.segments().isEmpty())
			throw error(pid, 0, "unexpected subtitle segments");
		long start = timing.firstPts90k();
		long samples = 0;
		long previousIndex = -1;
		// Bounds are inclusive, in units of 1/sampleRateHz ticks. Intersect the
		// possible initial phases instead of permitting independent +/-1 jitter.
		long phaseMin = 0;
		long phaseMax = -1;
		Long firstDts = null;
		Format format = null;
		try (RandomAccessFile in = new RandomAccessFile(es.toFile(), "r")) {
			long size = in.length();
			for (int i = 0; i < pes.size(); i++) {
				PesTiming p = pes.get(i);
				if (p == null)
					throw error(pid, -1, "null PES timing");
				long offset = p.outputOffset();
				if (p.packetIndex() <= previousIndex)
					throw error(pid, offset, "invalid or unordered source packet index");
				previousIndex = p.packetIndex();
				if (i + 1 < pes.size() && pes.get(i + 1) == null)
					throw error(pid, offset, "null next PES timing");
				long end = i + 1 == pes.size() ? size : pes.get(i + 1).outputOffset();
				Packet packet = readPacket(in, offset, end, pid);
				if (format == null) {
					format = packet.format();
					phaseMax = format.sampleRateHz() - 1L;
				} else if (!format.equals(packet.format()))
					throw error(pid, offset, "LPCM format changed");
				if (p.dts90k() != null) {
					if (!p.dts90k().equals(p.pts90k()))
						throw error(pid, offset, "DTS without equal PTS");
					if (firstDts == null)
						firstDts = p.dts90k();
				}
				try {
					long expected = Math.addExact(start, ticks(samples, format.sampleRateHz()));
					if (p.pts90k() != null) {
						long remainder = (samples % format.sampleRateHz()) * CLOCK % format.sampleRateHz();
						if (p.pts90k() == expected) {
							phaseMax = Math.min(phaseMax, format.sampleRateHz() - remainder - 1);
						} else if (remainder != 0 && expected != Long.MAX_VALUE && p.pts90k() == expected + 1) {
							phaseMin = Math.max(phaseMin, format.sampleRateHz() - remainder);
						} else {
							throw error(pid, offset, "PTS " + p.pts90k() + " differs from sample clock " + expected);
						}
						if (phaseMin > phaseMax)
							throw error(pid, offset, "PTS anchors have inconsistent sample clock rounding");
					}
					samples = Math.addExact(samples, packet.samples());
				} catch (ArithmeticException e) {
					throw error(pid, offset, "sample clock overflow", e);
				}
			}
			if (!java.util.Objects.equals(firstDts, timing.firstDts90k()))
				throw error(pid, 0, "first DTS disagrees with PES records");
			try {
				long duration = ticks(samples, format.sampleRateHz());
				Math.addExact(start, duration);
				long remainder = (samples % format.sampleRateHz()) * CLOCK % format.sampleRateHz();
				if (in.length() != size)
					throw error(pid, size, "elementary file size changed during inspection");
				return new Inspection(pid, format, samples, pes.size(), start, duration, remainder);
			} catch (ArithmeticException e) {
				throw error(pid, size, "duration or end timestamp overflow", e);
			}
		}
	}

	private static long ticks(long samples, int rate) {
		return Math.addExact(Math.multiplyExact(samples / rate, CLOCK), (samples % rate) * CLOCK / rate);
	}

	private static Packet readPacket(RandomAccessFile in, long offset, long end, int pid) throws IOException {
		if (pid <= 0 || pid >= 0x1fff || offset < 0 || end <= offset || end > in.length())
			throw error(pid, offset, "invalid PES extent ending at " + end);
		if (end - offset < 4)
			throw error(pid, offset, "truncated four-byte LPCM header");
		in.seek(offset);
		int length;
		int assignmentRate;
		int depth;
		try {
			length = in.readUnsignedShort();
			assignmentRate = in.readUnsignedByte();
			depth = in.readUnsignedByte() >>> 6;
		} catch (EOFException e) {
			throw error(pid, offset, "truncated LPCM header", e);
		}
		if (length == 0 || end - offset - 4 != length)
			throw error(pid, offset,
					"declared LPCM audio length " + length + " differs from PES extent " + (end - offset - 4));
		Layout layout = null;
		for (Layout candidate : Layout.values())
			if (candidate.assignment() == (assignmentRate >>> 4))
				layout = candidate;
		if (layout == null)
			throw error(pid, offset, "reserved channel assignment " + (assignmentRate >>> 4));
		int rate = switch (assignmentRate & 15) {
		case 1 -> 48_000;
		case 4 -> 96_000;
		case 5 -> 192_000;
		default -> throw error(pid, offset, "reserved sample rate code " + (assignmentRate & 15));
		};
		if (depth == 0)
			throw error(pid, offset, "reserved sample depth code 0");
		int bits = depth == 1 ? 16 : depth == 2 ? 20 : 24;
		Format format = new Format(layout, rate, bits, bits == 16 ? 2 : 3);
		if (length % format.bytesPerSampleFrame() != 0)
			throw error(pid, offset, "audio length is not aligned to coded sample frames");
		return new Packet(offset, length, length / format.bytesPerSampleFrame(), format);
	}

	private static IOException error(int pid, long offset, String message) {
		return new IOException("LPCM PID " + pid + " ES offset " + offset + ": " + message);
	}

	private static IOException error(int pid, long offset, String message, Exception cause) {
		return new IOException("LPCM PID " + pid + " ES offset " + offset + ": " + message, cause);
	}
}
