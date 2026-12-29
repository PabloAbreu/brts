/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/test/java/org/brts/common/utils/TrueHdAc3ExtractorTest.java' is part of BRTS.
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TrueHdAc3ExtractorTest {
	@TempDir
	Path dir;

	@Test
	void copiesMixedFramesExactlyAcrossBuffersAndProfiles() throws Exception {
		byte[] stereo = ac3(0, 20, 768, 0x40); // 48 kHz, 192 kb/s
		byte[] surround = ac3(0, 36, 2560, 0xe1); // 48 kHz, 640 kb/s
		byte[] rate44100 = ac3(1, 1, 140, 0x40);
		byte[] rate32000 = ac3(2, 0, 192, 0x40);
		byte[] lossless = trueHd(8190);
		// A complete valid AC-3 frame embedded inside a TrueHD payload is not a core frame.
		System.arraycopy(stereo, 0, lossless, 11, stereo.length);
		Path source = Files.write(dir.resolve("mixed.bin"),
				join(lossless, surround, trueHd(10), stereo, rate44100, trueHd(14), rate32000));
		Path output = dir.resolve("core.ac3");

		TrueHdAc3Extractor.extract(source, output);

		assertThat(Files.readAllBytes(output)).isEqualTo(join(surround, stereo, rate44100, rate32000));
	}

	@Test
	void rejectsCorruptionAndTruncationWithoutPublishing() throws Exception {
		byte[] good = ac3(0, 20, 768, 0x40);
		byte[] corrupt = good.clone();
		corrupt[40] ^= 1;
		byte[][] invalid = { new byte[0], trueHd(10), new byte[] { 0x00, 0x01, 0, 0, 0, 0 }, new byte[] { 0x00 },
				Arrays.copyOf(good, good.length - 1), corrupt, join(good, Arrays.copyOf(trueHd(20), 12)),
				join(good, new byte[] { 0x0b, 0x77, 0, 0, (byte) 0xff, 0 }) };
		for (int i = 0; i < invalid.length; i++) {
			Path source = Files.write(dir.resolve("invalid-" + i + ".thd"), invalid[i]);
			Path output = dir.resolve("invalid-" + i + ".ac3");
			assertThatThrownBy(() -> AudioUtils.downgradeTrueHdToAc3(source, output)).isInstanceOf(IOException.class);
			assertThat(output).doesNotExist();
		}
		try (var files = Files.list(dir)) {
			assertThat(files.map(p -> p.getFileName().toString())).noneMatch(n -> n.startsWith(".truehd-to-ac3-"));
		}
	}

	@Test
	void doesNotOverwriteDestination() throws Exception {
		Path source = Files.write(dir.resolve("source.thd"), ac3(0, 20, 768, 0x40));
		Path output = Files.writeString(dir.resolve("output.ac3"), "keep");
		assertThatThrownBy(() -> AudioUtils.downgradeTrueHdToAc3(source, output))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already exists");
		assertThat(Files.readString(output)).isEqualTo("keep");
	}

	@Test
	void validatesProbedCoreBeforePublishingStandaloneOutput() throws Exception {
		Path source = Files.write(dir.resolve("source.thd"), ac3(0, 20, 768, 0x40));
		Path output = dir.resolve("core.ac3");
		for (AudioUtils.AudioInfo info : List.of(new AudioUtils.AudioInfo(10, 0x82, 2, 48_000, 192),
				new AudioUtils.AudioInfo(10, 0x81, 2, 44_100, 192), new AudioUtils.AudioInfo(10, 0x81, 0, 48_000, 192),
				new AudioUtils.AudioInfo(10, 0x81, 2, 48_000, 0))) {
			assertThatThrownBy(() -> AudioUtils.downgradeTrueHdToAc3(source, output, path -> info))
					.isInstanceOf(IOException.class).hasMessageContaining("not usable 48 kHz AC-3");
			assertThat(output).doesNotExist();
		}
		assertThatThrownBy(() -> AudioUtils.downgradeTrueHdToAc3(source, output, path -> null))
				.isInstanceOf(IOException.class).hasMessageContaining("not usable 48 kHz AC-3");
		assertThat(output).doesNotExist();
		try (var files = Files.list(dir)) {
			assertThat(files.map(p -> p.getFileName().toString())).noneMatch(n -> n.startsWith(".truehd-to-ac3-"));
		}
		AudioUtils.downgradeTrueHdToAc3(source, output, path -> new AudioUtils.AudioInfo(10, 0x81, 2, 48_000, 192));
		assertThat(Files.readAllBytes(output)).isEqualTo(Files.readAllBytes(source));
	}

	@Test
	void rejectsAmbiguousTrueHdSyncWithoutPublishing() throws Exception {
		byte[] ambiguous = trueHd(5870);
		ambiguous[0] = 0x0b;
		ambiguous[1] = 0x77;
		Path source = Files.write(dir.resolve("ambiguous.thd"), join(ac3(0, 20, 768, 0x40), ambiguous));
		Path output = dir.resolve("ambiguous.ac3");
		assertThatThrownBy(() -> AudioUtils.downgradeTrueHdToAc3(source, output)).isInstanceOf(IOException.class)
				.hasMessageContaining("ambiguous");
		assertThat(output).doesNotExist();
	}

	@Test
	void extractsRealGenerated44100HzFrames() throws Exception {
		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		assumeTrue(ffmpeg != null, "FFmpeg is needed only to generate this test fixture");
		Path reference = dir.resolve("generated.ac3");
		ProcessUtils.run(List.of(ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
				"anullsrc=channel_layout=stereo:sample_rate=44100", "-t", "0.2", "-c:a", "ac3", "-b:a", "192k", "-f",
				"ac3", reference.toString()), "ffmpeg", "generating AC-3 test frames");
		Path source = Files.write(dir.resolve("generated.thd"),
				join(trueHd(16), Files.readAllBytes(reference), trueHd(10)));
		Path output = dir.resolve("extracted.ac3");
		TrueHdAc3Extractor.extract(source, output);
		assertThat(Files.mismatch(output, reference)).isEqualTo(-1);
		Path standaloneOutput = dir.resolve("invalid-rate.ac3");
		assertThatThrownBy(() -> AudioUtils.downgradeTrueHdToAc3(source, standaloneOutput))
				.isInstanceOf(IOException.class).hasMessageContaining("not usable 48 kHz AC-3");
		assertThat(standaloneOutput).doesNotExist();
	}

	@Test
	void publishesRealGenerated48KhzCoreWithoutMetadata() throws Exception {
		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		assumeTrue(ffmpeg != null, "FFmpeg is needed only to generate this test fixture");
		Path reference = dir.resolve("generated-48k.ac3");
		ProcessUtils.run(List.of(ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
				"anullsrc=channel_layout=stereo:sample_rate=48000", "-t", "0.2", "-c:a", "ac3", "-b:a", "192k", "-f",
				"ac3", reference.toString()), "ffmpeg", "generating AC-3 test frames");
		Path source = Files.write(dir.resolve("generated-48k.thd"),
				join(trueHd(16), Files.readAllBytes(reference), trueHd(10)));
		Path output = dir.resolve("standalone.ac3");
		AudioUtils.downgradeTrueHdToAc3(source, output);
		assertThat(Files.mismatch(output, reference)).isEqualTo(-1);
	}

	@Test
	void matchesExternalEac3toReference() throws Exception {
		String input = System.getProperty("brts.truehd.test.source");
		String reference = System.getProperty("brts.truehd.test.reference");
		assumeTrue(input != null && reference != null, "External TrueHD and eac3to reference paths are not configured");
		Path output = dir.resolve("reference-check.ac3");
		AudioUtils.downgradeTrueHdToAc3(Path.of(input), output);
		assertThat(Files.mismatch(output, Path.of(reference))).isEqualTo(-1);
	}

	private static byte[] trueHd(int size) {
		byte[] data = new byte[size];
		data[0] = (byte) (0x80 | ((size / 2) >>> 8));
		data[1] = (byte) (size / 2);
		return data;
	}

	/** Synthetic frame with valid AC-3 header and CRCs; audio payload is deliberately not decoded. */
	private static byte[] ac3(int fscod, int sizeCode, int size, int channelBits) {
		byte[] frame = new byte[size];
		frame[0] = 0x0b;
		frame[1] = 0x77;
		frame[4] = (byte) ((fscod << 6) | sizeCode);
		frame[5] = 0x40;
		frame[6] = (byte) channelBits;
		int split = ((size >> 2) + (size >> 4)) * 2;
		int crc = crc(frame, 4, split);
		// Undo the zero-byte shifts of the CRC field to place CRC1 at the frame's start.
		for (int i = 0; i < (split - 2) * 8; i++)
			crc = ((crc ^ ((crc & 1) != 0 ? 0x8005 : 0)) >>> 1) | ((crc & 1) << 15);
		frame[2] = (byte) (crc >>> 8);
		frame[3] = (byte) crc;
		crc = crc(frame, split, size - 2);
		frame[size - 2] = (byte) (crc >>> 8);
		frame[size - 1] = (byte) crc;
		return frame;
	}

	private static int crc(byte[] data, int start, int end) {
		int result = 0;
		for (int i = start; i < end; i++) {
			result ^= (data[i] & 0xff) << 8;
			for (int bit = 0; bit < 8; bit++)
				result = ((result << 1) ^ ((result & 0x8000) != 0 ? 0x8005 : 0)) & 0xffff;
		}
		return result;
	}

	private static byte[] join(byte[]... parts) throws IOException {
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		for (byte[] part : parts)
			output.write(part);
		return output.toByteArray();
	}
}
