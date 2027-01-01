/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/main/java/org/brts/common/m2ts/LpcmWavExtractor.java' is part of BRTS.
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
package org.brts.common.m2ts;

import static org.bytedeco.ffmpeg.global.avcodec.*;
import static org.bytedeco.ffmpeg.global.avformat.*;
import static org.bytedeco.ffmpeg.global.avutil.*;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;

import org.brts.common.json.JsonMapperFactory;
import org.brts.common.m2ts.model.M2tsStreamInfo;
import org.brts.common.model.StreamCodingType;
import org.brts.common.utils.ProcessUtils;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avformat.AVFormatContext;
import org.bytedeco.ffmpeg.avformat.AVStream;
import org.bytedeco.ffmpeg.avutil.AVDictionary;

import com.fasterxml.jackson.databind.JsonNode;

/** Separate, probeable output; never substitutes for the timing extractor's PES bytes. */
public final class LpcmWavExtractor {

	private record Format(int rate, int channels, int bits, String layout, int header) {
		String codec() {
			return bits == 16 ? "pcm_s16le" : "pcm_s24le";
		}
	}

	private record Validated(Format format, long samples, byte[] digest) {
	}

	record WavData(long offset, long length) {
	}

	/**
	 * Decode a single M2TS PID to PCM WAV (automatically RF64 above 4 GiB). Only validated 16/24-bit stereo, 5.1(side),
	 * and 7.1 are accepted. The output is published without replacing an existing path, using a hard link in the
	 * destination directory; filesystems without atomic hard-link creation fail rather than overwrite. WAV carries
	 * samples, not the original M2TS presentation timestamps.
	 */
	public void extract(Path source, int pid, Path destination) throws IOException {
		extract(source, pid, destination, null);
	}

