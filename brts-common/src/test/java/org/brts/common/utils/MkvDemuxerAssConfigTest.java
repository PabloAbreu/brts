/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/test/java/org/brts/common/utils/MkvDemuxerAssConfigTest.java' is part of BRTS.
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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.brts.common.mkv.MkvDemuxer;
import org.brts.common.mkv.FfmpegDemuxer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MkvDemuxerAssConfigTest {
	private static final String PROPERTY = "brts.mkv.demuxer.ass.crlf";
	@TempDir
	Path dir;

	@Test
	void configuredCrlfOnlyAffectsAssAndCanBeOverridden() throws Exception {
		String ffmpegPath = ProcessUtils.findFullPath("ffmpeg");
		assumeTrue(ffmpegPath != null, "ffmpeg required to create the MKV fixture");
		Path ass = dir.resolve("sample.ass");
		Path srt = dir.resolve("sample.srt");
		Path mkv = dir.resolve("sample.mkv");
		Files.writeString(ass, "[Script Info]\nScriptType: v4.00+\n\n[V4+ Styles]\n"
				+ "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
				+ "Style: Default,Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,1,0,2,10,10,10,1\n\n"
				+ "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
				+ "Dialogue: 0,0:00:00.50,0:00:01.50,Default,,0,0,0,,Bonjour élan\\Nline two\n");
		Files.writeString(srt, "1\n00:00:00,500 --> 00:00:01,500\nSubRip\n\n");
		Process ffmpeg = new ProcessBuilder(ffmpegPath, "-v", "error", "-y", "-i", ass.toString(), "-i", srt.toString(),
				"-map", "0:s", "-map", "1:s", "-c:s", "copy", mkv.toString()).redirectErrorStream(true).start();
		assertThat(ffmpeg.waitFor(30, TimeUnit.SECONDS)).isTrue();
		assertThat(ffmpeg.exitValue())
				.withFailMessage(new String(ffmpeg.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).isZero();

		String oldConf = System.getProperty("brts.conf");
		String oldProperty = System.getProperty(PROPERTY);
		try {
			Path config = dir.resolve("brts.conf");
			Files.writeString(config, PROPERTY + "=true\n");
			System.setProperty("brts.conf", config.toString());
			System.clearProperty(PROPERTY);
			BrtsFileConfig.resetForTests();
			Map<Integer, Path> crlf = new MkvDemuxer().demux(mkv, dir.resolve("crlf"));
			String actual = Files.readString(crlf.get(1));
			assertThat(actual).contains("\r\n", "Bonjour élan\\Nline two");
			assertThat(actual).containsOnlyOnce("[Events]").containsOnlyOnce("Format: Layer, Start, End");
			assertThat(actual.replace("\r\n", "")).doesNotContain("\r", "\n");
			String ffmpegCrlf = Files.readString(new FfmpegDemuxer().demux(mkv, dir.resolve("ffmpeg-crlf")).get(1));
			assertThat(ffmpegCrlf).isEqualTo(actual);

			System.setProperty(PROPERTY, "false");
			BrtsFileConfig.resetForTests();
			Map<Integer, Path> original = new MkvDemuxer().demux(mkv, dir.resolve("default"));
			String defaultAss = Files.readString(original.get(1));
			assertThat(defaultAss).contains("\n");
			assertThat(defaultAss.replace("\r\n", "\n")).isEqualTo(actual.replace("\r\n", "\n"));
			String ffmpegLf = Files.readString(new FfmpegDemuxer().demux(mkv, dir.resolve("ffmpeg-lf")).get(1));
			assertThat(ffmpegLf).isEqualTo(defaultAss);
			assertThat(Files.readAllBytes(crlf.get(2))).isEqualTo(Files.readAllBytes(original.get(2)));
		} finally {
			restore("brts.conf", oldConf);
			restore(PROPERTY, oldProperty);
			BrtsFileConfig.resetForTests();
		}
	}

	private static void restore(String key, String value) {
		if (value == null) {
			System.clearProperty(key);
		} else {
			System.setProperty(key, value);
		}
	}
}
