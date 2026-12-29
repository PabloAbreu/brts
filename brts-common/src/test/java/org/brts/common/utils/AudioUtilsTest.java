/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/test/java/org/brts/common/utils/AudioUtilsTest.java' is part of BRTS.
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
import static org.bytedeco.ffmpeg.global.avcodec.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.brts.common.m2ts.BlurayLpcmInspector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AudioUtilsTest {
	@Test
	void rejectsExactAc3Profiles() {
		assertThatThrownBy(
				() -> AudioUtils.validateAc3Conversion(ac3Info(), AudioUtils.Ac3ConversionMode.AC3_640_KBPS_5_1))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already matches");
		assertThatThrownBy(() -> AudioUtils.validateAc3Conversion(new AudioUtils.AudioInfo(10, 0x81, 2, 48_000, 192),
				AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("already matches");
	}

	@Test
	void rejectsAllChannelExpansion() {
		for (int channels : new int[] { 1, 2, 4, 5 }) {
			assertThatThrownBy(
					() -> AudioUtils.validateAc3Conversion(new AudioUtils.AudioInfo(10, 0x80, channels, 48_000, 0),
							AudioUtils.Ac3ConversionMode.AC3_640_KBPS_5_1))
					.isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("Cannot expand", channels + " source channels");
		}
		assertThatThrownBy(() -> AudioUtils.validateAc3Conversion(new AudioUtils.AudioInfo(10, 0x80, 1, 48_000, 0),
				AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("Cannot expand");
	}

	@Test
	void acceptsDownmixingPreservedChannelsAndDifferentAc3Profiles() {
		for (AudioUtils.Ac3ConversionMode mode : AudioUtils.Ac3ConversionMode.values()) {
			AudioUtils.validateAc3Conversion(trueHdInfo(), mode);
			AudioUtils.validateAc3Conversion(new AudioUtils.AudioInfo(10, 0x80, 6, 48_000, 0), mode);
			AudioUtils.validateAc3Conversion(new AudioUtils.AudioInfo(10, 0, 6, 0, 0), mode);
			AudioUtils.validateAc3Conversion(new AudioUtils.AudioInfo(10, 0x81, 6, 44_100, 640), mode);
			AudioUtils.validateAc3Conversion(new AudioUtils.AudioInfo(10, 0x81, 6, 48_000, 448), mode);
			AudioUtils.validateAc3Conversion(new AudioUtils.AudioInfo(10, 0x81, 6, 0, 640), mode);
			AudioUtils.validateAc3Conversion(new AudioUtils.AudioInfo(10, 0x81, 6, 48_000, 0), mode);
		}
		AudioUtils.validateAc3Conversion(ac3Info(), AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO);
	}

	@Test
	void validatesDtsCoreTargetOnlyForDtsHdSources() {
		AudioUtils.validateDtsCoreExtraction(new AudioUtils.AudioInfo(10, 0x85, 6, 48_000, 1_500));
		AudioUtils.validateDtsCoreExtraction(new AudioUtils.AudioInfo(10, 0x86, 6, 96_000, 4_000));
		for (int streamType : new int[] { 0x82, 0x87, 0x81, 0x83, 0 }) {
			assertThatThrownBy(() -> AudioUtils
					.validateDtsCoreExtraction(new AudioUtils.AudioInfo(10, streamType, 6, 48_000, 1_500)))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("DTS-HD");
		}
		assertThatThrownBy(() -> AudioUtils.validateDtsCoreExtraction(null))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("DTS-HD");
	}

	@Test
	void mapsDtsProfilesToSpecificBluRayStreamTypes() {
		assertThat(AudioUtils.codecIdToStreamTypeByte(AV_CODEC_ID_DTS, AV_PROFILE_DTS)).isEqualTo(0x82);
		assertThat(AudioUtils.codecIdToStreamTypeByte(AV_CODEC_ID_DTS, AV_PROFILE_DTS_HD_HRA)).isEqualTo(0x85);
		assertThat(AudioUtils.codecIdToStreamTypeByte(AV_CODEC_ID_DTS, AV_PROFILE_DTS_HD_MA)).isEqualTo(0x86);
	}

	@Test
	void rejectsFailedProbesAndMissingMode() {
		assertThatThrownBy(
				() -> AudioUtils.validateAc3Conversion(null, AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("known channel count");
		assertThatThrownBy(() -> AudioUtils.validateAc3Conversion(new AudioUtils.AudioInfo(-1, 0, 0, 0, 0),
				AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("known channel count");
		assertThatThrownBy(() -> AudioUtils.validateAc3Conversion(ac3Info(), null))
				.isInstanceOf(NullPointerException.class).hasMessage("mode");
	}

	@Test
	void mapsBluRaySampleRatesToCodes() {
		assertThat(AudioUtils.sampleRateHzToBlurayAudioSampleRateCode(AudioUtils.SAMPLE_RATE_48000_HZ))
				.isEqualTo(AudioUtils.BLURAY_AUDIO_SAMPLE_RATE_CODE_48000_HZ);
		assertThat(AudioUtils.sampleRateHzToBlurayAudioSampleRateCode(AudioUtils.SAMPLE_RATE_96000_HZ))
				.isEqualTo(AudioUtils.BLURAY_AUDIO_SAMPLE_RATE_CODE_96000_HZ);
		assertThat(AudioUtils.sampleRateHzToBlurayAudioSampleRateCode(AudioUtils.SAMPLE_RATE_192000_HZ))
				.isEqualTo(AudioUtils.BLURAY_AUDIO_SAMPLE_RATE_CODE_192000_HZ);
	}

	@Test
	void defaultsUnknownBluRaySampleRatesTo48KhzCode() {
		assertThat(AudioUtils.sampleRateHzToBlurayAudioSampleRateCode(null))
				.isEqualTo(AudioUtils.BLURAY_AUDIO_SAMPLE_RATE_CODE_48000_HZ);
		assertThat(AudioUtils.sampleRateHzToBlurayAudioSampleRateCode(44_100))
				.isEqualTo(AudioUtils.BLURAY_AUDIO_SAMPLE_RATE_CODE_48000_HZ);
	}

	@Test
	void retriesUndetectedThdWithTrueHdDemuxer() {
		var failed = new AudioUtils.AudioInfo(-1, 0, 0, 0, 0);
		List<Boolean> attempts = new ArrayList<>();
		var result = AudioUtils.probeAudio(Path.of("source.THD"), forced -> {
			attempts.add(forced);
			return forced ? trueHdInfo() : failed;
		});
		assertThat(attempts).containsExactly(false, true);
		assertThat(result.info()).isEqualTo(trueHdInfo());
		assertThat(result.forcedTrueHd()).isTrue();
	}

	@Test
	void retriesTrueHdWithMissingSampleRate() {
		List<Boolean> attempts = new ArrayList<>();
		var incomplete = new AudioUtils.AudioInfo(-1, 0x83, 8, 0, 0);
		var result = AudioUtils.probeAudio(Path.of("source.thd"), forced -> {
			attempts.add(forced);
			return forced ? trueHdInfo() : incomplete;
		});
		assertThat(attempts).containsExactly(false, true);
		assertThat(result.info()).isEqualTo(trueHdInfo());
		assertThat(result.forcedTrueHd()).isTrue();
	}

	@Test
	void retriesDetectedCoreInThdAndFallsBackIfTrueHdProbeFails() {
		List<Boolean> attempts = new ArrayList<>();
		var mixed = AudioUtils.probeAudio(Path.of("source.thd"), forced -> {
			attempts.add(forced);
			return forced ? trueHdInfo() : ac3Info();
		});
		assertThat(mixed.info()).isEqualTo(trueHdInfo());
		assertThat(mixed.forcedTrueHd()).isTrue();
		assertThat(attempts).containsExactly(false, true);

		attempts.clear();
		var detected = AudioUtils.probeAudio(Path.of("source.thd"), forced -> {
			attempts.add(forced);
			return ac3Info();
		});
		assertThat(detected.info()).isEqualTo(ac3Info());
		assertThat(detected.forcedTrueHd()).isFalse();
		assertThat(attempts).containsExactly(false, true);

		attempts.clear();
		var failed = new AudioUtils.AudioInfo(-1, 0, 0, 0, 0);
		var container = AudioUtils.probeAudio(Path.of("source.mkv"), forced -> {
			attempts.add(forced);
			return failed;
		});
		assertThat(container.info()).isEqualTo(failed);
		assertThat(container.forcedTrueHd()).isFalse();
		assertThat(attempts).containsExactly(false);
	}

	@Test
	void rejectsIncompleteOrWrongForcedProbeResults() {
		var failed = new AudioUtils.AudioInfo(-1, 0, 0, 0, 0);
		for (var unusable : List.of(failed, ac3Info(), new AudioUtils.AudioInfo(-1, 0x83, 0, 48_000, 0),
				new AudioUtils.AudioInfo(-1, 0x83, 8, 0, 0))) {
			var result = AudioUtils.probeAudio(Path.of("source.thd"), forced -> forced ? unusable : failed);
			assertThat(result.info()).isEqualTo(failed);
			assertThat(result.forcedTrueHd()).isFalse();
		}
	}

	@Test
	void rejectsInvalidThdContents(@TempDir Path tempDir) throws Exception {
		Path source = Files.writeString(tempDir.resolve("invalid.thd"), "not an audio stream");
		AudioUtils.AudioInfo info = AudioUtils.probeAudioInfo(source);
		assertThat(info.channels()).isZero();
		assertThat(info.streamTypeByte()).isZero();
		assertThat(info.sampleRateHz()).isZero();
		assertThat(info.durationSeconds()).isEqualTo(-1.0);
	}

	@Test
	void buildsCommandsForBothAc3ConversionModes() {
		List<String> surround = AudioUtils.buildAc3ConversionCommand("ffmpeg", Path.of("source.pcm"),
				Path.of("surround.ac3"), AudioUtils.Ac3ConversionMode.AC3_640_KBPS_5_1, false);
		List<String> stereo = AudioUtils.buildAc3ConversionCommand("ffmpeg", Path.of("source.pcm"),
				Path.of("stereo.ac3"), AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO, false);

		assertThat(surround).containsSubsequence("-ac", "6", "-ar", "48000", "-c:a", "ac3", "-b:a", "640k", "-f", "ac3",
				"surround.ac3");
		assertThat(stereo).containsSubsequence("-ac", "2", "-ar", "48000", "-c:a", "ac3", "-b:a", "192k", "-f", "ac3",
				"stereo.ac3");
		assertThat(stereo).doesNotContain("truehd");
		assertThat(AudioUtils.buildAc3ConversionCommand("ffmpeg", Path.of("source.thd"), Path.of("stereo.ac3"),
				AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO, true))
				.containsSubsequence("-f", "truehd", "-i", "source.thd");
	}

	@Test
	void buildsExactPidMapWithoutChangingElementaryStreamMapping() {
		assertThat(AudioUtils.buildAc3ConversionCommand("ffmpeg", Path.of("in.m2ts"), Path.of("out.ac3"),
				AudioUtils.Ac3ConversionMode.AC3_640_KBPS_5_1, false, 0x1101))
				.containsSubsequence("-f", "mpegts", "-i", "in.m2ts", "-map", "0:i:0x1101")
				.containsSubsequence("-channel_layout", "5.1", "-ac", "6").doesNotContain("0:a:0");
	}

	@Test
	void acceptsOnlyInspectorFormatsWithMatchingFfmpegLayouts() throws Exception {
		var info = new AudioUtils.AudioInfo(1, 0x80, 6, 48_000, 0);
		var surround = new BlurayLpcmInspector.Format(BlurayLpcmInspector.Layout.FIVE_ONE, 48_000, 24, 3);
		AudioUtils.validateLpcmFormat(0x1100, surround, info, "5.1(side)");
		assertThatThrownBy(() -> AudioUtils.validateLpcmFormat(0x1100, surround, info, "5.1"))
				.isInstanceOf(IOException.class).hasMessageContaining("mismatched LPCM");
		assertThatThrownBy(() -> AudioUtils.validateLpcmFormat(0x1100,
				new BlurayLpcmInspector.Format(BlurayLpcmInspector.Layout.FIVE_ONE, 48_000, 20, 3), info, "5.1(side)"))
				.isInstanceOf(IOException.class).hasMessageContaining("Unsupported");
		assertThatThrownBy(() -> AudioUtils.validateLpcmFormat(0x1100,
				new BlurayLpcmInspector.Format(BlurayLpcmInspector.Layout.TWO_TWO, 48_000, 16, 2),
				new AudioUtils.AudioInfo(1, 0x80, 4, 48_000, 0), "quad")).isInstanceOf(IOException.class)
				.hasMessageContaining("Unsupported");
		assertThatThrownBy(() -> AudioUtils.validateLpcmFormat(0x1100, surround,
				new AudioUtils.AudioInfo(1, 0x80, 6, 96_000, 0), "5.1(side)")).isInstanceOf(IOException.class)
				.hasMessageContaining("mismatched LPCM");
	}

	@Test
	void rejectsBrokenSelectedPidContinuityBeforeEncoding(@TempDir Path tempDir) throws Exception {
		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		assumeTrue(ffmpeg != null, "FFmpeg is required");
		Path source = Files.write(tempDir.resolve("source.m2ts"), syntheticLpcm());
		assertThat(AudioUtils.probeM2tsAudioInfo(source, 0x1100).streamTypeByte()).isEqualTo(0x80);
		Path good = tempDir.resolve("good.ac3");
		assertThatThrownBy(() -> AudioUtils.convertM2tsAudioToAc3(source, 0x1100, good,
				AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO)).isInstanceOf(IOException.class)
				.hasMessageContaining("sample delay");
		assertThat(good).doesNotExist();
		byte[] bytes = Files.readAllBytes(source);
		int selected = 0;
		for (int offset = 0; offset < bytes.length; offset += 192) {
			int pid = ((bytes[offset + 5] & 31) << 8) | (bytes[offset + 6] & 255);
			if (pid == 0x1100 && (bytes[offset + 7] & 0x10) != 0 && ++selected == 5) {
				bytes[offset + 7] ^= 1;
				break;
			}
		}
		assertThat(selected).isEqualTo(5);
		Path corrupt = Files.write(tempDir.resolve("corrupt.m2ts"), bytes);
		Path rejected = tempDir.resolve("rejected.ac3");
		assertThatThrownBy(() -> AudioUtils.convertM2tsAudioToAc3(corrupt, 0x1100, rejected,
				AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO)).isInstanceOf(IOException.class)
				.hasMessageContaining("transport packet");
		assertThat(rejected).doesNotExist();
		// PES 10 starts after PAT, PMT and two transport packets per preceding PES.
		int pes = (2 + 10 * 2) * 192 + 8;
		for (int field : new int[] { 13, 15, 16, 17 }) {
			byte[] malformed = syntheticLpcm();
			malformed[pes + field] ^= field == 13 ? 2 : field == 16 ? 0x60 : field == 17 ? 0x80 : 1;
			Path invalid = Files.write(tempDir.resolve("invalid-" + field + ".m2ts"), malformed);
			Path output = tempDir.resolve("invalid-" + field + ".ac3");
			assertThatThrownBy(() -> AudioUtils.convertM2tsAudioToAc3(invalid, 0x1100, output,
					AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO)).isInstanceOf(IOException.class);
			assertThat(output).doesNotExist();
		}
	}

	private static byte[] syntheticLpcm() {
		return syntheticLpcm(2, 16);
	}

	@Test
	void rejectsValidatedSurroundAndSevenOneLpcm(@TempDir Path tempDir) throws Exception {
		assumeTrue(ProcessUtils.findFullPath("ffmpeg") != null, "FFmpeg is required");
		for (int channels : new int[] { 6, 8 }) {
			Path source = Files.write(tempDir.resolve("source-" + channels + ".m2ts"), syntheticLpcm(channels, 24));
			Path output = tempDir.resolve("converted-" + channels + ".ac3");
			assertThatThrownBy(() -> AudioUtils.convertM2tsAudioToAc3(source, 0x1100, output,
					AudioUtils.Ac3ConversionMode.AC3_640_KBPS_5_1)).isInstanceOf(IOException.class)
					.hasMessageContaining("sample delay");
			assertThat(output).doesNotExist();
		}
	}

	@Test
	void rejectsLpcmAtAllBluRayRatesBeforePublishing(@TempDir Path tempDir) throws Exception {
		for (int rate : new int[] { 48_000, 96_000, 192_000 }) {
			Path source = Files.write(tempDir.resolve("source-" + rate + ".m2ts"), syntheticLpcm(2, 16, rate));
			Path output = tempDir.resolve("output-" + rate + ".ac3");
			assertThat(AudioUtils.probeM2tsAudioInfo(source, 0x1100).sampleRateHz()).isEqualTo(rate);
			assertThatThrownBy(() -> AudioUtils.convertM2tsAudioToAc3(source, 0x1100, output,
					AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO)).isInstanceOf(IOException.class)
					.hasMessageContaining("sample delay");
			assertThat(output).doesNotExist();
		}
	}

	private static byte[] syntheticLpcm(int channels, int bits) {
		return syntheticLpcm(channels, bits, 48_000);
	}

	private static byte[] syntheticLpcm(int channels, int bits, int rate) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		writePackets(out, 0, section(new byte[] { 0, (byte) 0xb0, 13, 0, 1, (byte) 0xc1, 0, 0, 0, 1, (byte) 0xe1, 0 }),
				0, true);
		writePackets(
				out, 0x100, section(new byte[] { 2, (byte) 0xb0, 24, 0, 1, (byte) 0xc1, 0, 0, (byte) 0xf1, 0,
						(byte) 0xf0, 6, 5, 4, 'H', 'D', 'M', 'V', (byte) 0x80, (byte) 0xf1, 0, (byte) 0xf0, 0 }),
				0, true);
		int cc = 0;
		for (int n = 0; n < 40; n++) {
			int audioBytes = (rate / 1000) * channels * (bits / 8);
			byte[] pes = new byte[18 + audioBytes];
			pes[2] = 1;
			pes[3] = (byte) 0xbd;
			pes[4] = (byte) ((pes.length - 6) >>> 8);
			pes[5] = (byte) (pes.length - 6);
			pes[6] = (byte) 0x80;
			pes[7] = (byte) 0x80;
			pes[8] = 5;
			long pts = 90_000 + n * 90L;
			pes[9] = (byte) (0x21 | ((pts >> 29) & 0x0e));
			pes[10] = (byte) (pts >> 22);
			pes[11] = (byte) (((pts >> 14) & 0xfe) | 1);
			pes[12] = (byte) (pts >> 7);
			pes[13] = (byte) (((pts << 1) & 0xfe) | 1);
			pes[14] = (byte) (audioBytes >>> 8);
			pes[15] = (byte) audioBytes;
			pes[16] = (byte) ((channels == 2 ? 3 : channels == 6 ? 9 : 11) << 4
					| (rate == 48_000 ? 1 : rate == 96_000 ? 4 : 5));
			pes[17] = (byte) (bits == 16 ? 0x40 : 0xc0);
			for (int i = 0; i < audioBytes; i++)
				pes[18 + i] = (byte) (n * 17 + i * 31);
			cc = writePackets(out, 0x1100, pes, cc, false);
		}
		return out.toByteArray();
	}

	private static byte[] section(byte[] bytes) {
		int crc = -1;
		for (byte b : bytes) {
			crc ^= (b & 255) << 24;
			for (int bit = 0; bit < 8; bit++)
				crc = (crc << 1) ^ (crc < 0 ? 0x04c11db7 : 0);
		}
		byte[] result = java.util.Arrays.copyOf(bytes, bytes.length + 4);
		for (int i = 0; i < 4; i++)
			result[bytes.length + i] = (byte) (crc >>> (24 - 8 * i));
		return result;
	}

	private static int writePackets(ByteArrayOutputStream out, int pid, byte[] bytes, int cc, boolean section) {
		if (section) {
			byte[] withPointer = new byte[bytes.length + 1];
			System.arraycopy(bytes, 0, withPointer, 1, bytes.length);
			bytes = withPointer;
		}
		for (int offset = 0; offset < bytes.length;) {
			int count = Math.min(184, bytes.length - offset);
			byte[] packet = new byte[192];
			packet[4] = 0x47;
			packet[5] = (byte) ((pid >> 8) | (offset == 0 ? 0x40 : 0));
			packet[6] = (byte) pid;
			packet[7] = (byte) ((count == 184 ? 0x10 : 0x30) | (cc++ & 15));
			int payload = 8;
			if (count < 184) {
				int adaptation = 183 - count;
				packet[8] = (byte) adaptation;
				if (adaptation > 0)
					java.util.Arrays.fill(packet, 10, 9 + adaptation, (byte) 0xff);
				payload = 9 + adaptation;
			}
			System.arraycopy(bytes, offset, packet, payload, count);
			out.writeBytes(packet);
			offset += count;
		}
		return cc;
	}

	@Test
	void convertsExactPidFromGeneratedBlurayLpcm(@TempDir Path tempDir) throws Exception {
		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		String muxer = System.getProperty("brts.test.tsmuxer", ProcessUtils.findFullPath("tsMuxeR"));
		assumeTrue(ffmpeg != null && muxer != null && Files.isExecutable(Path.of(muxer)),
				"FFmpeg and tsMuxeR are required; set brts.test.tsmuxer if necessary");
		Path stereoWav = tempDir.resolve("stereo.wav");
		Path surroundWav = tempDir.resolve("surround.wav");
		ProcessUtils.run(List.of(ffmpeg, "-v", "error", "-f", "lavfi", "-i",
				"aevalsrc=0.25*sin(2*PI*440*t)|0.25*sin(2*PI*660*t):s=48000:d=2:c=stereo", "-c:a", "pcm_s16le",
				stereoWav.toString()), "ffmpeg", "generating stereo LPCM");
		ProcessUtils.run(List.of(ffmpeg, "-v", "error", "-f", "lavfi", "-i",
				"aevalsrc=0.2*sin(2*PI*300*t)|0.2*sin(2*PI*400*t)|0.2*sin(2*PI*500*t)|0.2*sin(2*PI*80*t)|0.2*sin(2*PI*700*t)|0.2*sin(2*PI*900*t):s=48000:d=2:c=5.1",
				"-c:a", "pcm_s24le", surroundWav.toString()), "ffmpeg", "generating surround LPCM");
		Path meta = tempDir.resolve("fixture.meta");
		Files.writeString(meta, "MUXOPT --no-pcr-on-video-pid --new-audio-pes\nA_LPCM, \"" + stereoWav
				+ "\"\nA_LPCM, \"" + surroundWav + "\"\n");
		Path source = tempDir.resolve("fixture.m2ts");
		ProcessUtils.run(List.of(muxer, meta.toString(), source.toString()), "tsMuxeR", "muxing LPCM fixture");

		assertThat(AudioUtils.probeM2tsAudioInfo(source, 0x1100).channels()).isEqualTo(2);
		var info = AudioUtils.probeM2tsAudioInfo(source, 0x1101);
		assertThat(info.streamTypeByte()).isEqualTo(0x80);
		assertThat(info.channels()).isEqualTo(6);
		assertThat(info.sampleRateHz()).isEqualTo(48_000);
		Path decoded = tempDir.resolve("decoded.pcm");
		Path referencePcm = tempDir.resolve("reference.pcm");
		ProcessUtils.run(List.of(ffmpeg, "-v", "error", "-i", source.toString(), "-map", "0:i:0x1101", "-f", "s32le",
				decoded.toString()), "ffmpeg", "decoding selected PID");
		ProcessUtils.run(
				List.of(ffmpeg, "-v", "error", "-i", surroundWav.toString(), "-f", "s32le", referencePcm.toString()),
				"ffmpeg", "decoding LPCM reference");
		assertThat(Files.mismatch(decoded, referencePcm)).isEqualTo(-1);

		Path surround = tempDir.resolve("surround.ac3");
		Path stereo = tempDir.resolve("stereo.ac3");
		Path downmix = tempDir.resolve("downmix.ac3");
		assertThatThrownBy(() -> AudioUtils.convertM2tsAudioToAc3(source, 0x1101, surround,
				AudioUtils.Ac3ConversionMode.AC3_640_KBPS_5_1)).isInstanceOf(IOException.class)
				.hasMessageContaining("sample delay");
		assertThatThrownBy(() -> AudioUtils.convertM2tsAudioToAc3(source, 0x1100, stereo,
				AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO)).isInstanceOf(IOException.class)
				.hasMessageContaining("sample delay");
		assertThatThrownBy(() -> AudioUtils.convertM2tsAudioToAc3(source, 0x1101, downmix,
				AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO)).isInstanceOf(IOException.class)
				.hasMessageContaining("sample delay");
		Path rejected = tempDir.resolve("rejected.ac3");
		assertThatThrownBy(() -> AudioUtils.convertM2tsAudioToAc3(source, 0x1100, rejected,
				AudioUtils.Ac3ConversionMode.AC3_640_KBPS_5_1)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("Cannot expand");
		assertThatThrownBy(() -> AudioUtils.probeM2tsAudioInfo(source, 0x1102))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("missing or not audio");
		assertThatThrownBy(() -> AudioUtils.probeM2tsAudioInfo(source, 0x1fff))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid transport PID");
		assertThatThrownBy(() -> AudioUtils.probeM2tsAudioInfo(stereoWav, 0x1100))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("192-byte-packet M2TS");
		assertThat(surround).doesNotExist();
		assertThat(stereo).doesNotExist();
		assertThat(downmix).doesNotExist();
		assertThat(rejected).doesNotExist();
		assertThat(directoryNames(tempDir)).noneMatch(name -> name.startsWith(".audio-to-ac3-"));
	}

	@Test
	void convertsGenerated96KhzSevenOneLpcm(@TempDir Path tempDir) throws Exception {
		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		String muxer = System.getProperty("brts.test.tsmuxer", ProcessUtils.findFullPath("tsMuxeR"));
		assumeTrue(ffmpeg != null && muxer != null && Files.isExecutable(Path.of(muxer)),
				"FFmpeg and tsMuxeR are required; set brts.test.tsmuxer if necessary");
		Path wav = tempDir.resolve("seven-one.wav");
		ProcessUtils.run(List.of(ffmpeg, "-v", "error", "-f", "lavfi", "-i",
				"aevalsrc=0.15*sin(2*PI*300*t)|0.15*sin(2*PI*400*t)|0.15*sin(2*PI*500*t)|0.15*sin(2*PI*80*t)|0.15*sin(2*PI*700*t)|0.15*sin(2*PI*900*t)|0.15*sin(2*PI*1100*t)|0.15*sin(2*PI*1300*t):s=96000:d=1:c=7.1",
				"-c:a", "pcm_s24le", wav.toString()), "ffmpeg", "generating 7.1 LPCM");
		Path meta = tempDir.resolve("seven-one.meta");
		Files.writeString(meta, "MUXOPT --no-pcr-on-video-pid --new-audio-pes\nA_LPCM, \"" + wav + "\"\n");
		Path source = tempDir.resolve("seven-one.m2ts");
		ProcessUtils.run(List.of(muxer, meta.toString(), source.toString()), "tsMuxeR", "muxing 7.1 LPCM");
		AudioUtils.AudioInfo info = AudioUtils.probeM2tsAudioInfo(source, 0x1100);
		assertThat(info.channels()).isEqualTo(8);
		assertThat(info.sampleRateHz()).isEqualTo(96_000);
		Path decoded = tempDir.resolve("decoded.pcm");
		Path original = tempDir.resolve("original.pcm");
		ProcessUtils.run(List.of(ffmpeg, "-v", "error", "-i", source.toString(), "-map", "0:i:0x1100", "-f", "s32le",
				decoded.toString()), "ffmpeg", "decoding 7.1 PID");
		ProcessUtils.run(List.of(ffmpeg, "-v", "error", "-i", wav.toString(), "-f", "s32le", original.toString()),
				"ffmpeg", "decoding 7.1 reference");
		assertThat(Files.mismatch(decoded, original)).isEqualTo(-1);
		Path output = tempDir.resolve("surround.ac3");
		assertThatThrownBy(() -> AudioUtils.convertM2tsAudioToAc3(source, 0x1100, output,
				AudioUtils.Ac3ConversionMode.AC3_640_KBPS_5_1)).isInstanceOf(IOException.class)
				.hasMessageContaining("sample delay");
		assertThat(output).doesNotExist();
	}

	@Test
	void convertsAndValidatesRequestedAc3Profile(@TempDir Path tempDir) throws Exception {
		Path source = Files.writeString(tempDir.resolve("source.pcm"), "source");
		Path destination = tempDir.resolve("converted.ac3");
		AtomicReference<List<String>> launchedCommand = new AtomicReference<>();
		AudioUtils.AudioInfo expectedInfo = new AudioUtils.AudioInfo(10, 0x81, 2, 48_000, 192);

		AudioUtils.convertToAc3UsingProcessRunner(source, destination, AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO,
				false, "/usr/bin/ffmpeg", (command, processName, operation) -> {
					launchedCommand.set(command);
					Files.writeString(Path.of(command.getLast()), "encoded ac3");
				}, path -> expectedInfo);

		assertThat(Files.readString(destination)).isEqualTo("encoded ac3");
		assertThat(launchedCommand.get()).containsSubsequence("-ac", "2", "-b:a", "192k");
		assertThat(directoryNames(tempDir)).containsExactlyInAnyOrder("source.pcm", "converted.ac3");
	}

	@Test
	void buildsDtsCoreExtractionCommand() {
		List<String> command = AudioUtils.buildDtsCoreCommand("/usr/bin/ffmpeg", Path.of("source.dtshd"),
				Path.of("core.dts"));

		assertThat(command).containsSubsequence("-i", "source.dtshd", "-map", "0:a:0", "-vn", "-c:a", "copy", "-bsf:a",
				"dca_core", "-f", "dts", "core.dts");
		assertThat(command.getFirst()).isEqualTo("/usr/bin/ffmpeg");
	}

	@Test
	void recognizesOnlyDtsCoreProfiles() {
		assertThat(AudioUtils.isDtsCoreProfile(AV_PROFILE_DTS)).isTrue();
		assertThat(AudioUtils.isDtsCoreProfile(AV_PROFILE_DTS_ES)).isTrue();
		assertThat(AudioUtils.isDtsCoreProfile(AV_PROFILE_DTS_96_24)).isTrue();
		assertThat(AudioUtils.isDtsCoreProfile(AV_PROFILE_DTS_HD_HRA)).isFalse();
		assertThat(AudioUtils.isDtsCoreProfile(AV_PROFILE_DTS_HD_MA)).isFalse();
		assertThat(AudioUtils.isDtsCoreProfile(AV_PROFILE_DTS_EXPRESS)).isFalse();
		assertThat(AudioUtils.isDtsCoreProfile(AV_PROFILE_UNKNOWN)).isFalse();
	}

	@ParameterizedTest
	@ValueSource(ints = { 0x82, 0x85, 0x86 })
	void publishesValidatedDtsCore(int streamType, @TempDir Path tempDir) throws Exception {
		Path source = Files.writeString(tempDir.resolve("source.dtshd"), "source");
		Path destination = tempDir.resolve("core.dts");
		AtomicReference<List<String>> launchedCommand = new AtomicReference<>();
		AudioUtils.AudioInfo sourceInfo = new AudioUtils.AudioInfo(10, streamType, 6, 48_000, 1_509);

		AudioUtils.reduceToDTSCoreUsingProcessRunner(source, destination, sourceInfo, "ffmpeg",
				(command, processName, operation) -> {
					launchedCommand.set(command);
					Files.writeString(Path.of(command.getLast()), "dts core");
				}, path -> true);

		assertThat(Files.readString(destination)).isEqualTo("dts core");
		assertThat(launchedCommand.get()).containsSubsequence("-c:a", "copy", "-bsf:a", "dca_core");
		assertThat(directoryNames(tempDir)).containsExactlyInAnyOrder("source.dtshd", "core.dts");
	}

	@Test
	void rejectsInvalidDtsSourcesAndExistingDestinations(@TempDir Path tempDir) throws Exception {
		Path source = Files.writeString(tempDir.resolve("source.dtshd"), "source");
		Path destination = tempDir.resolve("core.dts");
		ProcessUtils.ProcessRunner runner = (command, processName, operation) -> {
			throw new AssertionError("FFmpeg must not be launched");
		};

		for (AudioUtils.AudioInfo info : new AudioUtils.AudioInfo[] { null, ac3Info(),
				new AudioUtils.AudioInfo(-1, 0, 0, 0, 0), new AudioUtils.AudioInfo(10, 0x87, 2, 48_000, 0) }) {
			assertThatThrownBy(() -> AudioUtils.reduceToDTSCoreUsingProcessRunner(source, destination, info, "ffmpeg",
					runner, path -> true)).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("not a readable DTS");
		}
		Files.writeString(destination, "keep this");
		assertThatThrownBy(() -> AudioUtils.reduceToDTSCoreUsingProcessRunner(source, destination, dtsInfo(), "ffmpeg",
				runner, path -> true)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("already exists");
		assertThat(Files.readString(destination)).isEqualTo("keep this");
	}

	@Test
	void rejectsUnusableConversionPaths(@TempDir Path tempDir) throws Exception {
		Path source = Files.writeString(tempDir.resolve("source.dtshd"), "source");
		Path missingSource = tempDir.resolve("missing.dtshd");
		ProcessUtils.ProcessRunner runner = (command, processName, operation) -> {
			throw new AssertionError("FFmpeg must not be launched for unusable paths");
		};

		assertThatThrownBy(() -> AudioUtils.reduceToDTSCoreUsingProcessRunner(missingSource,
				tempDir.resolve("core.dts"), dtsInfo(), "ffmpeg", runner, path -> true))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("does not exist");
		assertThatThrownBy(() -> AudioUtils.reduceToDTSCoreUsingProcessRunner(source,
				tempDir.resolve("missing-directory/core.dts"), dtsInfo(), "ffmpeg", runner, path -> true))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("parent directory");
	}

	@Test
	void cleansUpFailedDtsExtraction(@TempDir Path tempDir) throws Exception {
		Path source = Files.writeString(tempDir.resolve("source.dtshd"), "source");
		Path destination = tempDir.resolve("core.dts");

		assertThatThrownBy(() -> AudioUtils.reduceToDTSCoreUsingProcessRunner(source, destination, dtsInfo(), "ffmpeg",
				(command, name, operation) -> {
					Files.writeString(Path.of(command.getLast()), "partial");
					throw new IOException("filter failed");
				}, path -> true)).isInstanceOf(IOException.class).hasMessageContaining("filter failed");
		assertThatThrownBy(() -> AudioUtils.reduceToDTSCoreUsingProcessRunner(source, destination, dtsInfo(), "ffmpeg",
				(command, name, operation) -> {
				}, path -> true)).isInstanceOf(IllegalStateException.class).hasMessageContaining("non-empty");
		assertThatThrownBy(() -> AudioUtils.reduceToDTSCoreUsingProcessRunner(source, destination, dtsInfo(), "ffmpeg",
				(command, name, operation) -> Files.writeString(Path.of(command.getLast()), "coreless dts-hd"),
				path -> false)).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("not a readable DTS core");
		assertThat(Files.exists(destination)).isFalse();
		assertThat(directoryNames(tempDir)).containsExactly("source.dtshd");
	}

	@Test
	void rejectsInvalidTrimArguments() {
		assertThatThrownBy(() -> AudioUtils.trimToDuration(null, Path.of("output.ac3"), 1))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must not be null");
		assertThatThrownBy(() -> AudioUtils.trimToDuration(Path.of("same.es"), Path.of("same.es"), 1))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must be different");
		assertThatThrownBy(() -> AudioUtils.trimToDuration(Path.of("source.es"), Path.of("output.es"), 0))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("greater than zero");
	}

	@Test
	void extractsRealDtsCoreWithoutReencoding(@TempDir Path tempDir) throws Exception {
		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		assumeTrue(ffmpeg != null, "ffmpeg is required");
		Process encoderList = new ProcessBuilder(ffmpeg, "-hide_banner", "-encoders").redirectErrorStream(true).start();
		String encoders = new String(encoderList.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		assumeTrue(encoderList.waitFor() == 0 && encoders.contains(" dca "), "FFmpeg DTS encoder is required");
		Path source = tempDir.resolve("source.dts");
		Path destination = tempDir.resolve("core.dts");
		ProcessUtils.run(List.of(ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
				"sine=frequency=1000:sample_rate=48000:duration=1", "-c:a", "dca", "-strict", "-2", "-f", "dts",
				source.toString()), "ffmpeg", "generating DTS test stream");

		AudioUtils.reduceToDTSCore(source, destination);

		assertThat(Files.readAllBytes(destination)).isEqualTo(Files.readAllBytes(source));
		assertThat(AudioUtils.probeAudioInfo(destination).streamTypeByte()).isEqualTo(0x82);
	}

	@Test
	void probesAndConvertsGeneratedTrueHd(@TempDir Path tempDir) throws Exception {
		String ffmpeg = ProcessUtils.findFullPath("ffmpeg");
		assumeTrue(ffmpeg != null, "ffmpeg is required");
		Process encoderList = new ProcessBuilder(ffmpeg, "-hide_banner", "-encoders").redirectErrorStream(true).start();
		String encoders = new String(encoderList.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		assumeTrue(encoderList.waitFor() == 0 && encoders.contains(" truehd "), "FFmpeg TrueHD encoder is required");
		Path source = tempDir.resolve("source.thd");
		// Older FFmpeg TrueHD encoders silently downmix 7.1 input to their supported 5.1 layout.
		ProcessUtils.run(List.of(ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
				"anullsrc=channel_layout=5.1:sample_rate=48000", "-t", "1", "-c:a", "truehd", "-strict", "-2", "-f",
				"truehd", source.toString()), "ffmpeg", "generating TrueHD test stream");

		AudioUtils.AudioInfo info = AudioUtils.probeAudioInfo(source);
		assertThat(info.streamTypeByte()).isEqualTo(0x83);
		assertThat(info.channels()).isEqualTo(6);
		assertThat(info.sampleRateHz()).isEqualTo(48_000);
		Path surround = tempDir.resolve("surround.ac3");
		Path stereo = tempDir.resolve("stereo.ac3");
		AudioUtils.convertToAc3(source, surround, AudioUtils.Ac3ConversionMode.AC3_640_KBPS_5_1);
		AudioUtils.convertToAc3(source, stereo, AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO);
		assertThat(AudioUtils.probeAudioInfo(surround).channels()).isEqualTo(6);
		assertThat(AudioUtils.probeAudioInfo(stereo).channels()).isEqualTo(2);
		Path missingCore = tempDir.resolve("missing-core.ac3");
		assertThatThrownBy(() -> AudioUtils.downgradeTrueHdToAc3(source, missingCore)).isInstanceOf(IOException.class)
				.hasMessageContaining("No embedded AC-3");
		assertThat(missingCore).doesNotExist();
	}

	private static AudioUtils.AudioInfo dtsInfo() {
		return new AudioUtils.AudioInfo(10, 0x82, 6, 48_000, 1_509);
	}

	private static AudioUtils.AudioInfo trueHdInfo() {
		return new AudioUtils.AudioInfo(10, 0x83, 8, 96_000, 4_000);
	}

	private static AudioUtils.AudioInfo ac3Info() {
		return new AudioUtils.AudioInfo(10, 0x81, 6, 48_000, 640);
	}

	private static List<String> directoryNames(Path directory) throws IOException {
		try (var paths = Files.list(directory)) {
			return paths.map(path -> path.getFileName().toString()).toList();
		}
	}

}