	/** As {@link #extract(Path, int, Path)}, with an optional source SHA-256 checked before publication. */
	public void extract(Path source, int pid, Path destination, String expectedSourceSha256) throws IOException {
		if (pid <= 0 || pid > 0x1ffe)
			throw new IllegalArgumentException("Invalid transport PID: " + pid);
		Path input = source.toRealPath();
		Path output = destination.toAbsolutePath().normalize();
		if (Files.exists(output, LinkOption.NOFOLLOW_LINKS))
			throw new java.nio.file.FileAlreadyExistsException(output.toString());
		BasicFileAttributes before = Files.readAttributes(input, BasicFileAttributes.class);
		if (!before.isRegularFile())
			throw new IOException("Not a regular M2TS file: " + input);
		if (before.size() == 0 || before.size() % 192 != 0)
			throw new IOException("Empty or truncated M2TS transport: " + input);
		SourceFingerprint.verify(input, expectedSourceSha256);
		long pesCount = validateTransport(input, pid);
		Validated validated = validatePackets(input, pid, pesCount);
		validateDeclaredFormat(input, pid, validated.format());
		probeSource(input, pid, validated.format());
		Path parent = output.getParent();
		Files.createDirectories(parent);
		Path work = Files.createTempDirectory(parent, ".brts-lpcm-");
		Path temp = work.resolve("audio.wav");
		try {
			ProcessUtils.run(ffmpegCommand(input, pid, temp, validated.format().codec()), "ffmpeg", "extracting LPCM");
			probeOutput(temp, validated);
			verifySamples(temp, validated);
			BasicFileAttributes after = Files.readAttributes(input, BasicFileAttributes.class);
			if (before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime())
					|| !java.util.Objects.equals(before.fileKey(), after.fileKey()))
				throw new IOException("Source changed during LPCM extraction: " + input);
			SourceFingerprint.verify(input, expectedSourceSha256);
			Files.createLink(output, temp);
		} finally {
			try {
				Files.deleteIfExists(temp);
			} finally {
				Files.deleteIfExists(work);
			}
		}
	}

	static List<String> ffmpegCommand(Path input, int pid, Path output, String codec) {
		return List.of("ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-xerror", "-err_detect", "explode",
				"-protocol_whitelist", "file", "-f", "mpegts", "-i", input.toString(), "-map",
				String.format("0:i:0x%x", pid), "-vn", "-sn", "-dn", "-c:a", codec, "-rf64", "auto", "-f", "wav", "-n",
				output.toString());
	}

	static long validateTransport(Path source, int pid) throws IOException {
		try (InputStream input = new BufferedInputStream(Files.newInputStream(source))) {
			byte[] packet = new byte[192];
			int continuity = -1;
			long index = 0, pesCount = 0;
			ByteArrayOutputStream pes = null;
			int count;
			while ((count = input.readNBytes(packet, 0, packet.length)) != 0) {
				if (count != 192 || (packet[4] & 255) != 0x47)
					throw new IOException("Invalid M2TS packet " + index + " in " + source);
				int packetPid = ((packet[5] & 31) << 8) | (packet[6] & 255);
				if (packetPid == pid) {
					int control = (packet[7] >>> 4) & 3;
					if ((packet[5] & 0x80) != 0 || (packet[7] & 0xc0) != 0 || control == 0)
						throw new IOException("Corrupt or scrambled LPCM PID " + pid + " at packet " + index);
					if ((control & 2) != 0) {
						int length = packet[8] & 255;
						if (length > 183 || control == 2 && length != 183 || control == 3 && length >= 183
								|| length > 0 && (packet[9] & 0x80) != 0)
							throw new IOException("Invalid or discontinuous LPCM PID " + pid + " at packet " + index);
					}
					if ((control & 1) != 0) {
						int next = packet[7] & 15;
						if (continuity >= 0 && next != ((continuity + 1) & 15))
							throw new IOException("LPCM PID " + pid + " continuity error at packet " + index);
						continuity = next;
						int offset = 8 + ((control & 2) != 0 ? 1 + (packet[8] & 255) : 0);
						if ((packet[5] & 0x40) != 0) {
							if (pes != null) {
								validatePes(pes.toByteArray(), pid);
								pesCount++;
							}
							pes = new ByteArrayOutputStream();
						} else if (pes == null) {
							throw new IOException("LPCM PID " + pid + " starts without a PES header");
						}
						if (pes.size() + packet.length - offset > 65541 + 183)
							throw new IOException("Oversized LPCM PES for PID " + pid);
						pes.write(packet, offset, packet.length - offset);
					}
				}
				index++;
			}
			if (pes != null) {
				validatePes(pes.toByteArray(), pid);
				pesCount++;
			}
			return pesCount;
		}
	}

	private static void validatePes(byte[] pes, int pid) throws IOException {
		if (pes.length < 14 || pes[0] != 0 || pes[1] != 0 || pes[2] != 1 || (pes[3] & 255) != 0xbd
				|| (pes[6] & 0xf0) != 0x80)
			throw new IOException("Invalid LPCM PES header for PID " + pid);
		int length = ((pes[4] & 255) << 8) | (pes[5] & 255);
		int end = length + 6, headerEnd = 9 + (pes[8] & 255);
		int flags = (pes[7] >>> 6) & 3;
		if (length == 0 || end > pes.length || headerEnd + 4 > end || flags < 2
				|| (pes[8] & 255) < (flags == 3 ? 10 : 5))
			throw new IOException("Incomplete or untimed LPCM PES for PID " + pid);
		validateTimestamp(pes, 9, flags == 3 ? 3 : 2, pid);
		if (flags == 3)
			validateTimestamp(pes, 14, 1, pid);
		for (int i = end; i < pes.length; i++)
			if ((pes[i] & 255) != 0xff)
				throw new IOException("Unexpected bytes after LPCM PES for PID " + pid);
	}

	private static void validateTimestamp(byte[] pes, int offset, int prefix, int pid) throws IOException {
		if ((pes[offset] & 0xf1) != ((prefix << 4) | 1) || (pes[offset + 2] & 1) == 0 || (pes[offset + 4] & 1) == 0)
			throw new IOException("Invalid LPCM PES timestamp for PID " + pid);
	}

	private static Validated validatePackets(Path source, int pid, long pesCount) throws IOException {
		AVFormatContext context = new AVFormatContext(null);
		if (avformat_open_input(context, source.toString(), av_find_input_format("mpegts"), null) < 0)
			throw new IOException("Cannot open M2TS: " + source);
		try {
			if (avformat_find_stream_info(context, (AVDictionary) null) < 0)
				throw new IOException("Cannot probe M2TS: " + source);
			AVStream selected = null;
			for (int i = 0; i < context.nb_streams(); i++) {
				AVStream stream = context.streams(i);
				if (stream.id() == pid) {
					if (selected != null)
						throw new IOException("Ambiguous PID " + pid);
					selected = stream;
				}
			}
			if (selected == null || selected.codecpar().codec_id() != AV_CODEC_ID_PCM_BLURAY)
				throw new IOException("PID " + pid + " is absent or not Blu-ray LPCM in " + source);
			int num = selected.time_base().num(), den = selected.time_base().den();
			if (num <= 0 || den <= 0)
				throw new IOException("Invalid LPCM time base for PID " + pid);
			AVPacket packet = av_packet_alloc();
			if (packet == null || packet.isNull())
				throw new IOException("Cannot allocate FFmpeg packet");
			try {
				Format format = null;
				long samples = 0, firstPts = 0, previousPts = Long.MIN_VALUE, packets = 0;
				MessageDigest digest = SourceFingerprint.newDigest();
				int result;
				while ((result = av_read_frame(context, packet)) >= 0) {
					try {
						if (packet.stream_index() != selected.index())
							continue;
						if ((packet.flags() & AV_PKT_FLAG_CORRUPT) != 0 || packet.size() < 4
								|| packet.pts() == AV_NOPTS_VALUE
								|| packet.dts() != AV_NOPTS_VALUE && packet.dts() != packet.pts()
								|| packets > 0 && packet.pts() <= previousPts)
							throw new IOException("Corrupt or untimed LPCM packet for PID " + pid);
						previousPts = packet.pts();
						packets++;
						int size = (packet.data().get(0) & 255) * 256 + (packet.data().get(1) & 255);
						int header = ((packet.data().get(2) & 255) << 8) | (packet.data().get(3) & 255);
						Format current = format(header);
						if (format == null) {
							format = current;
							firstPts = packet.pts();
						} else if (!format.equals(current))
							throw new IOException("Changing LPCM format for PID " + pid);
						int frameBytes = format.channels() * (format.bits() / 8);
						if (size != packet.size() - 4 || size == 0 || size % frameBytes != 0)
							throw new IOException("Invalid LPCM payload size for PID " + pid);
						BigInteger expected = BigInteger.valueOf(samples).multiply(BigInteger.valueOf(den));
						BigInteger actual = BigInteger.valueOf(packet.pts()).subtract(BigInteger.valueOf(firstPts))
								.multiply(BigInteger.valueOf((long) num * format.rate()));
						if (actual.subtract(expected).abs()
								.compareTo(BigInteger.valueOf((long) num * format.rate())) > 0)
							throw new IOException("Discontinuous LPCM timestamps for PID " + pid);
						byte[] data = new byte[packet.size()];
						packet.data().get(data);
						digest.update(wavSamples(data, format.channels(), format.bits() / 8));
						try {
							samples = Math.addExact(samples, size / frameBytes);
						} catch (ArithmeticException e) {
							throw new IOException("LPCM sample count overflow for PID " + pid, e);
						}
					} finally {
						av_packet_unref(packet);
					}
				}
				if (result != AVERROR_EOF || format == null || samples == 0 || packets != pesCount)
					throw new IOException("Incomplete or empty LPCM stream for PID " + pid);
				return new Validated(format, samples, digest.digest());
			} finally {
				av_packet_free(packet);
			}
		} finally {
			avformat_close_input(context);
		}
	}

	private static Format format(int header) throws IOException {
		int assignment = header >>> 12, rateCode = (header >>> 8) & 15, depth = (header >>> 6) & 3;
		int channels = switch (assignment) {
		case 3 -> 2;
		case 9 -> 6;
		case 11 -> 8;
		default -> 0;
		};
		int rate = switch (rateCode) {
		case 1 -> 48000;
		case 4 -> 96000;
		case 5 -> 192000;
		default -> 0;
		};
		int bits = switch (depth) {
		case 1 -> 16;
		case 3 -> 24;
		default -> 0;
		};
		if (channels == 0 || rate == 0 || bits == 0 || (header & 0x3f) != 0)
			throw new IOException(String.format("Unsupported LPCM header 0x%04x", header));
		return new Format(rate, channels, bits, channels == 2 ? "stereo" : channels == 6 ? "5.1(side)" : "7.1", header);
	}

	private static void validateDeclaredFormat(Path source, int pid, Format format) throws IOException {
		var streams = new M2tsParser().parse(source).getStreams();
		List<M2tsStreamInfo> matches = streams == null ? List.of()
				: streams.stream().filter(stream -> stream.getPid() == pid).toList();
		if (matches.size() != 1 || matches.get(0).getCodingType() != StreamCodingType.LPCM
				|| matches.get(0).getStreamTypeByte() != 0x80)
			throw new IOException("PID " + pid + " is not uniquely declared as LPCM in the PMT");
		M2tsStreamInfo stream = matches.get(0);
		if (stream.getChannels() != null && stream.getChannels() > 0 && stream.getChannels() != format.channels()
				|| stream.getSampleRateHz() != null && stream.getSampleRateHz() > 0
						&& stream.getSampleRateHz() != format.rate())
			throw new IOException("PMT audio format disagrees with LPCM payload for PID " + pid);
	}

	/** Convert Blu-ray big-endian channel order to the WAV order without resampling or mixing. */
	static byte[] wavSamples(byte[] packet, int channels, int bytesPerSample) {
		int[] order = switch (channels) {
		case 2 -> new int[] { 0, 1 };
		case 6 -> new int[] { 0, 1, 2, 5, 3, 4 };
		case 8 -> new int[] { 0, 1, 2, 7, 4, 5, 3, 6 };
		default -> throw new IllegalArgumentException("Unsupported channel count: " + channels);
		};
		if (bytesPerSample != 2 && bytesPerSample != 3 || packet.length < 4
				|| (packet.length - 4) % (channels * bytesPerSample) != 0)
			throw new IllegalArgumentException("Invalid LPCM sample data");
		byte[] result = new byte[packet.length - 4];
		int frameSize = channels * bytesPerSample, dst = 0;
		for (int frame = 4; frame < packet.length; frame += frameSize)
			for (int channel : order)
				for (int b = bytesPerSample - 1; b >= 0; b--)
					result[dst++] = packet[frame + channel * bytesPerSample + b];
		return result;
	}

	private static void verifySamples(Path path, Validated validated) throws IOException {
		long bytes;
		try {
			bytes = Math.multiplyExact(validated.samples(),
					(long) validated.format().channels() * (validated.format().bits() / 8));
		} catch (ArithmeticException e) {
			throw new IOException("WAV size overflow: " + path, e);
		}
		WavData data = wavData(path, validated.samples());
		if (data.length() != bytes)
			throw new IOException("WAV sample byte count mismatch: " + path);
		MessageDigest digest = SourceFingerprint.newDigest();
		try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "r")) {
			file.seek(data.offset());
			byte[] buffer = new byte[65536];
			long remaining = data.length();
			while (remaining > 0) {
				int count = file.read(buffer, 0, (int) Math.min(buffer.length, remaining));
				if (count < 0)
					throw new IOException("Truncated WAV data: " + path);
				digest.update(buffer, 0, count);
				remaining -= count;
			}
		}
		if (!Arrays.equals(digest.digest(), validated.digest()))
			throw new IOException("WAV PCM samples or channel order differ from source: " + path);
	}

	/** Locate a complete, size-consistent RIFF or RF64 data chunk, including RF64 ds64 sizes. */
	static WavData wavData(Path path, long expectedSamples) throws IOException {
		try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "r")) {
			long size = file.length();
			if (size < 12)
				throw new IOException("Truncated WAV: " + path);
			int container = file.readInt();
			long declared = readU32(file);
			if (file.readInt() != 0x57415645 || container != 0x52494646 && container != 0x52463634)
				throw new IOException("Invalid WAV container: " + path);
			boolean rf64 = container == 0x52463634;
			if (rf64 ? declared != 0xffffffffL : declared != size - 8)
				throw new IOException("Invalid WAV container size: " + path);
			long rfData = -1;
			boolean ds64 = false;
			WavData data = null;
			while (file.getFilePointer() < size) {
				if (size - file.getFilePointer() < 8)
					throw new IOException("Truncated WAV chunk: " + path);
				int id = file.readInt();
				long length = readU32(file), offset = file.getFilePointer();
				if (id == 0x64733634) { // ds64
					if (!rf64 || ds64 || length < 28 || length > size - offset)
						throw new IOException("Invalid RF64 ds64: " + path);
					long riffSize = readU64(file), dataSize = readU64(file), sampleCount = readU64(file);
					long tableLength = readU32(file);
					if (riffSize != size - 8 || dataSize < 0 || sampleCount != expectedSamples
							|| tableLength > (length - 28) / 12)
						throw new IOException("Invalid RF64 sizes: " + path);
					rfData = dataSize;
					ds64 = true;
				} else if (id == 0x64617461) { // data
					if (data != null || rf64 && (!ds64 || length != 0xffffffffL) || !rf64 && length == 0xffffffffL)
						throw new IOException("Invalid WAV data chunk: " + path);
					length = rf64 ? rfData : length;
					data = new WavData(offset, length);
				}
				if (length < 0 || length > size - offset || (length & 1) > size - offset - length)
					throw new IOException("Truncated WAV chunk: " + path);
				file.seek(offset + length + (length & 1));
			}
			if (data == null || rf64 && !ds64)
				throw new IOException("WAV data chunk missing: " + path);
			return data;
		}
	}

	private static long readU32(RandomAccessFile file) throws IOException {
		return Integer.toUnsignedLong(Integer.reverseBytes(file.readInt()));
	}

	private static long readU64(RandomAccessFile file) throws IOException {
		return Long.reverseBytes(file.readLong());
	}

	private static JsonNode probe(Path path, String inputFormat, String... entries) throws IOException {
		var args = new java.util.ArrayList<>(
				List.of("ffprobe", "-v", "error", "-protocol_whitelist", "file", "-f", inputFormat, "-show_entries"));
		args.add(String.join(",", entries));
		args.addAll(List.of("-of", "json", path.toString()));
		var result = ProcessUtils.runAndCapture(args, "ffprobe", Duration.ofMinutes(2), 1024 * 1024, 32768,
				Duration.ofSeconds(5));
		if (result.exitCode() != 0 || result.stdoutTruncated())
			throw new IOException("ffprobe failed for " + path + ": " + result.stderr());
		return JsonMapperFactory.get().readTree(result.stdout()).path("streams");
	}

	private static void probeSource(Path source, int pid, Format format) throws IOException {
		JsonNode streams = probe(source, "mpegts", "stream=id", "codec_name", "sample_fmt", "sample_rate", "channels",
				"channel_layout", "bits_per_raw_sample");
		int matches = 0;
		for (JsonNode stream : streams) {
			String id = stream.path("id").asText("");
			if (!id.equalsIgnoreCase(String.format("0x%x", pid)))
				continue;
			matches++;
			if (!"pcm_bluray".equals(stream.path("codec_name").asText()) || !matchesFormat(stream, format, false))
				throw new IOException("FFprobe source format mismatch for PID " + pid);
		}
		if (matches != 1)
			throw new IOException("FFprobe did not identify exactly one source PID " + pid);
	}

	private static void probeOutput(Path output, Validated validated) throws IOException {
		JsonNode streams = probe(output, "wav", "stream=codec_name", "sample_rate", "channels", "channel_layout",
				"bits_per_sample", "bits_per_raw_sample", "duration_ts");
		if (!streams.isArray() || streams.size() != 1)
			throw new IOException("WAV output has an unexpected stream count: " + output);
		JsonNode stream = streams.get(0);
		if (!validated.format().codec().equals(stream.path("codec_name").asText())
				|| !matchesFormat(stream, validated.format(), true)
				|| stream.path("duration_ts").asLong(-1) != validated.samples())
			throw new IOException("WAV output metadata or sample count mismatch: " + output);
	}

	private static boolean matchesFormat(JsonNode stream, Format format, boolean output) {
		String layout = stream.path("channel_layout").asText("");
		int rawBits = stream.path("bits_per_raw_sample").asInt(0);
		return stream.path("sample_rate").asInt() == format.rate()
				&& stream.path("channels").asInt() == format.channels()
				&& (layout.equals(format.layout()) || output && format.channels() == 2 && layout.isEmpty())
				&& (output ? stream.path("bits_per_sample").asInt() == format.bits()
						: format.bits() == 16 ? rawBits == 0 || rawBits == 16 : rawBits == 24)
				&& (output || stream.path("sample_fmt").asText().equals(format.bits() == 16 ? "s16" : "s32"));
	}
}
