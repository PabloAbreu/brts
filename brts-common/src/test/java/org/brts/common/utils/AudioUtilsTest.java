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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
	void buildsCommandForClassicDolbyCore() {
		List<String> command = AudioUtils.buildTrueHdToAc3Command("/usr/bin/ffmpeg", Path.of("source.thd"),
				Path.of("output.ac3"));

		assertThat(command).containsSubsequence("-i", "source.thd", "-map", "0:a:0", "-ac", "6", "-ar", "48000", "-c:a",
				"ac3", "-b:a", "640k", "-f", "ac3", "output.ac3");
		assertThat(command.getFirst()).isEqualTo("/usr/bin/ffmpeg");
	}

	@Test
	void buildsCommandsForBothAc3ConversionModes() {
		List<String> surround = AudioUtils.buildAc3ConversionCommand("ffmpeg", Path.of("source.pcm"),
				Path.of("surround.ac3"), AudioUtils.Ac3ConversionMode.AC3_640_KBPS_5_1);
		List<String> stereo = AudioUtils.buildAc3ConversionCommand("ffmpeg", Path.of("source.pcm"),
				Path.of("stereo.ac3"), AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO);

		assertThat(surround).containsSubsequence("-ac", "6", "-ar", "48000", "-c:a", "ac3", "-b:a", "640k", "-f", "ac3",
				"surround.ac3");
		assertThat(stereo).containsSubsequence("-ac", "2", "-ar", "48000", "-c:a", "ac3", "-b:a", "192k", "-f", "ac3",
				"stereo.ac3");
	}

	@Test
	void convertsAndValidatesRequestedAc3Profile(@TempDir Path tempDir) throws Exception {
		Path source = Files.writeString(tempDir.resolve("source.pcm"), "source");
		Path destination = tempDir.resolve("converted.ac3");
		AtomicReference<List<String>> launchedCommand = new AtomicReference<>();
		AudioUtils.AudioInfo expectedInfo = new AudioUtils.AudioInfo(10, 0x81, 2, 48_000, 192);

		AudioUtils.convertToAc3UsingProcessRunner(source, destination, AudioUtils.Ac3ConversionMode.AC3_192_KBPS_STEREO,
				"/usr/bin/ffmpeg", (command, processName, operation) -> {
					launchedCommand.set(command);
					Files.writeString(Path.of(command.getLast()), "encoded ac3");
				}, path -> expectedInfo);

		assertThat(Files.readString(destination)).isEqualTo("encoded ac3");
		assertThat(launchedCommand.get()).containsSubsequence("-ac", "2", "-b:a", "192k");
		assertThat(directoryNames(tempDir)).containsExactlyInAnyOrder("source.pcm", "converted.ac3");
	}

	@Test
	void convertsTrueHdAndPublishesOnlyValidatedAc3(@TempDir Path tempDir) throws Exception {
		Path source = Files.writeString(tempDir.resolve("source.thd"), "source");
		Path destination = tempDir.resolve("core.ac3");
		AtomicReference<List<String>> launchedCommand = new AtomicReference<>();
		ProcessUtils.ProcessLauncher launcher = command -> {
			launchedCommand.set(command);
			Files.writeString(Path.of(command.getLast()), "encoded ac3");
			return new FakeProcess(0, "");
		};

		AudioUtils.downgradeTrueHdToAc3UsingProcessRunner(source, destination, trueHdInfo(), "/usr/bin/ffmpeg",
				(command, processName, operation) -> ProcessUtils.run(command, processName, operation, launcher),
				path -> ac3Info());

		assertThat(Files.readString(destination)).isEqualTo("encoded ac3");
		assertThat(launchedCommand.get()).isNotNull();
		assertThat(directoryNames(tempDir)).containsExactlyInAnyOrder("source.thd", "core.ac3");
	}

	@Test
	void reportsFfmpegFailureAndRemovesTemporaryOutput(@TempDir Path tempDir) throws Exception {
		Path source = Files.writeString(tempDir.resolve("source.thd"), "source");
		Path destination = tempDir.resolve("core.ac3");
		ProcessUtils.ProcessLauncher launcher = command -> {
			Files.writeString(Path.of(command.getLast()), "partial output");
			return new FakeProcess(1, "encoder failed");
		};

		assertThatThrownBy(() -> AudioUtils.downgradeTrueHdToAc3UsingProcessRunner(source, destination, trueHdInfo(),
				"/usr/bin/ffmpeg",
				(command, processName, operation) -> ProcessUtils.run(command, processName, operation, launcher),
				path -> ac3Info())).isInstanceOf(IOException.class).hasMessageContaining("encoder failed");

		assertThat(Files.exists(destination)).isFalse();
		assertThat(directoryNames(tempDir)).containsExactly("source.thd");
	}

	@Test
	void rejectsNonTrueHdInputBeforeLaunchingFfmpeg(@TempDir Path tempDir) throws Exception {
		Path source = Files.writeString(tempDir.resolve("source.ac3"), "source");
		Path destination = tempDir.resolve("core.ac3");

		assertThatThrownBy(() -> AudioUtils.downgradeTrueHdToAc3UsingProcessRunner(source, destination, ac3Info(),
				"/usr/bin/ffmpeg", (command, processName, operation) -> {
					throw new AssertionError("FFmpeg must not be launched for non-TrueHD input");
				}, path -> ac3Info())).isInstanceOf(IOException.class).hasMessageContaining("not a Dolby TrueHD");
	}

	@Test
	void refusesToOverwriteExistingDestination(@TempDir Path tempDir) throws Exception {
		Path source = Files.writeString(tempDir.resolve("source.thd"), "source");
		Path destination = Files.writeString(tempDir.resolve("core.ac3"), "keep this");

		assertThatThrownBy(() -> AudioUtils.downgradeTrueHdToAc3UsingProcessRunner(source, destination, trueHdInfo(),
				"/usr/bin/ffmpeg", (command, processName, operation) -> {
					throw new AssertionError("FFmpeg must not be launched when destination exists");
				}, path -> ac3Info())).isInstanceOf(IOException.class).hasMessageContaining("already exists");
		assertThat(Files.readString(destination)).isEqualTo("keep this");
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

	private static final class FakeProcess extends Process {
		private final int exitCode;
		private final ByteArrayInputStream output;

		private FakeProcess(int exitCode, String output) {
			this.exitCode = exitCode;
			this.output = new ByteArrayInputStream(output.getBytes(java.nio.charset.StandardCharsets.UTF_8));
		}

		@Override
		public OutputStream getOutputStream() {
			return new ByteArrayOutputStream();
		}

		@Override
		public ByteArrayInputStream getInputStream() {
			return output;
		}

		@Override
		public ByteArrayInputStream getErrorStream() {
			return new ByteArrayInputStream(new byte[0]);
		}

		@Override
		public int waitFor() {
			return exitCode;
		}

		@Override
		public boolean waitFor(long timeout, TimeUnit unit) {
			return true;
		}

		@Override
		public int exitValue() {
			return exitCode;
		}

		@Override
		public void destroy() {
		}

		@Override
		public Process destroyForcibly() {
			return this;
		}

		@Override
		public boolean isAlive() {
			return false;
		}
	}
}
