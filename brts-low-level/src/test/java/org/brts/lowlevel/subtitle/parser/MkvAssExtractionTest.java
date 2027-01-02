/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/test/java/org/brts/lowlevel/subtitle/parser/MkvAssExtractionTest.java' is part of BRTS.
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

package org.brts.lowlevel.subtitle.parser;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import org.brts.common.mkv.EsDemuxer;
import org.brts.common.mkv.FfmpegDemuxer;
import org.brts.common.mkv.MkvDemuxer;
import org.brts.lowlevel.pgs.PgsGenerator;
import org.brts.lowlevel.pgs.PgsRenderConfig;
import org.brts.lowlevel.pgs.PgsSupReader;
import org.ebml.io.FileDataWriter;
import org.ebml.matroska.MatroskaFileFrame;
import org.ebml.matroska.MatroskaFileTrack;
import org.ebml.matroska.MatroskaFileWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MkvAssExtractionTest {
	@TempDir
	Path temp;

	@Test
	void minimalMatroskaHeaderProducesParseableCuesAndNonemptyPgs() throws Exception {
		Path mkv = temp.resolve("subtitle.mkv");
		try (FileDataWriter data = new FileDataWriter(mkv.toString());
				MatroskaFileWriter writer = new MatroskaFileWriter(data)) {
			writer.setDuration(5000);
			MatroskaFileTrack track = new MatroskaFileTrack();
			track.setTrackNo(1);
			track.setTrackUID(1);
			track.setTrackType(MatroskaFileTrack.TrackType.SUBTITLE);
			track.setCodecID("S_TEXT/ASS");
			track.setFlagLacing(false);
			track.setCodecPrivate(ByteBuffer.wrap("[Script Info]\nScriptType: v4.00+\nPlayResX: 1896\nPlayResY: 1080\0"
					.getBytes(StandardCharsets.UTF_8)));
			writer.addTrack(track);
			MatroskaFileFrame frame = new MatroskaFileFrame();
			frame.setTrackNo(1);
			frame.setTimecode(1230);
			frame.setDuration(3030);
			frame.setKeyFrame(true);
			frame.setData(ByteBuffer.wrap(
					"0,7,Default,,0,0,0,,{\\i1}Bonjour{\\i0}, élan\\NDeuxième ligne".getBytes(StandardCharsets.UTF_8)));
			writer.addFrame(frame);
		}
		for (EsDemuxer demuxer : List.of(new MkvDemuxer(), new FfmpegDemuxer())) {
			Path output = temp.resolve(demuxer.getClass().getSimpleName());
			Path ass = demuxer.demux(mkv, output).get(1);
			var track = new SsaParser().parse(ass);
			assertThat(track.getCues()).hasSize(1);
			var cue = track.getCues().getFirst();
			assertThat(cue.getStartTimeMs()).isEqualTo(1230);
			assertThat(cue.getEndTimeMs()).isEqualTo(4260);
			assertThat(cue.getText()).isEqualTo("<i>Bonjour</i>, élan\nDeuxième ligne");
			PgsRenderConfig config = new PgsRenderConfig();
			config.setScreenWidth(640);
			config.setScreenHeight(360);
			config.setFontName("SansSerif");
			config.setFontSize(24);
			config.setFontColor(0xffffffff);
			config.setOutlineColor(0xff000000);
			config.setOutlineWidth(1);
			config.setVerticalPositionRatio(0.9);
			config.setHorizontalMargin(20);
			Path pgs = output.resolve("subtitle.pgs");
			new PgsGenerator(config).generate(track, pgs);
			assertThat(PgsSupReader.parseSegments(pgs)).isNotEmpty();
		}
	}
}
