/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/test/java/org/brts/lowlevel/m2ts/AtcDeltaPreservationTest.java' is part of BRTS.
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

package org.brts.lowlevel.m2ts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.brts.common.m2ts.M2tsParser;
import org.brts.common.model.StreamCodingType;
import org.brts.common.model.Timestamp;
import org.brts.lowlevel.clpi.ClpiRegenOptions;
import org.brts.lowlevel.clpi.M2tsClpiRegenBuilder;
import org.brts.lowlevel.model.clpi.ClipInfo;
import org.brts.lowlevel.model.clpi.ClipInfo.AtcDelta;
import org.brts.lowlevel.model.clpi.ClipInfo.AtcSequence;
import org.brts.lowlevel.model.clpi.ClipInfo.StcSequence;
import org.brts.lowlevel.model.clpi.ClipStream;
import org.brts.lowlevel.model.clpi.EpMap;
import org.brts.lowlevel.parser.ClipInfoParser;
import org.brts.lowlevel.writer.ClipInfoWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AtcDeltaPreservationTest {
	private static final int PCR = 0x1011;
	@TempDir
	Path temp;

	@Test
	void copiesNativeMetadataAfterRebuildingAndValidatesSerializedOutput() throws Exception {
		Path sourcePath = write("source.clpi", clip());
		ClipInfo source = AtcDeltaPreservation.validate(sourcePath, PCR);
		ClipInfo regenerated = clip();
		regenerated.setAtcDelta(false);
		regenerated.setAtcDeltas(null);
		regenerated.setAtcSequences(null);
		regenerated.setNumSourcePackets(987);
		var newEntry = new EpMap.EpMapEntry();
		newEntry.setSpn(45);
		newEntry.setPtsTicks(8192);
		regenerated.getEpMap().getStreams().getFirst().setEntries(List.of(newEntry));
		var rebuiltMap = regenerated.getEpMap();
		AtcDeltaPreservation.copy(source, regenerated);
		assertThat(regenerated.getEpMap()).isSameAs(rebuiltMap);
		assertThat(regenerated.getNumSourcePackets()).isEqualTo(987);
		assertThat(regenerated.getAtcDeltas()).isNotSameAs(source.getAtcDeltas());
		assertThat(regenerated.getAtcDeltas().getFirst()).isNotSameAs(source.getAtcDeltas().getFirst());
		assertThat(regenerated.getAtcSequences().getFirst()).isNotSameAs(source.getAtcSequences().getFirst());
		assertThat(regenerated.getAtcSequences().getFirst().getStcSequences().getFirst())
				.isNotSameAs(source.getAtcSequences().getFirst().getStcSequences().getFirst());
		PreservingM2tsClipWriter.validateClip(source, regenerated, Set.of(0x1011));
		Path outputPath = write("output.clpi", regenerated);
		ClipInfo output = new ClipInfoParser().parse(outputPath);
		PreservingM2tsClipWriter.validateClip(source, output, Set.of(0x1011));
		AtcDeltaPreservation.validateTableBytes(sourcePath, outputPath);
		assertThat(output.isAtcDelta()).isTrue();
		assertThat(output.getAtcDeltas()).usingRecursiveComparison().isEqualTo(source.getAtcDeltas());
		assertThat(output.getAtcSequences()).usingRecursiveComparison().isEqualTo(source.getAtcSequences());
		assertThat(output.getAtcDeltas()).extracting(AtcDelta::getDelta).containsExactly(0x8000_0001L, 0xffff_ffffL);
		assertThat(output.getAtcDeltas()).extracting(AtcDelta::getFileId).containsExactly("01234", "ABCDE");
		assertThat(output.getAtcDeltas()).extracting(AtcDelta::getFileCode).containsExactly("M2TS", "CLPI");
		assertThat(output.getEpMap().getStreams().getFirst().getEntries().getFirst().getSpn()).isEqualTo(45);
		assertThat(output.getNumSourcePackets()).isEqualTo(987);
		regenerated.getAtcDeltas().getFirst().setDelta(0);
		regenerated.getAtcSequences().getFirst().getStcSequences().getFirst().setPcrPid(0x1001);
		assertThat(source.getAtcDeltas().getFirst().getDelta()).isEqualTo(0x8000_0001L);
		assertThat(source.getAtcSequences().getFirst().getStcSequences().getFirst().getPcrPid()).isEqualTo(PCR);
	}

	@Test
	void preservesDeltasAndNativeSequenceAfterActualEpMapScan() throws Exception {
		Path ffmpeg = Path.of("/usr/bin/ffmpeg");
		assumeTrue(Files.isExecutable(ffmpeg), "FFmpeg integration fixture unavailable");
		Path transport = temp.resolve("00001.m2ts");
		Process process = new ProcessBuilder(ffmpeg.toString(), "-hide_banner", "-loglevel", "error", "-nostdin", "-f",
				"lavfi", "-i", "testsrc2=size=320x240:rate=25", "-t", "0.64", "-c:v", "libx264", "-threads", "1", "-bf",
				"0", "-g", "8", "-x264-params", "aud=1", "-mpegts_m2ts_mode", "1", "-f", "mpegts", transport.toString())
				.redirectErrorStream(true).redirectOutput(temp.resolve("ffmpeg.log").toFile()).start();
		try {
			assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
			assertThat(process.exitValue()).as("FFmpeg fixture creation").isZero();
		} finally {
			process.destroyForcibly();
		}
		var info = new M2tsParser().parse(transport);
		int pcrPid = info.getPcrPid();
		var options = new ClpiRegenOptions();
		var videoMetadata = new ClpiRegenOptions.VideoOverrides();
		videoMetadata.setVideoFormat(6);
		videoMetadata.setFrameRate(3);
		videoMetadata.setAspectRatio(3);
		options.getVideoStreams().put(info.getStreams().getFirst().getPid(), videoMetadata);
		ClipInfo nativeClip = new M2tsClpiRegenBuilder().build(transport, "00001", options);
		AtcSequence nativeAtc = atc();
		StcSequence nativeStc = nativeAtc.getStcSequences().getFirst();
		nativeStc.setPcrPid(pcrPid);
		nativeStc.setPresentationStartTime45kHz(nativeClip.getTsRecordingStartPts().getTicks() / 2);
		nativeStc.setPresentationEndTime45kHz(nativeClip.getTsRecordingEndPts().getTicks() / 2);
		nativeClip.setAtcDelta(true);
		nativeClip.setAtcDeltas(List.of(delta(0x8000_0001L, "01234", "M2TS"), delta(0xffff_ffffL, "ABCDE", "CLPI")));
		nativeClip.setAtcSequences(List.of(nativeAtc));
		Path sourcePath = write("native.clpi", nativeClip);
		ClipInfo source = AtcDeltaPreservation.validate(sourcePath, pcrPid);
		ClipInfo rebuilt = new M2tsClpiRegenBuilder().build(transport, "00001", options);
		assertThat(rebuilt.getEpMap().getStreams().getFirst().getEntries()).isNotEmpty();
		rebuilt.setTsRecordingStartPts(source.getTsRecordingStartPts());
		rebuilt.setTsRecordingEndPts(source.getTsRecordingEndPts());
		rebuilt.setDuration(source.getDuration());
		AtcDeltaPreservation.copy(source, rebuilt);
		Set<Integer> retained = Set.of(rebuilt.getStreams().getFirst().getPid());
		PreservingM2tsClipWriter.validateClip(source, rebuilt, retained);
		Path outputPath = write("rebuilt.clpi", rebuilt);
		ClipInfo output = new ClipInfoParser().parse(outputPath);
		PreservingM2tsClipWriter.validateClip(source, output, retained);
		AtcDeltaPreservation.validateTableBytes(sourcePath, outputPath);
		assertThat(output.getAtcSequences()).usingRecursiveComparison().isEqualTo(source.getAtcSequences());
		assertThat(output.getEpMap().getStreams().getFirst().getEntries()).isNotEmpty();
	}

	@Test
	void acceptsEmptyDeltaTableAndLeavesOrdinaryMovieBehaviorUnchanged() throws Exception {
		ClipInfo empty = clip();
		empty.setAtcDeltas(List.of());
		ClipInfo source = AtcDeltaPreservation.validate(write("empty.clpi", empty), PCR);
		ClipInfo output = clip();
		AtcDeltaPreservation.copy(source, output);
		AtcDeltaPreservation.validateOutput(source, new ClipInfoParser().parse(write("empty-out.clpi", output)));
		ClipInfo ordinary = clip();
		ordinary.setAtcDelta(false);
		ordinary.setAtcDeltas(null);
		ordinary.setAtcSequences(List.of());
		AtcDeltaPreservation.validate(write("ordinary.clpi", ordinary), -1);
		ClipInfo regenerated = new ClipInfo();
		AtcDeltaPreservation.copy(ordinary, regenerated);
		assertThat(regenerated.isAtcDelta()).isFalse();
		assertThat(regenerated.getAtcSequences()).isNull();
	}

	@Test
	void rejectsUnsupportedShapesAndPcrBeforeBudgeting() throws Exception {
		assertIneligible(c -> c.setApplicationType(2), PCR, "movie");
		assertIneligible(c -> c.setAtcSequences(List.of()), PCR, "exactly one ATC");
		assertIneligible(c -> c.setAtcSequences(List.of(atc(), atc())), PCR, "exactly one ATC");
		assertIneligible(c -> c.getAtcSequences().getFirst().setSpnAtcStart(1), PCR, "spnAtcStart");
		assertIneligible(c -> c.getAtcSequences().getFirst().setOffsetStcId(1), PCR, "offsetStcId");
		assertIneligible(c -> c.getAtcSequences().getFirst().setStcSequences(List.of()), PCR, "exactly one STC");
		assertIneligible(c -> c.getAtcSequences().getFirst().setStcSequences(List.of(stc(), stc())), PCR,
				"exactly one STC");
		assertIneligible(c -> c.getAtcSequences().getFirst().getStcSequences().getFirst().setSpnStcStart(1), PCR,
				"spnStcStart");
		assertIneligible(c -> {
		}, 0x1001, "PCR PID");
		assertIneligible(c -> {
		}, -1, "PCR PID");
	}

	@Test
	void malformedClpiProducesContextualIoException() throws Exception {
		Path path = temp.resolve("malformed.clpi");
		Files.write(path, new byte[256]);
		assertThatThrownBy(() -> AtcDeltaPreservation.validate(path, PCR)).isInstanceOf(IOException.class)
				.hasMessageContaining(path.toString()).hasMessageContaining("Not a CLPI file");
	}

	@Test
	void arrivalBoundsReadTheActualLastPacketAndMaskCopyPermissionBits() throws Exception {
		byte[] packets = new byte[192 * 3];
		ByteBuffer.wrap(packets).putInt(0, 0xc0000001).putInt(192, 123).putInt(384, 0xbffffffe);
		Path path = temp.resolve("arrival.m2ts");
		Files.write(path, packets);
		var bounds = AtcDeltaPreservation.arrivalBounds(path);
		assertThat(bounds.first27MHz()).isEqualTo(1);
		assertThat(bounds.last27MHz()).isEqualTo(0x3ffffffeL);
		Files.write(path, new byte[193]);
		assertThatThrownBy(() -> AtcDeltaPreservation.arrivalBounds(path)).isInstanceOf(IOException.class)
				.hasMessageContaining("invalid M2TS length");
	}

	@Test
	void rejectsUnrepresentableReservedBytesAndChecksSerializedTable() throws Exception {
		Path source = write("reserved.clpi", clip());
		byte[] bytes = Files.readAllBytes(source);
		int start = 190 + Short.toUnsignedInt(ByteBuffer.wrap(bytes).getShort(188));
		bytes[start] = 1;
		Files.write(source, bytes);
		assertThatThrownBy(() -> AtcDeltaPreservation.validate(source, PCR)).isInstanceOf(IOException.class)
				.hasMessageContaining("reserved byte").hasMessageContaining(source.toString());
		bytes[start] = 0;
		bytes[start + 2 + 13] = 1;
		Files.write(source, bytes);
		assertThatThrownBy(() -> AtcDeltaPreservation.validate(source, PCR)).isInstanceOf(IOException.class)
				.hasMessageContaining("record 0 reserved byte");
		Path output = write("clean.clpi", clip());
		assertThatThrownBy(() -> AtcDeltaPreservation.validateTableBytes(source, output))
				.isInstanceOf(IOException.class).hasMessageContaining("table bytes changed");
	}

	@Test
	void rejectsChangesToFlagRecordsAndEachSequenceField() throws Exception {
		ClipInfo source = AtcDeltaPreservation.validate(write("validation.clpi", clip()), PCR);
		List<Consumer<ClipInfo>> changes = new ArrayList<>();
		changes.add(c -> c.setAtcDelta(false));
		changes.add(c -> c.setAtcDeltas(List.of()));
		changes.add(c -> c.getAtcDeltas().getFirst().setDelta(7));
		changes.add(c -> c.getAtcDeltas().getFirst().setFileId("99999"));
		changes.add(c -> c.getAtcDeltas().getFirst().setFileCode("XXXX"));
		changes.add(c -> c.setAtcSequences(List.of()));
		changes.add(c -> c.getAtcSequences().getFirst().setSpnAtcStart(3));
		changes.add(c -> c.getAtcSequences().getFirst().setOffsetStcId(3));
		changes.add(c -> c.getAtcSequences().getFirst().setStcSequences(List.of()));
		changes.add(c -> c.getAtcSequences().getFirst().getStcSequences().getFirst().setPcrPid(0x1001));
		changes.add(c -> c.getAtcSequences().getFirst().getStcSequences().getFirst().setSpnStcStart(3));
		changes.add(c -> c.getAtcSequences().getFirst().getStcSequences().getFirst().setPresentationStartTime45kHz(3));
		changes.add(c -> c.getAtcSequences().getFirst().getStcSequences().getFirst().setPresentationEndTime45kHz(3));
		for (Consumer<ClipInfo> change : changes) {
			ClipInfo output = new ClipInfo();
			AtcDeltaPreservation.copy(source, output);
			change.accept(output);
			assertThatThrownBy(() -> AtcDeltaPreservation.validateOutput(source, output))
					.isInstanceOf(IOException.class);
		}
	}

	private void assertIneligible(Consumer<ClipInfo> change, int pcr, String reason) throws Exception {
		ClipInfo clip = clip();
		change.accept(clip);
		Path path = write("invalid.clpi", clip);
		assertThatThrownBy(() -> AtcDeltaPreservation.validate(path, pcr)).isInstanceOf(IOException.class)
				.hasMessageContaining(path.toString()).hasMessageContaining(reason);
	}

	private Path write(String name, ClipInfo clip) throws IOException {
		Path path = temp.resolve(name);
		try (var out = Files.newOutputStream(path)) {
			new ClipInfoWriter().write(clip, out);
		}
		return path;
	}

	private static ClipInfo clip() {
		ClipInfo clip = new ClipInfo();
		clip.setAtcDelta(true);
		clip.setAtcDeltas(List.of(delta(0x8000_0001L, "01234", "M2TS"), delta(0xffff_ffffL, "ABCDE", "CLPI")));
		clip.setAtcSequences(List.of(atc()));
		clip.setTsRecordingStartPts(Timestamp.ofTicks(8192));
		clip.setTsRecordingEndPts(Timestamp.ofTicks(16384));
		clip.setDuration(Timestamp.ofTicks(8192));
		ClipStream stream = new ClipStream();
		stream.setPid(0x1011);
		stream.setCodingType(StreamCodingType.H264_AVC);
		stream.setVideoFormat(6);
		stream.setFrameRate(3);
		stream.setAspectRatio(3);
		clip.setStreams(List.of(stream));
		EpMap.EpMapEntry entry = new EpMap.EpMapEntry();
		entry.setSpn(4);
		entry.setPtsTicks(8192);
		EpMap.EpMapStream epStream = new EpMap.EpMapStream();
		epStream.setPid(0x1011);
		epStream.setEntries(List.of(entry));
		EpMap epMap = new EpMap();
		epMap.setStreams(List.of(epStream));
		clip.setEpMap(epMap);
		return clip;
	}

	private static AtcDelta delta(long value, String id, String code) {
		AtcDelta delta = new AtcDelta();
		delta.setDelta(value);
		delta.setFileId(id);
		delta.setFileCode(code);
		return delta;
	}

	private static AtcSequence atc() {
		AtcSequence atc = new AtcSequence();
		atc.setStcSequences(List.of(stc()));
		return atc;
	}

	private static StcSequence stc() {
		StcSequence stc = new StcSequence();
		stc.setPcrPid(PCR);
		stc.setPresentationStartTime45kHz(4096);
		stc.setPresentationEndTime45kHz(8192);
		return stc;
	}
}
