/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/test/java/org/brts/common/mkv/MkvAssDemuxTest.java' is part of BRTS.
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

package org.brts.common.mkv;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.ebml.io.FileDataWriter;
import org.ebml.matroska.MatroskaFileFrame;
import org.ebml.matroska.MatroskaFileTrack;
import org.ebml.matroska.MatroskaFileWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MkvAssDemuxTest {
	@TempDir
	Path temp;

	@Test
	void bothBackendsReconstructMinimalMatroskaAssAtBothTimestampScales() throws Exception {
		for (long scale : new long[] { 1_000_000, 2_000_000 }) {
			Path mkv = fixture(scale, "S_TEXT/ASS", false);
			for (EsDemuxer demuxer : List.of(new MkvDemuxer(), new FfmpegDemuxer())) {
				var files = demuxer.demux(mkv, temp.resolve(scale + demuxer.getClass().getSimpleName()), Set.of(1));
				assertThat(files.keySet()).containsExactly(1);
				String text = Files.readString(files.get(1));
				assertThat(text).containsOnlyOnce("[Events]").containsOnlyOnce("Format: Layer, Start, End");
				assertThat(text).contains("PlayResX: 1896", "Style: Default,Arial,71",
						"{\\i1}Bonjour, élan{\\i0}\\Nligne deux");
				assertThat(text).contains(
						scale == 1_000_000 ? "Dialogue: 7,0:00:01.23,0:00:04.26" : "Dialogue: 7,0:00:02.46,0:00:08.52");
				assertThat(text.indexOf("first read order")).isLessThan(text.indexOf("Bonjour"));
				assertThat(text).doesNotContain("\0").endsWith("\n");
			}
		}
	}

	@Test
	void nativeUsesTrackDefaultDurationWhenBlockDurationIsAbsent() throws Exception {
		Path mkv = fixture(1_000_000, "S_TEXT/ASS", true);
		String text = Files.readString(new MkvDemuxer().demux(mkv, temp.resolve("default-duration")).get(1));
		assertThat(text).contains("Dialogue: 7,0:00:01.23,0:00:02.23");
	}

	@Test
	void bothBackendsPreserveSsaDialect() throws Exception {
		Path mkv = fixture(1_000_000, "S_TEXT/SSA", false);
		for (EsDemuxer demuxer : List.of(new MkvDemuxer(), new FfmpegDemuxer())) {
			String text = Files
					.readString(demuxer.demux(mkv, temp.resolve("ssa" + demuxer.getClass().getSimpleName())).get(1));
			assertThat(text).contains("ScriptType: v4.00\n", "[V4 Styles]", "Format: Marked, Start, End",
					"Dialogue: Marked=0,0:00:01.23,0:00:04.26");
		}
	}

	private Path fixture(long scale, String codec, boolean defaultDuration) throws Exception {
		Path mkv = temp.resolve(codec.substring(7) + scale + defaultDuration + ".mkv");
		boolean ass = codec.equals("S_TEXT/ASS");
		String header = "[Script Info]\nScriptType: " + (ass ? "v4.00+" : "v4.00")
				+ "\nPlayResX: 1896\nPlayResY: 1080\n\n";
		if (ass)
			header += "[V4+ Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
					+ "Style: Default,Arial,71,&H00FFFFFF,&H00FFFFFF,&H000F0F0F,&H000F0F0F,0,0,0,0,100,100,0,0,1,2,3,2,20,20,20,0\0";
		try (FileDataWriter data = new FileDataWriter(mkv.toString());
				MatroskaFileWriter writer = new MatroskaFileWriter(data)) {
			writer.setTimecodeScale(scale);
			writer.setDuration(6000);
			MatroskaFileTrack track = new MatroskaFileTrack();
			track.setTrackNo(1);
			track.setTrackUID(1);
			track.setTrackType(MatroskaFileTrack.TrackType.SUBTITLE);
			track.setCodecID(codec);
			track.setFlagLacing(false);
			track.setCodecPrivate(ByteBuffer.wrap(header.getBytes(StandardCharsets.UTF_8)));
			if (defaultDuration)
				track.setDefaultDuration(1_000_000_000);
			writer.addTrack(track);
			for (int i = 0; i < 2; i++) {
				MatroskaFileFrame frame = new MatroskaFileFrame();
				frame.setTrackNo(1);
				frame.setTimecode(i == 0 ? 1230 : 2000);
				if (!defaultDuration)
					frame.setDuration(i == 0 ? 3030 : 3000);
				frame.setKeyFrame(true);
				String packet = i == 0
						? "2," + (ass ? "7" : "") + ",Default,,0,0,0,,{\\i1}Bonjour, élan{\\i0}\\Nligne deux"
						: "1," + (ass ? "2" : "") + ",Default,,0,0,0,,first read order";
				frame.setData(ByteBuffer.wrap(packet.getBytes(StandardCharsets.UTF_8)));
				writer.addFrame(frame);
			}
		}
		return mkv;
	}
}
