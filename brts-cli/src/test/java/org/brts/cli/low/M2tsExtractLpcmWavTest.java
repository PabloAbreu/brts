/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-cli/src/test/java/org/brts/cli/low/M2tsExtractLpcmWavTest.java' is part of BRTS.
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
package org.brts.cli.low;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.brts.common.utils.ProcessUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class M2tsExtractLpcmWavTest {
	@TempDir
	Path temp;

	@Test
	void rejectsIncompleteOrInvalidWavFlagsBeforeReadingInput() {
		var options = options(temp.resolve("missing.m2ts"), temp.resolve("output"), false);
		options.lpcmWavPid = "0x1100";
		assertThatThrownBy(() -> new M2tsCli.Extract().execute(options)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("supplied together");
		options.lpcmWavOutput = temp.resolve("out.wav").toFile();
		for (String invalid : List.of("0", "0x1fff", "0x", "-1", "garbage")) {
			options.lpcmWavPid = invalid;
			assertThatThrownBy(() -> new M2tsCli.Extract().execute(options))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid --lpcm-wav-pid");
		}
		assertThat(options.outputDir.toPath()).doesNotExist();
	}

	@Test
	void rejectsOverlappingAndSourceAliasedOutputsBeforeWriting() throws Exception {
		byte[] pat = { 0, 0, (byte) 0xb0, 13, 0, 1, (byte) 0xc1, 0, 0, 0, 1, (byte) 0xe1, 0, 0, 0, 0, 0 };
		byte[] pmt = { 0, 2, (byte) 0xb0, 18, 0, 1, (byte) 0xc1, 0, 0, (byte) 0xf1, 0, (byte) 0xf0, 0, (byte) 0x80,
				(byte) 0xf1, 0, (byte) 0xf0, 0, 0, 0, 0, 0 };
		byte[] packets = new byte[192 * 3];
		for (int i = 0; i < 3; i++) {
			int offset = i * 192;
			packets[offset + 4] = 0x47;
			packets[offset + 5] = (byte) (i == 0 ? 0x40 : i == 1 ? 0x41 : 0x1f);
			packets[offset + 6] = (byte) (i == 2 ? 0xff : 0);
			packets[offset + 7] = 0x10;
			if (i < 2)
				System.arraycopy(i == 0 ? pat : pmt, 0, packets, offset + 8, i == 0 ? pat.length : pmt.length);
		}
		Path source = Files.write(temp.resolve("source.m2ts"), packets);
		Path ancestor = temp.resolve("ancestor");
		var options = options(source, ancestor.resolve("streams"), false);
		options.lpcmWavPid = "0x1100";
		options.lpcmWavOutput = ancestor.toFile();
		assertThatThrownBy(() -> new M2tsCli.Extract().execute(options)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("separate");
		assertThat(ancestor).doesNotExist();
		Path dir = Files.createDirectory(temp.resolve("streams"));
		Files.createLink(dir.resolve("pid_1100.lpcm"), source);
		options.outputDir = dir.toFile();
		options.lpcmWavOutput = temp.resolve("audio.wav").toFile();
		assertThatThrownBy(() -> new M2tsCli.Extract().execute(options)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("overwrite");
		assertThat(Files.readAllBytes(source)).isEqualTo(packets);
	}

	@Test
	void publicWavDoesNotChangeRawOrTimingArtifacts() throws Exception {
		assumeTrue(ProcessUtils.findFullPath("ffmpeg") != null && ProcessUtils.findFullPath("ffprobe") != null,
				"ffmpeg and ffprobe are required");
		String muxer = System.getProperty("brts.test.tsmuxer", "tsMuxeR");
		assumeTrue(ProcessUtils.findFullPath(muxer) != null || Files.isExecutable(Path.of(muxer)),
				"tsMuxeR unavailable");
		Path reference = temp.resolve("reference.wav");
		run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=431:sample_rate=48000:duration=1",
				"-ac", "2", "-c:a", "pcm_s16le", reference.toString());
		Path meta = Files.writeString(temp.resolve("mux.meta"),
				"MUXOPT --no-pcr-on-video-pid --new-audio-pes --vbr --vbv-len=500\nA_LPCM, \"" + reference
						+ "\", lang=eng\n");
		Path source = temp.resolve("source.m2ts");
		run(muxer, meta.toString(), source.toString());
		var invalid = options(source, temp.resolve("invalid"), false);
		invalid.lpcmWavPid = "0x1100";
		invalid.lpcmWavOutput = temp.resolve("invalid/pid_1100.lpcm").toFile();
		assertThatThrownBy(() -> new M2tsCli.Extract().execute(invalid)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("separate");
		assertThat(invalid.outputDir.toPath()).doesNotExist();
		invalid.pids = "0x1101";
		invalid.lpcmWavOutput = temp.resolve("invalid.wav").toFile();
		assertThatThrownBy(() -> new M2tsCli.Extract().execute(invalid)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("included");
		Path ancestor = temp.resolve("ancestor");
		var overlap = options(source, ancestor.resolve("streams"), false);
		overlap.lpcmWavPid = "0x1100";
		overlap.lpcmWavOutput = ancestor.toFile();
		assertThatThrownBy(() -> new M2tsCli.Extract().execute(overlap)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("separate");
		assertThat(ancestor).doesNotExist();
		Path dangerousDir = Files.createDirectory(temp.resolve("dangerous"));
		Files.createLink(dangerousDir.resolve("pid_1100.lpcm"), source);
		byte[] original = Files.readAllBytes(source);
		var dangerous = options(source, dangerousDir, false);
		dangerous.lpcmWavPid = "0x1100";
		dangerous.lpcmWavOutput = temp.resolve("dangerous.wav").toFile();
		assertThatThrownBy(() -> new M2tsCli.Extract().execute(dangerous)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("overwrite");
		assertThat(Files.readAllBytes(source)).isEqualTo(original);
		for (boolean preserve : new boolean[] { false, true }) {
			Path plain = temp.resolve("plain-" + preserve), withWav = temp.resolve("wav-" + preserve);
			var baseline = options(source, plain, preserve);
			new M2tsCli.Extract().execute(baseline);
			var selected = options(source, withWav, preserve);
			selected.lpcmWavPid = "0x1100";
			selected.lpcmWavOutput = temp.resolve("audio-" + preserve + ".wav").toFile();
			new M2tsCli.Extract().execute(selected);
			assertThat(Files.readAllBytes(withWav.resolve("pid_1100.lpcm")))
					.isEqualTo(Files.readAllBytes(plain.resolve("pid_1100.lpcm")));
			assertThat(selected.lpcmWavOutput.toPath()).exists();
			if (preserve)
				assertThat(Files.readString(withWav.resolve("timing.json")))
						.isEqualTo(Files.readString(plain.resolve("timing.json")));
		}
	}

	private M2tsCli.ExtractOptions options(Path source, Path output, boolean preserve) {
		var options = new M2tsCli.ExtractOptions();
		options.input = source.toFile();
		options.outputDir = output.toFile();
		options.pids = "0x1100";
		options.preserveTiming = preserve;
		return options;
	}

	private static void run(String... args) throws Exception {
		ProcessUtils.run(List.of(args), args[0], "generating LPCM CLI fixture");
	}
}
