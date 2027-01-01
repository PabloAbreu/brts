/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/test/java/org/brts/common/utils/TsMuxerDemuxIntegrationTest.java' is part of BRTS.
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.brts.common.mkv.MkvDemuxer;
import org.brts.common.mkv.TsMuxerDemuxer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TsMuxerDemuxIntegrationTest {
	@TempDir
	Path dir;

	@Test
	void demuxesTextTracksWithoutVideoSelection() throws Exception {
		String binary = System.getProperty("tsmuxer.integration.binary");
		assumeTrue(binary != null && Files.isExecutable(Path.of(binary)), "Set tsmuxer.integration.binary to opt in");
		assumeTrue(ProcessUtils.findFullPath("ffmpeg") != null, "ffmpeg required to generate the test fixture");
		Path first = dir.resolve("first.srt");
		Path second = dir.resolve("second.srt");
		Path ass = dir.resolve("styled.ass");
		Files.writeString(first, "1\n00:00:00,500 --> 00:00:01,500\nBonjour élan\n\n");
		Files.writeString(second, "1\n00:00:00,700 --> 00:00:01,700\nSecond track\n\n");
		Files.writeString(ass,
				"""
						[Script Info]
						ScriptType: v4.00+
						PlayResX: 320
						PlayResY: 240

						[V4+ Styles]
						Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
						Style: Default,Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,1,0,2,10,10,10,1

						[Events]
						Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
						Dialogue: 0,0:00:00.50,0:00:01.50,Default,,0,0,0,,{\\i1}Styled text
						""");
		Path mkv = dir.resolve("mixed subtitles.mkv");
		Process ffmpeg = new ProcessBuilder("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i",
				"color=size=320x240:rate=25:duration=2", "-f", "lavfi", "-i", "sine=duration=2", "-i", first.toString(),
				"-i", second.toString(), "-i", ass.toString(), "-map", "0:v", "-map", "1:a", "-map", "2:s", "-map",
				"3:s", "-map", "4:s", "-c:v", "mpeg2video", "-c:a", "ac3", "-c:s", "copy", "-t", "2", mkv.toString())
				.redirectErrorStream(true).start();
		assertThat(ffmpeg.waitFor(30, TimeUnit.SECONDS)).isTrue();
		assertThat(ffmpeg.exitValue()).withFailMessage(new String(ffmpeg.getInputStream().readAllBytes())).isZero();

		String old = System.getProperty(TsMuxerUtils.TSMUXER_BINARY);
		try {
			System.setProperty(TsMuxerUtils.TSMUXER_BINARY, binary);
			BrtsFileConfig.registerForTests(List.of(TsMuxerUtils.TSMUXER_BINARY));
			Set<Integer> selected = Set.of(3, 4, 5);
			Map<Integer, Path> result = new TsMuxerDemuxer().demux(mkv, dir.resolve("tsmuxer output"), selected);
			Map<Integer, Path> javaResult = new MkvDemuxer().demux(mkv, dir.resolve("java output"), selected);
			assertThat(result.keySet()).containsExactly(3, 4, 5);
			assertThat(result.get(3).getFileName().toString()).isEqualTo("track_3.srt");
			assertThat(result.get(5).getFileName().toString()).isEqualTo("track_5.ass");
			String tsSrt = Files.readString(result.get(3));
			String javaSrt = Files.readString(javaResult.get(3));
			assertThat(tsSrt).contains("Bonjour élan");
			assertThat(tsSrt.lines().filter(line -> line.contains(" --> ")).findFirst())
					.isEqualTo(javaSrt.lines().filter(line -> line.contains(" --> ")).findFirst());
			assertThat(Files.readString(result.get(4))).contains("Second track");
			assertThat(Files.readString(result.get(5))).contains("[V4+ Styles]", "Styled text", "{\\i1}");
			assertThat(javaSrt).contains("Bonjour élan");
			assertThat(Files.readString(javaResult.get(5))).contains("[V4+ Styles]", "Styled text");
			Map<Integer, Path> mixed = new TsMuxerDemuxer().demux(mkv, dir.resolve("mixed output"));
			assertThat(mixed.keySet()).containsExactly(1, 2, 3, 4, 5);
			assertThat(Files.size(mixed.get(1))).isPositive();
			assertThat(Files.size(mixed.get(2))).isPositive();
			assertThat(Files.readString(mixed.get(3))).contains("Bonjour élan");
			assertThat(Files.readString(mixed.get(5))).contains("Styled text");
		} finally {
			if (old == null) {
				System.clearProperty(TsMuxerUtils.TSMUXER_BINARY);
			} else {
				System.setProperty(TsMuxerUtils.TSMUXER_BINARY, old);
			}
			BrtsFileConfig.resetForTests();
		}
	}
}
