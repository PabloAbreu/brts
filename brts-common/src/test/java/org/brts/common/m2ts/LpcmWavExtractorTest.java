/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/test/java/org/brts/common/m2ts/LpcmWavExtractorTest.java' is part of BRTS.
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

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.brts.common.utils.ProcessUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LpcmWavExtractorTest {
	@TempDir
	Path temp;

	@Test
	void commandSelectsOnlyThePidAndUsesStrictLocalInputAndRf64() {
		List<String> command = LpcmWavExtractor.ffmpegCommand(Path.of("/tmp/input ; literal"), 0x1101,
				Path.of("/tmp/output ; literal"), "pcm_s24le");
		assertThat(command).containsSubsequence("-nostdin", "-hide_banner", "-loglevel", "error", "-xerror",
				"-err_detect", "explode", "-protocol_whitelist", "file", "-f", "mpegts", "-i", "/tmp/input ; literal",
				"-map", "0:i:0x1101");
		assertThat(command).containsSubsequence("-c:a", "pcm_s24le", "-rf64", "auto", "-f", "wav", "-n",
				"/tmp/output ; literal");
	}

	@Test
	void independentlyMapsEveryChannelAndReversesEachSample() {
		byte[] six = { 0, 0, 0, 0, 1, 11, 2, 12, 3, 13, 4, 14, 5, 15, 6, 16 };
		assertThat(LpcmWavExtractor.wavSamples(six, 6, 2)).containsExactly(11, 1, 12, 2, 13, 3, 16, 6, 14, 4, 15, 5);
		byte[] eight = { 0, 0, 0, 0, 1, 11, 21, 2, 12, 22, 3, 13, 23, 4, 14, 24, 5, 15, 25, 6, 16, 26, 7, 17, 27, 8, 18,
				28 };
		assertThat(LpcmWavExtractor.wavSamples(eight, 8, 3)).containsExactly(21, 11, 1, 22, 12, 2, 23, 13, 3, 28, 18, 8,
				25, 15, 5, 26, 16, 6, 24, 14, 4, 27, 17, 7);
	}

	@Test
	void validatesPesLengthAndTimestampMarkersBeforeDemuxing() throws Exception {
		byte[] pes = { 0, 0, 1, (byte) 0xbd, 0, 16, (byte) 0x80, (byte) 0x80, 5, 0x21, 0, 1, 0, 1, 0, 4, 0x31, 0x40, 0,
				1, 0, 2 };
		byte[] packet = transport(pes);
		Path source = Files.write(temp.resolve("pes.m2ts"), packet);
		assertThat(LpcmWavExtractor.validateTransport(source, 0x1100)).isEqualTo(1);
		pes[5]++; // A whole TS packet remains, but its PES is truncated.
		Files.write(source, transport(pes));
		assertThatThrownBy(() -> LpcmWavExtractor.validateTransport(source, 0x1100)).isInstanceOf(IOException.class)
				.hasMessageContaining("Incomplete");
		pes[5]--;
		pes[11] = 0;
		Files.write(source, transport(pes));
		assertThatThrownBy(() -> LpcmWavExtractor.validateTransport(source, 0x1100)).isInstanceOf(IOException.class)
				.hasMessageContaining("timestamp");
	}

	@Test
	void readsAndValidatesSparseRf64BeyondFourGigabytes() throws Exception {
		Path wav = temp.resolve("large.rf64");
		long dataLength = 0x1_0000_0000L, size = 56 + dataLength;
		ByteBuffer header = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN);
		header.put(new byte[] { 'R', 'F', '6', '4' }).putInt(-1).put(new byte[] { 'W', 'A', 'V', 'E' });
		header.put(new byte[] { 'd', 's', '6', '4' }).putInt(28).putLong(size - 8).putLong(dataLength).putLong(42)
				.putInt(0);
		header.put(new byte[] { 'd', 'a', 't', 'a' }).putInt(-1);
		try (RandomAccessFile file = new RandomAccessFile(wav.toFile(), "rw")) {
			file.write(header.array());
			file.setLength(size);
		}
		assertThat(LpcmWavExtractor.wavData(wav, 42)).isEqualTo(new LpcmWavExtractor.WavData(56, dataLength));
		assertThatThrownBy(() -> LpcmWavExtractor.wavData(wav, 41)).isInstanceOf(IOException.class)
				.hasMessageContaining("RF64 sizes");
		try (RandomAccessFile file = new RandomAccessFile(wav.toFile(), "rw")) {
			file.setLength(size - 1);
		}
		assertThatThrownBy(() -> LpcmWavExtractor.wavData(wav, 42)).isInstanceOf(IOException.class);
	}

	@Test
	void extractsSyntheticMultichannelSamplesAndRejectsBadTimestamps() throws Exception {
		assumeFfmpeg();
		for (int channels : new int[] { 2, 6, 8 }) {
			for (int bits : new int[] { 16, 24 }) {
				Path source = synthetic(channels, bits, false);
				Path output = temp.resolve("synthetic-" + channels + "-" + bits + ".wav");
				new LpcmWavExtractor().extract(source, 0x1100, output);
				assertThat(output).exists();
			}
		}
		Path broken = synthetic(2, 16, true), output = temp.resolve("bad-time.wav");
		assertThatThrownBy(() -> new LpcmWavExtractor().extract(broken, 0x1100, output)).isInstanceOf(IOException.class)
				.hasMessageContaining("timestamp");
		assertThat(output).doesNotExist();
		byte[] conflicting = Files.readAllBytes(synthetic(6, 16, false));
		int oldPmt = 192 + 9 + (conflicting[192 + 8] & 255);
		int pmt = oldPmt - 10;
		System.arraycopy(conflicting, oldPmt, conflicting, pmt, 28);
		conflicting[192 + 8] -= 10;
		// Add a known stereo HDMV stream descriptor to the synthetic 5.1 payload.
		conflicting[pmt + 3] = 34;
		conflicting[pmt + 22] = (byte) 0xf0;
		conflicting[pmt + 23] = 10;
		byte[] descriptor = { 5, 8, 'H', 'D', 'M', 'V', (byte) 0xff, (byte) 0x80, 0x31, 0x7f };
		System.arraycopy(descriptor, 0, conflicting, pmt + 24, descriptor.length);
		byte[] pmtBytes = java.util.Arrays.copyOfRange(conflicting, pmt + 1, pmt + 34);
		System.arraycopy(section(pmtBytes), pmtBytes.length, conflicting, pmt + 34, 4);
		Path mismatch = Files.write(temp.resolve("mismatch.m2ts"), conflicting);
		Path rejected = temp.resolve("mismatch.wav");
		assertThatThrownBy(() -> new LpcmWavExtractor().extract(mismatch, 0x1100, rejected))
				.isInstanceOf(IOException.class).hasMessageContaining("disagrees");
		assertThat(rejected).doesNotExist();
	}

	private Path synthetic(int channels, int bits, boolean badTime) throws IOException {
		ByteArrayOutputStream transport = new ByteArrayOutputStream();
		byte[] pat = section(new byte[] { 0, (byte) 0xb0, 13, 0, 1, (byte) 0xc1, 0, 0, 0, 1, (byte) 0xe1, 0 });
		byte[] pmt = section(new byte[] { 2, (byte) 0xb0, 24, 0, 1, (byte) 0xc1, 0, 0, (byte) 0xf1, 0, (byte) 0xf0, 6,
				5, 4, 'H', 'D', 'M', 'V', (byte) 0x80, (byte) 0xf1, 0, (byte) 0xf0, 0 });
		writePackets(transport, 0, concat(new byte[] { 0 }, pat), 0);
		writePackets(transport, 0x100, concat(new byte[] { 0 }, pmt), 0);
		int continuity = 0, bytes = 48 * channels * (bits / 8);
		for (int n = 0; n < 30; n++) {
			byte[] pes = new byte[18 + bytes];
			pes[2] = 1;
			pes[3] = (byte) 0xbd;
			int len = pes.length - 6;
			pes[4] = (byte) (len >> 8);
			pes[5] = (byte) len;
			pes[6] = (byte) 0x80;
			pes[7] = (byte) 0x80;
			pes[8] = 5;
			long pts = 90_000 + n * 90L + (badTime && n == 15 ? 1000 : 0);
			pes[9] = (byte) (0x21 | ((pts >> 29) & 0x0e));
			pes[10] = (byte) (pts >> 22);
			pes[11] = (byte) (((pts >> 14) & 0xfe) | 1);
			pes[12] = (byte) (pts >> 7);
			pes[13] = (byte) (((pts << 1) & 0xfe) | 1);
			pes[14] = (byte) (bytes >> 8);
			pes[15] = (byte) bytes;
			pes[16] = (byte) ((channels == 2 ? 3 : channels == 6 ? 9 : 11) << 4 | 1);
			pes[17] = (byte) (bits == 16 ? 0x40 : 0xc0);
			for (int i = 0; i < bytes; i++)
				pes[18 + i] = (byte) (n * 17 + i * 31);
			continuity = writePackets(transport, 0x1100, pes, continuity);
		}
		return Files.write(temp.resolve("synthetic.m2ts"), transport.toByteArray());
	}

	private static byte[] concat(byte[] a, byte[] b) {
		byte[] result = java.util.Arrays.copyOf(a, a.length + b.length);
		System.arraycopy(b, 0, result, a.length, b.length);
		return result;
	}

	private static byte[] section(byte[] bytes) {
		int crc = -1;
		for (byte b : bytes) {
			crc ^= (b & 255) << 24;
			for (int bit = 0; bit < 8; bit++)
				crc = (crc << 1) ^ (crc < 0 ? 0x04c11db7 : 0);
		}
		return concat(bytes, new byte[] { (byte) (crc >> 24), (byte) (crc >> 16), (byte) (crc >> 8), (byte) crc });
	}

	private static int writePackets(ByteArrayOutputStream out, int pid, byte[] data, int continuity) {
		for (int offset = 0; offset < data.length;) {
			int count = Math.min(184, data.length - offset);
			byte[] packet = new byte[192];
			packet[4] = 0x47;
			packet[5] = (byte) ((pid >> 8) | (offset == 0 ? 0x40 : 0));
			packet[6] = (byte) pid;
			packet[7] = (byte) ((count == 184 ? 0x10 : 0x30) | (continuity++ & 15));
			int payload = 8;
			if (count < 184) {
				int adaptation = 183 - count;
				packet[8] = (byte) adaptation;
				if (adaptation > 0)
					java.util.Arrays.fill(packet, 10, 9 + adaptation, (byte) 0xff);
				payload = 9 + adaptation;
			}
			System.arraycopy(data, offset, packet, payload, count);
			out.writeBytes(packet);
			offset += count;
		}
		return continuity;
	}

	private static byte[] transport(byte[] pes) {
		byte[] packet = new byte[192];
		packet[4] = 0x47;
		packet[5] = 0x51;
		packet[6] = 0;
		packet[7] = 0x30;
		packet[8] = (byte) (183 - pes.length);
		System.arraycopy(pes, 0, packet, 9 + (packet[8] & 255), pes.length);
		return packet;
	}

	@Test
	void selectsExactPidAndPreservesSamplesForBothBitDepths() throws Exception {
		Path first = tone("first ; literal", "stereo", 2, 16, 113);
		Path second = tone("second", "stereo", 2, 24, 317);
		Path m2ts = mux(first, second);
		assertSamples(m2ts, 0x1100, first, 16);
		assertSamples(m2ts, 0x1101, second, 24);
		Path output = temp.resolve("exists.wav");
		Files.writeString(output, "keep");
		assertThatThrownBy(() -> new LpcmWavExtractor().extract(m2ts, 0x1100, output))
				.isInstanceOf(java.nio.file.FileAlreadyExistsException.class);
		assertThat(Files.readString(output)).isEqualTo("keep");
		Path symlink = Files.createSymbolicLink(temp.resolve("link.wav"), temp.resolve("missing-target"));
		assertThatThrownBy(() -> new LpcmWavExtractor().extract(m2ts, 0x1100, symlink))
				.isInstanceOf(java.nio.file.FileAlreadyExistsException.class);
		assertThat(symlink).isSymbolicLink();
		Path absent = temp.resolve("absent.wav");
		assertThatThrownBy(() -> new LpcmWavExtractor().extract(m2ts, 0x1102, absent)).isInstanceOf(IOException.class);
		assertThat(absent).doesNotExist();
		assertThatThrownBy(() -> new LpcmWavExtractor().extract(m2ts, 0x1100, absent, "0".repeat(64)))
				.isInstanceOf(IOException.class).hasMessageContaining("SHA-256 mismatch");
		assertThat(absent).doesNotExist();
	}

	@Test
	void preservesDistinctMultichannelSamples() throws Exception {
		Path first = tone("surround", "5.1", 6, 24, 101);
		Path second = tone("wide", "7.1", 8, 24, 103);
		Path m2ts = mux(first, second);
		assertSamples(m2ts, 0x1100, first, 24);
		assertSamples(m2ts, 0x1101, second, 24);
	}

	@Test
	void preservesHighSampleRates() throws Exception {
		Path first = tone("96khz", "stereo", 2, 24, 111, 96000);
		Path second = tone("192khz", "stereo", 2, 24, 117, 192000);
		Path m2ts = mux(first, second);
		assertSamples(m2ts, 0x1100, first, 24);
		assertSamples(m2ts, 0x1101, second, 24);
	}

	@Test
	void rejectsNonLpcmPid() throws Exception {
		assumeFfmpeg();
		Path source = temp.resolve("ac3.m2ts"), output = temp.resolve("ac3.wav");
		run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=duration=1:sample_rate=48000", "-c:a", "ac3",
				"-mpegts_m2ts_mode", "1", source.toString());
		assertThatThrownBy(() -> new LpcmWavExtractor().extract(source, 0x1100, output))
				.isInstanceOf(IOException.class);
		assertThat(output).doesNotExist();
	}

	@Test
	void rejectsInvalidPidBeforeTouchingPaths() {
		assertThatThrownBy(() -> new LpcmWavExtractor().extract(temp.resolve("missing"), 0x2000, temp.resolve("out")))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void rejectsUnsupportedAndTruncatedPacketsWithoutPublishing() throws Exception {
		Path source = mux(tone("tone", "stereo", 2, 16, 113));
		byte[] bytes = Files.readAllBytes(source);
		int offset = -1;
		for (int i = 0; i + 4 < bytes.length; i++) {
			if ((bytes[i] & 255) == 0x03 && (bytes[i + 1] & 255) == 0xc0 && (bytes[i + 2] & 255) == 0x31
					&& (bytes[i + 3] & 255) == 0x40) {
				offset = i;
				break;
			}
		}
		assertThat(offset).isGreaterThanOrEqualTo(0);
		Path truncated = Files.write(temp.resolve("truncated.m2ts"), java.util.Arrays.copyOf(bytes, bytes.length - 1));
		bytes[offset + 3] = (byte) 0x80; // unsupported 20-bit source
		Path unsupported = Files.write(temp.resolve("unsupported.m2ts"), bytes);
		Path output = temp.resolve("rejected.wav");
		assertThatThrownBy(() -> new LpcmWavExtractor().extract(unsupported, 0x1100, output))
				.isInstanceOf(IOException.class);
		assertThat(output).doesNotExist();
		assertThatThrownBy(() -> new LpcmWavExtractor().extract(truncated, 0x1100, output))
				.isInstanceOf(IOException.class);
		assertThat(output).doesNotExist();
		byte[] continuity = Files.readAllBytes(source);
		int seen = 0;
		for (int i = 0; i < continuity.length; i += 192) {
			int pid = ((continuity[i + 5] & 31) << 8) | (continuity[i + 6] & 255);
			if (pid == 0x1100 && (continuity[i + 7] & 0x10) != 0 && ++seen == 2) {
				continuity[i + 7] ^= 1;
				break;
			}
		}
		assertThat(seen).isEqualTo(2);
		Path broken = Files.write(temp.resolve("continuity.m2ts"), continuity);
		assertThatThrownBy(() -> new LpcmWavExtractor().extract(broken, 0x1100, output)).isInstanceOf(IOException.class)
				.hasMessageContaining("continuity");
		assertThat(output).doesNotExist();
	}

	private Path tone(String name, String layout, int channels, int bits, int frequency) throws Exception {
		return tone(name, layout, channels, bits, frequency, 48000);
	}

	private Path tone(String name, String layout, int channels, int bits, int frequency, int rate) throws Exception {
		assumeFfmpeg();
		StringBuilder expression = new StringBuilder();
		for (int i = 0; i < channels; i++) {
			if (i > 0)
				expression.append('|');
			expression.append("0.1*sin(2*PI*").append(frequency * (i + 1)).append("*t)");
		}
		expression.append(":s=").append(rate).append(":d=0.25:c=").append(layout);
		Path wav = temp.resolve(name + ".wav");
		run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "aevalsrc=" + expression, "-c:a", "pcm_s" + bits + "le",
				wav.toString());
		return wav;
	}

	private Path mux(Path... wavs) throws Exception {
		String muxer = System.getProperty("brts.test.tsmuxer", "tsMuxeR");
		assumeTrue(ProcessUtils.findFullPath(muxer) != null || Files.isExecutable(Path.of(muxer)),
				"tsMuxeR unavailable");
		StringBuilder meta = new StringBuilder("MUXOPT --no-pcr-on-video-pid --new-audio-pes --vbr --vbv-len=500\n");
		for (Path wav : wavs)
			meta.append("A_LPCM, \"").append(wav).append("\", lang=eng\n");
		Path descriptor = Files.writeString(temp.resolve("mux.meta"), meta.toString());
		Path output = temp.resolve("fixture.m2ts");
		run(muxer, descriptor.toString(), output.toString());
		return output;
	}

	private void assertSamples(Path m2ts, int pid, Path reference, int bits) throws Exception {
		Path wav = temp.resolve(String.format("pid_%04x ; literal.wav", pid));
		new LpcmWavExtractor().extract(m2ts, pid, wav);
		Path expected = temp.resolve("expected.raw"), actual = temp.resolve("actual.raw");
		for (Path[] pair : List.of(new Path[] { reference, expected }, new Path[] { wav, actual }))
			run("ffmpeg", "-v", "error", "-y", "-i", pair[0].toString(), "-f", "s" + bits + "le", pair[1].toString());
		assertThat(Files.readAllBytes(actual)).isEqualTo(Files.readAllBytes(expected));
	}

	private static void run(String... args) throws IOException {
		ProcessUtils.run(new ArrayList<>(List.of(args)), args[0], "generating LPCM test media");
	}

	private static void assumeFfmpeg() {
		assumeTrue(ProcessUtils.findFullPath("ffmpeg") != null && ProcessUtils.findFullPath("ffprobe") != null,
				"ffmpeg and ffprobe are required");
	}
}
