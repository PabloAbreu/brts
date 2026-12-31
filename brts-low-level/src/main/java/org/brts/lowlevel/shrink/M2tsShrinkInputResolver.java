/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/main/java/org/brts/lowlevel/shrink/M2tsShrinkInputResolver.java' is part of BRTS.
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

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.brts.common.m2ts.M2tsParser;
import org.brts.common.m2ts.PesTimestampParser;
import org.brts.common.m2ts.model.M2tsInfo;
import org.brts.common.m2ts.model.M2tsStreamInfo;
import org.brts.common.model.StreamCodingType;
import org.brts.common.utils.paths.BrPath;
import org.brts.common.utils.paths.BrPath.BrRoot;
import org.brts.lowlevel.model.clpi.ClipInfo;
import org.brts.lowlevel.model.clpi.ClipStream;
import org.brts.lowlevel.parser.ClipInfoParser;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** Resolves and cross-checks the M2TS/CLPI pair for a disc root and five-digit clip ID. */
@RequiredArgsConstructor
@Slf4j
public final class M2tsShrinkInputResolver {

	@FunctionalInterface
	interface M2tsReader {
		M2tsInfo parse(Path path) throws IOException;
	}

	@FunctionalInterface
	interface ClpiReader {
		ClipInfo parse(Path path) throws IOException;
	}

	private final M2tsReader m2tsReader;
	private final ClpiReader clpiReader;
	private final M2tsPidPacketCounter packetCounter;

	public M2tsShrinkInputResolver() {
		this(new M2tsParser()::parse, new ClipInfoParser()::parse, new M2tsPidPacketCounter());
	}

	public M2tsShrinkInventory resolve(Path discRoot, String clipId) throws IOException {
		Metadata metadata = discover(discRoot, clipId);
		Map<Integer, Long> counts = packetCounter.count(metadata.inventory().m2tsPath());
		var original = metadata.inventory();
		return new M2tsShrinkInventory(original.m2tsPath(), original.clpiPath(), original.sourceBytes(),
				original.duration90k(),
				original.tracks().stream()
						.map(t -> new M2tsShrinkInventory.Track(t.pid(), t.codingType(), t.language(),
								t.declaredBitrateKbps(), counts.getOrDefault(t.pid(), 0L), t.channels(),
								t.sampleRateHz()))
						.toList());
	}

	/** Bounded metadata discovery only; full transport counts are supplied by extraction during shrink planning. */
	public record Metadata(M2tsShrinkInventory inventory, M2tsInfo info, int applicationType, boolean atcDelta) {
	}

