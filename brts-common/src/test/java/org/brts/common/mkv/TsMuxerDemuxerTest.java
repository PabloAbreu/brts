/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/test/java/org/brts/common/mkv/TsMuxerDemuxerTest.java' is part of BRTS.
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

package org.brts.common.mkv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.brts.common.mkv.SourceMediaInfo.SourceTrack;
import org.brts.common.model.StreamCodingType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TsMuxerDemuxerTest {
	@TempDir
	Path dir;

	private static SourceTrack track(int number, StreamCodingType type, String format, String language) {
		SourceTrack track = new SourceTrack();
		track.setTrackNumber(number);
		track.setCodingType(type);
		track.setSubtitleFormat(format);
		track.setLanguage(language);
		return track;
	}

	@Test
	void buildsTextPreservingMetaWithoutRenderingSettings() {
		Path source = dir.resolve("film with spaces.mkv");
		String path = source.toAbsolutePath().toString();
		String meta = TsMuxerDemuxer.buildDemuxMeta(source,
				List.of(track(1, StreamCodingType.H264_AVC, null, null),
						track(2, StreamCodingType.DOLBY_AC3, null, "eng"),
						track(3, StreamCodingType.TEXT_SUBTITLE, "SRT", "eng"),
						track(4, StreamCodingType.TEXT_SUBTITLE, "ASS", null),
						track(5, StreamCodingType.TEXT_SUBTITLE, "SSA", "fra"),
						track(6, StreamCodingType.PRESENTATION_GRAPHICS, "PGS", "und")));
		assertThat(meta)
				.contains("V_MPEG4/ISO/AVC, \"" + path + "\", track=1, lang=und",
						"A_AC3, \"" + path + "\", track=2, lang=eng",
						"S_TEXT/UTF8, \"" + path + "\", keep-text, track=3, lang=eng",
						"S_TEXT/UTF8, \"" + path + "\", keep-text, track=4, lang=und",
						"S_TEXT/UTF8, \"" + path + "\", keep-text, track=5, lang=fra",
						"S_HDMV/PGS, \"" + path + "\", no-forced-track, track=6, lang=und")
				.doesNotContain("font-", "video-width", "video-height", "fps=");
		assertThat(
				TsMuxerDemuxer.buildDemuxMeta(source, List.of(track(3, StreamCodingType.TEXT_SUBTITLE, "SRT", null))))
				.contains("keep-text");
	}

	@Test
	void classifiesSsa() {
		assertThat(MkvSourceMediaParser.mapCodecId("S_TEXT/SSA")).isEqualTo(StreamCodingType.TEXT_SUBTITLE);
		assertThat(MkvSourceMediaParser.deriveSubtitleFormat("S_TEXT/SSA")).isEqualTo("SSA");
	}

	@Test
	void mapsTracksByNumberEvenWhenNamesSortDifferently() throws Exception {
		Path ten = Files.createFile(dir.resolve("movie.track_2.track_10_eng.ass"));
		Path two = Files.createFile(dir.resolve("movie.track_2.track_2_eng.ass"));
		Map<Integer, SourceTrack> tracks = new LinkedHashMap<>();
		tracks.put(2, track(2, StreamCodingType.TEXT_SUBTITLE, "ASS", "eng"));
		tracks.put(10, track(10, StreamCodingType.TEXT_SUBTITLE, "ASS", "eng"));
		assertThat(TsMuxerDemuxer.mapRawOutputsToTracks(dir, dir.resolve("meta"), tracks, "binary"))
				.containsEntry(2, two).containsEntry(10, ten);
	}

	@Test
	void refusesMismatchedOrAmbiguousTextOutputs() throws Exception {
		Path wrong = Files.createFile(dir.resolve("movie.track_2.srt"));
		Map<Integer, SourceTrack> tracks = Map.of(2, track(2, StreamCodingType.TEXT_SUBTITLE, "ASS", null));
		assertThatThrownBy(() -> TsMuxerDemuxer.mapRawOutputsToTracks(dir, dir.resolve("meta"), tracks, "binary"))
				.hasMessageContaining("track 2").hasMessageContaining("expected .ass").hasMessageContaining("binary");
		Files.delete(wrong);
		Files.createFile(dir.resolve("movie.track_2.ass"));
		Files.createFile(dir.resolve("other.track_2.ass"));
		assertThatThrownBy(() -> TsMuxerDemuxer.mapRawOutputsToTracks(dir, dir.resolve("meta"), tracks, "binary"))
				.hasMessageContaining("Ambiguous");
	}

	@Test
	void refusesToGuessAmongMultipleUnnumberedTextFiles() throws Exception {
		Files.createFile(dir.resolve("a.ass"));
		Files.createFile(dir.resolve("b.ass"));
		Map<Integer, SourceTrack> tracks = Map.of(2, track(2, StreamCodingType.TEXT_SUBTITLE, "ASS", null), 3,
				track(3, StreamCodingType.TEXT_SUBTITLE, "ASS", null));
		assertThatThrownBy(() -> TsMuxerDemuxer.mapRawOutputsToTracks(dir, dir.resolve("meta"), tracks, "binary"))
				.hasMessageContaining("unambiguous");
	}
}
