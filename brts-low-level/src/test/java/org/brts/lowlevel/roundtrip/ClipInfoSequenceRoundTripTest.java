/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/test/java/org/brts/lowlevel/roundtrip/ClipInfoSequenceRoundTripTest.java' is part of BRTS.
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

package org.brts.lowlevel.roundtrip;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;

import org.brts.common.exception.ParseException;
import org.brts.common.json.JsonMapperFactory;
import org.brts.common.model.Timestamp;
import org.brts.lowlevel.model.clpi.ClipInfo;
import org.brts.lowlevel.model.clpi.ClipInfo.AtcSequence;
import org.brts.lowlevel.model.clpi.ClipInfo.StcSequence;
import org.brts.lowlevel.parser.ClipInfoParser;
import org.brts.lowlevel.writer.ClipInfoWriter;
import org.junit.jupiter.api.Test;

class ClipInfoSequenceRoundTripTest {

	private final ClipInfoParser parser = new ClipInfoParser();
	private final ClipInfoWriter writer = new ClipInfoWriter();

	// Independent CLPI SequenceInfo: two ATCs, three STCs, non-zero IDs, PIDs and packet numbers.
	private static final byte[] MULTI_SEQUENCE = HexFormat.of()
			.parseHex(("00000038 0002" + " 80000001 0207" + " 1011 80000002 00000064 000000c8"
					+ " 1fff ffffffff fffffff0 ffffffff" + " fffffffe 0109" + " 1234 fffffffd 0000000a 00000032")
					.replace(" ", ""));

	@Test
	void parsesIndependentMultiSequenceAndWritesExactBytes() throws Exception {
		byte[] source = replaceSequence(write(new ClipInfo()), MULTI_SEQUENCE);
		ClipInfo parsed = parser.parse(new ByteArrayInputStream(source));
		assertThat(parsed.getAtcSequences()).hasSize(2);
		AtcSequence first = parsed.getAtcSequences().get(0);
		assertThat(first.getSpnAtcStart()).isEqualTo(0x8000_0001L);
		assertThat(first.getOffsetStcId()).isEqualTo(7);
		assertThat(first.getStcSequences()).hasSize(2);
		StcSequence stc = first.getStcSequences().get(1);
		assertThat(stc.getPcrPid()).isEqualTo(0x1fff);
		assertThat(stc.getSpnStcStart()).isEqualTo(0xffff_ffffL);
		assertThat(stc.getPresentationStartTime45kHz()).isEqualTo(0xffff_fff0L);
		assertThat(stc.getPresentationEndTime45kHz()).isEqualTo(0xffff_ffffL);
		AtcSequence second = parsed.getAtcSequences().get(1);
		assertThat(second.getSpnAtcStart()).isEqualTo(0xffff_fffeL);
		assertThat(second.getOffsetStcId()).isEqualTo(9);
		assertThat(second.getStcSequences()).hasSize(1);
		assertThat(second.getStcSequences().get(0).getPcrPid()).isEqualTo(0x1234);
		assertThat(second.getStcSequences().get(0).getSpnStcStart()).isEqualTo(0xffff_fffdL);
		assertThat(parsed.getTsRecordingStartPts().getTicks()).isEqualTo(200);
		assertThat(parsed.getTsRecordingEndPts().getTicks()).isEqualTo(100);
		assertThat(parsed.getDuration().getTicks()).isEqualTo(310); // clock reset: sum STC durations
		byte[] output = write(parsed);
		assertThat(sequenceBytes(output)).isEqualTo(MULTI_SEQUENCE);
		ClipInfo reparsed = parser.parse(new ByteArrayInputStream(output));
		assertThat(reparsed.getAtcSequences()).usingRecursiveComparison().isEqualTo(parsed.getAtcSequences());
		var mapper = JsonMapperFactory.get();
		ClipInfo fromJson = mapper.readValue(mapper.writeValueAsBytes(parsed), ClipInfo.class);
		assertThat(sequenceBytes(write(fromJson))).isEqualTo(MULTI_SEQUENCE);
	}

	@Test
	void emptySequencesAndEmptyFirstAtcArePreserved() throws Exception {
		ClipInfo empty = new ClipInfo();
		empty.setAtcSequences(List.of());
		ClipInfo parsedEmpty = parser.parse(new ByteArrayInputStream(write(empty)));
		assertThat(parsedEmpty.getAtcSequences()).isEmpty();
		assertThat(parsedEmpty.getDuration().getTicks()).isZero();

		AtcSequence noStc = new AtcSequence();
		noStc.setOffsetStcId(4);
		noStc.setStcSequences(List.of());
		AtcSequence withStc = new AtcSequence();
		StcSequence stc = new StcSequence();
		stc.setPresentationStartTime45kHz(20);
		stc.setPresentationEndTime45kHz(50);
		withStc.setStcSequences(List.of(stc));
		empty.setAtcSequences(List.of(noStc, withStc));
		ClipInfo parsed = parser.parse(new ByteArrayInputStream(write(empty)));
		assertThat(parsed.getAtcSequences()).usingRecursiveComparison().isEqualTo(empty.getAtcSequences());
		assertThat(parsed.getTsRecordingStartPts().getTicks()).isEqualTo(40);
		assertThat(parsed.getDuration().getTicks()).isEqualTo(60);
	}