	public Metadata discover(Path discRoot, String clipId) throws IOException {
		if (discRoot == null) {
			throw new IllegalArgumentException("discRoot is required");
		}
		if (clipId == null || !clipId.matches("[0-9]{5}")) {
			throw new IllegalArgumentException("clipId must contain exactly five digits");
		}
		Path root = discRoot.toAbsolutePath().normalize();
		BrRoot rootPath = BrPath.root(root);
		Path m2ts = rootPath.bdmv().stream(clipId);
		Path clpi = rootPath.bdmv().clipinf(clipId);
		requireReadableFile(m2ts, "M2TS");
		requireReadableFile(clpi, "CLPI");
		long bytes = Files.size(m2ts);
		log.debug("Resolved M2TS file {} with size {}", m2ts, bytes);
		M2tsInfo streamInfo = m2tsReader.parse(m2ts);
		log.debug("Parsed M2TS stream info for file {}", m2ts);
		ClipInfo clipInfo = clpiReader.parse(clpi);
		log.debug("Parsed CLPI info for file {}", clpi);
		// Menu-only clips may have no presentation duration. Discovery must still allow unchanged copies.
		long duration90k = clipInfo.getDuration() == null ? 0 : clipInfo.getDuration().getTicks();
		Map<Integer, M2tsStreamInfo> pmtStreams = new LinkedHashMap<>();
		if (streamInfo.getStreams() != null) {
			for (M2tsStreamInfo stream : streamInfo.getStreams()) {
				pmtStreams.put(stream.getPid(), stream);
			}
		}
		Map<Integer, ClipStream> clpiStreams = new LinkedHashMap<>();
		if (clipInfo.getStreams() != null) {
			for (ClipStream stream : clipInfo.getStreams()) {
				clpiStreams.put(stream.getPid(), stream);
			}
		}
		for (var entry : clpiStreams.entrySet()) {
			M2tsStreamInfo pmtStream = pmtStreams.get(entry.getKey());
			if (pmtStream == null) {
				throw new IOException("CLPI PID " + entry.getKey() + " is absent from M2TS PMT: " + m2ts);
			}
			StreamCodingType clpiType = entry.getValue().getCodingType();
			if (pmtStream.getCodingType() != null && clpiType != null && pmtStream.getCodingType() != clpiType) {
				throw new IOException("M2TS/CLPI coding type mismatch for PID " + entry.getKey() + ": "
						+ pmtStream.getCodingType() + " vs " + clpiType);
			}
		}
		Map<Integer, LpcmProbe> lpcm = new LinkedHashMap<>();
		for (M2tsStreamInfo stream : pmtStreams.values()) {
			if (stream.getCodingType() == StreamCodingType.LPCM)
				lpcm.put(stream.getPid(), new LpcmProbe());
		}
		probeLpcm(m2ts, lpcm);
		var tracks = pmtStreams.values().stream().filter(stream -> stream.getCodingType() != null).map(stream -> {
			ClipStream clipStream = clpiStreams.get(stream.getPid());
			if (clipStream == null) {
				throw new IllegalArgumentException("M2TS PID " + stream.getPid() + " is absent from CLPI " + clpi);
			}
			if (stream.getLanguage() == null)
				stream.setLanguage(clipStream.getLanguage());
			if (stream.getCodingType().isVideo() && clipStream.getVideoFormat() != null)
				stream.setVideoFormat(clipStream.getVideoFormat());
			if (stream.getCodingType() == StreamCodingType.LPCM) {
				LpcmFormat format = lpcm.get(stream.getPid()).format;
				if (format == null)
					log.warn("No valid bounded LPCM payload found for PID {} in {}; audio format is unknown",
							stream.getPid(), m2ts);
				if (format != null && !compatibleLpcm(format, stream, clipStream)) {
					log.warn("LPCM PID {} payload conflicts with PMT/CLPI metadata in {}", stream.getPid(), m2ts);
					format = null;
				}
				// PMT values may be inferred or overwritten by an unrelated AC-3 descriptor.
				// Never retain them when the payload was unavailable or contradicted metadata.
				stream.setChannels(format == null ? null : format.channels());
				stream.setSampleRateHz(format == null ? null : format.sampleRate());
				stream.setBitrateKbps(format == null ? null : format.bitrateKbps());
			} else if (stream.getCodingType().isAudio())
				stream.setChannels(inventoryChannels(stream, clipStream));
			return new M2tsShrinkInventory.Track(stream.getPid(), stream.getCodingType(), stream.getLanguage(),
					stream.getBitrateKbps(), 0L, stream.getChannels(), stream.getSampleRateHz());
		}).toList();
		return new Metadata(new M2tsShrinkInventory(m2ts, clpi, bytes, duration90k, tracks), streamInfo,
				clipInfo.getApplicationType(), clipInfo.isAtcDelta());
	}

	private record LpcmFormat(int channels, int sampleRate, int bitrateKbps, boolean lfe) {
	}

