/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/test/java/org/brts/common/mkv/MkvPgsDemuxTest.java' is part of BRTS.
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
import static org.bytedeco.ffmpeg.global.avutil.AV_NOPTS_VALUE;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.bytedeco.ffmpeg.avformat.AVStream;
import org.ebml.io.FileDataWriter;
import org.ebml.matroska.MatroskaFileFrame;
import org.ebml.matroska.MatroskaFileTrack;
import org.ebml.matroska.MatroskaFileWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MkvPgsDemuxTest {
	@TempDir
	Path temp;

	@Test
	void bothBackendsWriteSupAndPreserveTheInitialGap() throws Exception {
		Path mkv = fixture(1_000_000);
		for (EsDemuxer demuxer : List.of(new MkvDemuxer(), new FfmpegDemuxer())) {
			var files = demuxer.demux(mkv, temp.resolve(demuxer.getClass().getSimpleName()), Set.of(1));
			assertThat(files.keySet()).containsExactly(1);
			assertThat(files.get(1).getFileName().toString()).isEqualTo("track_1.pgs");
			ByteBuffer records = ByteBuffer.wrap(Files.readAllBytes(files.get(1)));
			for (int i = 0; i < 4; i++) {
				assertThat(records.getShort()).isEqualTo((short) 0x5047);
				assertThat(records.getInt()).isEqualTo(i < 2 ? 45_000 : 90_000);
				records.getInt(); // FFmpeg may supply DTS; JEBML has none.
				assertThat(records.get()).isEqualTo(i % 2 == 0 ? (byte) 0x16 : (byte) 0x80);
				int length = records.getShort() & 0xffff;
				assertThat(length).isEqualTo(i % 2 == 0 ? 11 : 0);
				records.position(records.position() + length);
			}
			assertThat(records.hasRemaining()).isFalse();
		}
	}

	@Test
	void jebmlUsesNonDefaultTimestampScale() throws Exception {
		Path mkv = fixture(2_000_000);
		Path pgs = new MkvDemuxer().demux(mkv, temp.resolve("scaled")).get(1);
		assertThat(ByteBuffer.wrap(Files.readAllBytes(pgs)).getInt(2)).isEqualTo(90_000);
	}

	@Test
	void extractedSupCanBeRemuxedByTsMuxer() throws Exception {
		String binary = System.getProperty("brts.test.tsmuxer");
		assumeTrue(binary != null && Files.isExecutable(Path.of(binary)), "Set brts.test.tsmuxer to opt in");
		assumeTrue(Files.isExecutable(Path.of("/usr/bin/ffmpeg")), "FFmpeg required for tiny video fixture");
		Path video = temp.resolve("video.h264");
		run(List.of("/usr/bin/ffmpeg", "-v", "error", "-nostdin", "-f", "lavfi", "-i",
				"color=size=1920x1080:rate=25:duration=1.5", "-c:v", "libx264", "-threads", "1", "-bf", "0", "-pix_fmt",
				"yuv420p", "-f", "h264", video.toString()), "video");
		Path mkv = fixture(1_000_000);
		for (EsDemuxer demuxer : List.of(new MkvDemuxer(), new FfmpegDemuxer())) {
			String name = demuxer.getClass().getSimpleName();
			Path subtitle = demuxer.demux(mkv, temp.resolve(name)).get(1);
			Path meta = temp.resolve(name + ".meta");
			Files.writeString(meta, "MUXOPT --vbr\nV_MPEG4/ISO/AVC, \"" + video + "\", fps=25\nS_HDMV/PGS, \""
					+ subtitle + "\", lang=eng\n");
			Path output = temp.resolve(name + ".ts");
			run(List.of(binary, meta.toString(), output.toString()), name);
			assertThat(Files.size(output)).isPositive();
		}
	}

	private void run(List<String> command, String name) throws Exception {
		Path log = temp.resolve(name + ".log");
		Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
		try {
			assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("process timeout: %s", command).isTrue();
			assertThat(process.exitValue()).withFailMessage(Files.readString(log)).isZero();
		} finally {
			process.destroyForcibly();
		}
	}

	@Test
	void ffmpegRescalesIntegerTimeBaseAndMissingTimestamps() throws Exception {
		try (AVStream stream = new AVStream()) {
			stream.time_base().num(1).den(1_000);
			assertThat(FfmpegDemuxer.pgsTimestamp(500, stream, "fixture")).isEqualTo(45_000);
			assertThat(FfmpegDemuxer.pgsTimestamp(AV_NOPTS_VALUE, stream, "fixture")).isZero();
		}
	}

	private Path fixture(long scale) throws Exception {
		Path mkv = temp.resolve("fixture-" + scale + ".mkv");
		try (FileDataWriter data = new FileDataWriter(mkv.toString());
				MatroskaFileWriter writer = new MatroskaFileWriter(data)) {
			writer.setTimecodeScale(scale);
			writer.setDuration(1500);
			MatroskaFileTrack track = new MatroskaFileTrack();
			track.setTrackNo(1);
			track.setTrackUID(1);
			track.setTrackType(MatroskaFileTrack.TrackType.SUBTITLE);
			track.setCodecID("S_HDMV/PGS");
			track.setFlagLacing(false);
			writer.addTrack(track);
			for (long time : new long[] { 500, 1000 }) {
				MatroskaFileFrame frame = new MatroskaFileFrame();
				frame.setTrackNo(1);
				frame.setTimecode(time);
				frame.setKeyFrame(true);
				frame.setData(ByteBuffer.wrap(new byte[] { 0x16, 0, 11, 7, (byte) 0x80, 4, 0x38, 0x10, 0, 0,
						(byte) 0x80, 0, 0, 0, (byte) 0x80, 0, 0 }));
				writer.addFrame(frame);
			}
		}
		return mkv;
	}
}