	@Test
	void legacyTimestampsAreUsedOnlyWhenSequencesAreAbsent() throws Exception {
		ClipInfo model = new ClipInfo();
		model.setTsRecordingStartPts(Timestamp.ofTicks(101));
		model.setTsRecordingEndPts(Timestamp.ofTicks(201));
		ClipInfo parsed = parser.parse(new ByteArrayInputStream(write(model)));
		StcSequence stc = parsed.getAtcSequences().get(0).getStcSequences().get(0);
		assertThat(stc.getPcrPid()).isEqualTo(0x1001);
		assertThat(stc.getPresentationStartTime45kHz()).isEqualTo(50);
		assertThat(stc.getPresentationEndTime45kHz()).isEqualTo(100);
		parsed.setTsRecordingEndPts(Timestamp.ofTicks(999));
		assertThat(sequenceBytes(write(parsed))).isEqualTo(sequenceBytes(write(model)));
	}

	@Test
	void rejectsOutOfRangeValuesAndCountsBeforeOutput() throws Exception {
		ClipInfo model = new ClipInfo();
		model.setAtcSequences(Collections.nCopies(256, new AtcSequence()));
		assertRejected(model, "ATC sequence count");
		AtcSequence atc = new AtcSequence();
		model.setAtcSequences(List.of(atc));
		atc.setStcSequences(Collections.nCopies(256, new StcSequence()));
		assertRejected(model, "STC sequence count");
		atc.setStcSequences(List.of(new StcSequence()));
		atc.setOffsetStcId(256);
		assertRejected(model, "offsetStcId");
		atc.setOffsetStcId(0);
		atc.setSpnAtcStart(0x1_0000_0000L);
		assertRejected(model, "spnAtcStart");
		atc.setSpnAtcStart(0);
		atc.getStcSequences().get(0).setPcrPid(-1);
		assertRejected(model, "pcrPid");
		atc.getStcSequences().get(0).setPcrPid(0);
		atc.getStcSequences().get(0).setPresentationEndTime45kHz(0x1_0000_0000L);
		assertRejected(model, "presentationEndTime45kHz");
	}

	@Test
	void rejectsSequenceCountsThatExceedSectionLength() throws Exception {
		byte[] bytes = write(new ClipInfo());
		int offset = ByteBuffer.wrap(bytes).getInt(8);
		ByteBuffer.wrap(bytes).putInt(offset, 2);
		assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(bytes))).isInstanceOf(ParseException.class)
				.hasMessageContaining("Truncated CLPI SequenceInfo ATC sequence 0");
		ByteBuffer.wrap(bytes).putInt(offset, 8);
		assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(bytes))).isInstanceOf(ParseException.class)
				.hasMessageContaining("Truncated CLPI SequenceInfo STC sequence 0.0");
		ByteBuffer.wrap(bytes).putInt(offset, Integer.MAX_VALUE);
		assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(bytes))).isInstanceOf(ParseException.class)
				.hasMessageContaining("Invalid CLPI SequenceInfo length");
	}

	@Test
	void wrappedStcClockKeepsRawValuesAndHasNonNegativeDuration() throws Exception {
		ClipInfo model = new ClipInfo();
		AtcSequence atc = new AtcSequence();
		StcSequence stc = new StcSequence();
		stc.setPresentationStartTime45kHz(0xffff_fff0L);
		stc.setPresentationEndTime45kHz(0x10);
		atc.setStcSequences(List.of(stc));
		model.setAtcSequences(List.of(atc));
		ClipInfo parsed = parser.parse(new ByteArrayInputStream(write(model)));
		assertThat(parsed.getAtcSequences()).usingRecursiveComparison().isEqualTo(model.getAtcSequences());
		assertThat(parsed.getDuration().getTicks()).isEqualTo(64);
	}

	private void assertRejected(ClipInfo model, String field) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		assertThatThrownBy(() -> writer.write(model, out)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining(field);
		assertThat(out.size()).isZero();
	}

	private byte[] write(ClipInfo model) throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		writer.write(model, out);
		return out.toByteArray();
	}

	private static byte[] sequenceBytes(byte[] bytes) {
		ByteBuffer buffer = ByteBuffer.wrap(bytes);
		int start = buffer.getInt(8);
		return Arrays.copyOfRange(bytes, start, start + 4 + buffer.getInt(start));
	}

	private static byte[] replaceSequence(byte[] original, byte[] section) {
		ByteBuffer header = ByteBuffer.wrap(original);
		int start = header.getInt(8);
		int end = header.getInt(12);
		int paddedLength = (section.length + 3) & ~3;
		int delta = paddedLength - (end - start);
		byte[] result = new byte[original.length + delta];
		System.arraycopy(original, 0, result, 0, start);
		System.arraycopy(section, 0, result, start, section.length);
		System.arraycopy(original, end, result, start + paddedLength, original.length - end);
		ByteBuffer updated = ByteBuffer.wrap(result);
		for (int pos = 12; pos <= 24; pos += 4) {
			updated.putInt(pos, header.getInt(pos) + delta);
		}
		return result;
	}
}