	/**
	 * Read at most 8 MiB of transport, assembling only the first bounded PES for each LPCM PID. A probe establishes
	 * initial metadata only, not whole-stream format/timing continuity.
	 */
	private static void probeLpcm(Path source, Map<Integer, LpcmProbe> probes) throws IOException {
		if (probes.isEmpty() || probes.size() > 64)
			return;
		byte[] packet = new byte[192];
		try (InputStream input = Files.newInputStream(source)) {
			for (int n = 0; n < 8 * 1024 * 1024 / packet.length; n++) {
				if (input.readNBytes(packet, 0, packet.length) != packet.length || packet[4] != 0x47)
					break;
				int pid = ((packet[5] & 0x1f) << 8) | (packet[6] & 0xff);
				LpcmProbe probe = probes.get(pid);
				if (probe != null && !probe.done)
					probe.accept(packet);
				if (probes.values().stream().allMatch(p -> p.done))
					break;
			}
		}
	}

	private static boolean compatibleLpcm(LpcmFormat format, M2tsStreamInfo pmt, ClipStream clpi) {
		Integer layout = clpi.getAudioChannelLayout();
		if (layout != null && layout != 0 && layout != 1 && layout != 3 && layout != 6 && layout != 12)
			return false;
		if (layout != null && (layout == 1 && format.channels() != 1 || layout == 3 && format.channels() != 2
				|| (layout == 6 || layout == 12) && format.channels() < 3))
			return false;
		Integer clpiRate = clpi.getSampleRate();
		if (clpiRate != null) {
			if (clpiRate == 12 && format.sampleRate() != 48000 && format.sampleRate() != 192000
					|| clpiRate == 14 && format.sampleRate() != 48000 && format.sampleRate() != 96000)
				return false;
			int expected = switch (clpiRate) {
			case 1 -> 48000;
			case 4 -> 96000;
			case 5 -> 192000;
			case 0, 12, 14 -> 0; // Unspecified or combined rates are not exact rates.
			default -> -1;
			};
			if (expected != 0 && expected != format.sampleRate())
				return false;
		}
		Integer channels = pmt.getChannels();
		// PMT values may exclude an LFE channel; their provenance is not exposed.
		if (channels != null && channels != format.channels() && !(format.lfe() && channels + 1 == format.channels()))
			return false;
		Integer rate = pmt.getSampleRateHz();
		return rate == null || rate == format.sampleRate();
	}

	private static final class LpcmProbe {
		private byte[] pes;
		private int size;
		private int expected = -1;
		private int continuity = -1;
		private boolean started;
		private boolean done;
		private LpcmFormat format;

		private void accept(byte[] packet) {
			int flags = packet[7] & 0xff;
			int adaptation = (flags >>> 4) & 3;
			if ((packet[5] & 0x80) != 0 || (flags & 0xc0) != 0 || adaptation == 0) {
				done = true;
				return;
			}
			int offset = 8;
			if ((adaptation & 2) != 0) {
				int length = packet[offset] & 0xff;
				if (offset + 1 + length > packet.length || length > 0 && (packet[offset + 1] & 0x80) != 0) {
					done = true;
					return;
				}
				offset += 1 + length;
			}
			if ((adaptation & 1) == 0)
				return;
			if (offset >= packet.length) {
				done = true;
				return;
			}
			boolean start = (packet[5] & 0x40) != 0;
			if (!started) {
				if (!start)
					return;
				started = true;
				pes = new byte[65541];
			} else if (start || (flags & 15) != ((continuity + 1) & 15)) {
				done = true;
				return;
			}
			continuity = flags & 15;
			int previousSize = size;
			int count = Math.min(packet.length - offset, pes.length - size);
			System.arraycopy(packet, offset, pes, size, count);
			size += count;
			if (size >= 6 && expected < 0) {
				int length = (pes[4] & 0xff) << 8 | pes[5] & 0xff;
				if (pes[0] != 0 || pes[1] != 0 || pes[2] != 1 || (pes[3] & 0xff) != 0xbd || length == 0) {
					done = true;
					return;
				}
				expected = length + 6;
			}
			if (expected >= 0 && size >= expected) {
				// Bytes after the declared PES extent in this TS payload must be stuffing.
				for (int i = offset + Math.max(0, expected - previousSize); i < packet.length; i++) {
					if ((packet[i] & 0xff) != 0xff) {
						done = true;
						return;
					}
				}
				format = parseLpcmPes(pes, expected);
				done = true;
			}
		}
	}

	private static LpcmFormat parseLpcmPes(byte[] pes, int size) {
		if (size < 13 || (pes[6] & 0xf0) != 0x80)
			return null;
		int timestampFlags = (pes[7] & 0xc0) >>> 6;
		int optionalLength = pes[8] & 0xff;
		if (timestampFlags < 2 || timestampFlags == 2 && optionalLength < 5
				|| timestampFlags == 3 && optionalLength < 10 || 9 + optionalLength > size)
			return null;
		if (!validTimestamp(pes, 9, timestampFlags) || timestampFlags == 3 && (!validTimestamp(pes, 14, 1)
				|| PesTimestampParser.decodeTimestamp(pes, 9) != PesTimestampParser.decodeTimestamp(pes, 14)))
			return null;
		int offset = 9 + optionalLength;
		if (offset + 4 > size)
			return null;
		int length = (pes[offset] & 0xff) << 8 | pes[offset + 1] & 0xff;
		int assignment = (pes[offset + 2] & 0xff) >>> 4;
		// Retention can support other assignments/depths, but channel count alone cannot
		// establish that those formats are safe to convert. Report them as unknown.
		int channels = switch (assignment) {
		case 3 -> 2;
		case 9 -> 6;
		case 11 -> 8;
		default -> 0;
		};
		int rate = switch (pes[offset + 2] & 15) {
		case 1 -> 48000;
		case 4 -> 96000;
		case 5 -> 192000;
		default -> 0;
		};
		int depth = (pes[offset + 3] & 0xff) >>> 6;
		int storageBits = switch (depth) {
		case 1 -> 16;
		case 3 -> 24;
		default -> 0;
		};
		int frameBytes = ((channels + 1) & ~1) * storageBits / 8;
		if (rate == 0 || frameBytes == 0 || length == 0 || length % frameBytes != 0 || offset + 4 + length != size)
			return null;
		return new LpcmFormat(channels, rate, ((channels + 1) & ~1) * rate * storageBits / 1000,
				assignment == 9 || assignment == 11);
	}

	private static boolean validTimestamp(byte[] pes, int offset, int prefix) {
		return (pes[offset] & 0xf0) == prefix << 4 && (pes[offset] & 1) != 0 && (pes[offset + 2] & 1) != 0
				&& (pes[offset + 4] & 1) != 0;
	}

	private static Integer inventoryChannels(M2tsStreamInfo stream, ClipStream clipStream) {
		Integer layout = clipStream.getAudioChannelLayout();
		// CLPI 0x06 means multi-channel, not necessarily 5.1; 0x0c combines a stereo core with
		// a multi-channel extension, not necessarily 7.1. Neither gives an exact channel count.
		Integer clpiChannels = layout == null ? null : switch (layout) {
		case 0x01 -> 1;
		case 0x03 -> 2;
		default -> null;
		};
		Integer pmtChannels = stream.getChannels();
		if (clpiChannels != null) {
			// The ATSC AC-3 descriptor's channel count excludes LFE. A disagreement with CLPI
			// is ambiguous rather than evidence that either source is safe to downmix.
			if (pmtChannels != null && !pmtChannels.equals(clpiChannels))
				return null;
			return clpiChannels;
		}
		// PMT channel provenance is not exposed: even LPCM's recognized stereo registration
		// can be overwritten by an ATSC descriptor. Do not treat it as an exact count here.
		return null;
	}

	private static void requireReadableFile(Path path, String kind) throws IOException {
		if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
			throw new IOException(kind + " must be a readable regular file: " + path);
		}
	}
}
