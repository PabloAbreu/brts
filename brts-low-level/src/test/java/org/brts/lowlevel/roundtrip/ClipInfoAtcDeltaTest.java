/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/test/java/org/brts/lowlevel/roundtrip/ClipInfoAtcDeltaTest.java' is part of BRTS.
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
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;

import org.brts.common.exception.ParseException;
import org.brts.common.json.JsonMapperFactory;
import org.brts.common.test.sampledata.RequiresSamples;
import org.brts.common.test.sampledata.Samples;
import org.brts.lowlevel.model.clpi.ClipInfo;
import org.brts.lowlevel.model.clpi.ClipInfo.AtcDelta;
import org.brts.lowlevel.parser.ClipInfoParser;
import org.brts.lowlevel.writer.ClipInfoWriter;
import org.junit.jupiter.api.Test;

class ClipInfoAtcDeltaTest {

	private static final byte[] RECORDS = HexFormat.of()
			.parseHex("0002 80000001 3031323334 4d325453 00 ffffffff 4142434445 434c5049 00".replace(" ", ""));
	private final ClipInfoParser parser = new ClipInfoParser();
	private final ClipInfoWriter writer = new ClipInfoWriter();

	@Test
	void independentFixtureWithVariableTsTypeLengthAndMultipleUnsignedDeltas() throws Exception {
		byte[] source = fixture(7, RECORDS);
		ClipInfo model = parse(source);
		assertThat(model.isAtcDelta()).isTrue();
		assertThat(model.getAtcDeltas()).hasSize(2);
		assertDelta(model.getAtcDeltas().get(0), 0x8000_0001L, "01234", "M2TS");
		assertDelta(model.getAtcDeltas().get(1), 0xffff_ffffL, "ABCDE", "CLPI");
		byte[] written = write(model);
		assertThat(deltaBytes(written)).isEqualTo(RECORDS);
		assertThat(parse(written).getAtcDeltas()).usingRecursiveComparison().isEqualTo(model.getAtcDeltas());
		var mapper = JsonMapperFactory.get();
		ClipInfo json = mapper.readValue(mapper.writeValueAsBytes(model), ClipInfo.class);
		assertThat(deltaBytes(write(json))).isEqualTo(RECORDS);
	}

	@Test
	void emptyTableAndZeroLengthTsTypeAreAccepted() throws Exception {
		ClipInfo parsed = parse(fixture(0, new byte[] { 0, 0 }));
		assertThat(parsed.isAtcDelta()).isTrue();
		assertThat(parsed.getAtcDeltas()).isEmpty();
		assertThat(deltaBytes(write(parsed))).containsExactly(0, 0);
		ClipInfo absent = parse(write(new ClipInfo()));
		assertThat(absent.isAtcDelta()).isFalse();
		assertThat(absent.getAtcDeltas()).isNull();
	}

	@Test
	void rejectsRecordsOutsideSectionAndPhysicalTruncation() throws Exception {
		byte[] bytes = fixture(7, RECORDS);
		int sectionEnd = 44 + ByteBuffer.wrap(bytes).getInt(40);
		for (int len = 0; len < RECORDS.length; len++) {
			byte[] truncated = Arrays.copyOf(bytes, bytes.length);
			ByteBuffer.wrap(truncated).putInt(40, sectionEnd - RECORDS.length + len - 44);
			assertThatThrownBy(() -> parse(truncated)).isInstanceOf(ParseException.class)
					.hasMessageContaining("CLPI ClipInfo");
		}
		assertThatThrownBy(() -> parse(Arrays.copyOf(bytes, sectionEnd - 1))).isInstanceOf(IOException.class);
		byte[] overlapping = Arrays.copyOf(bytes, bytes.length);
		ByteBuffer.wrap(overlapping).putInt(40, ByteBuffer.wrap(overlapping).getInt(8) - 43);
		assertThatThrownBy(() -> parse(overlapping)).isInstanceOf(ParseException.class)
				.hasMessageContaining("Invalid CLPI ClipInfo length");
	}

	@Test
	void rejectsInvalidTsLengthsAndNonAsciiIdentifiers() throws Exception {
		byte[] bytes = fixture(7, RECORDS);
		ByteBuffer.wrap(bytes).putShort(188, (short) 4);
		assertThatThrownBy(() -> parse(bytes)).isInstanceOf(ParseException.class)
				.hasMessageContaining("TS type info length");
		ByteBuffer.wrap(bytes).putShort(188, (short) 0xffff);
		assertThatThrownBy(() -> parse(bytes)).isInstanceOf(ParseException.class).hasMessageContaining("TS type info");
		byte[] nonAscii = fixture(7, RECORDS);
		nonAscii[190 + 7 + 2 + 4] = (byte) 0x80;
		assertThatThrownBy(() -> parse(nonAscii)).isInstanceOf(ParseException.class).hasMessageContaining("Non-ASCII");
	}

	@Test
	void validatesFlagCountUnsignedValuesAndAsciiBeforeOutput() throws Exception {
		ClipInfo model = new ClipInfo();
		AtcDelta delta = delta(0xffff_ffffL, "01234", "M2TS");
		model.setAtcDeltas(List.of(delta));
		assertRejected(model, "flag");
		model.setAtcDelta(true);
		model.setAtcDeltas(Collections.nCopies(256, delta));
		assertRejected(model, "count");
		model.setAtcDeltas(Collections.nCopies(255, delta));
		assertThat(parse(write(model)).getAtcDeltas()).hasSize(255);
		model.setAtcDeltas(List.of(delta));
		for (long bad : new long[] { -1, 0x1_0000_0000L }) {
			delta.setDelta(bad);
			assertRejected(model, "ATC delta 0");
		}
		delta.setDelta(0);
		for (String bad : new String[] { "1234", "123456", "1234é" }) {
			delta.setFileId(bad);
			assertRejected(model, "file ID");
		}
		delta.setFileId("01234");
		delta.setFileCode("M2Té");
		assertRejected(model, "file code");
		model.setAtcDeltas(Collections.singletonList(null));
		assertRejected(model, "is null");
	}

	@Test
	@RequiresSamples("PB/BDMV/CLIPINF/00616.clpi")
	void realPbDeltaRecordRoundTrips() throws Exception {
		byte[] source = Files.readAllBytes(Samples.sample("PB/BDMV/CLIPINF/00616.clpi"));
		ClipInfo model = parse(source);
		assertThat(model.getAtcDeltas()).hasSize(1);
		assertDelta(model.getAtcDeltas().get(0), 0x008c32ceL, "00617", "M2TS");
		assertThat(deltaBytes(write(model))).isEqualTo(deltaBytes(source));
	}

	@Test
	@RequiresSamples("AV3/BDMV/CLIPINF/00294.clpi")
	void realAvatarAlternativeSuccessorsRoundTrip() throws Exception {
		Path path = Samples.sample("AV3/BDMV/CLIPINF/00294.clpi");
		byte[] source = Files.readAllBytes(path);
		ClipInfo model = parse(source);
		assertThat(model.getAtcDeltas()).hasSize(2);
		assertDelta(model.getAtcDeltas().get(0), 0x00205009L, "00679", "M2TS");
		assertDelta(model.getAtcDeltas().get(1), 0x00205009L, "00680", "M2TS");
		assertThat(deltaBytes(write(model))).isEqualTo(deltaBytes(source));
	}

	private static AtcDelta delta(long value, String id, String code) {
		AtcDelta result = new AtcDelta();
		result.setDelta(value);
		result.setFileId(id);
		result.setFileCode(code);
		return result;
	}

	private static void assertDelta(AtcDelta value, long delta, String id, String code) {
		assertThat(value.getDelta()).isEqualTo(delta);
		assertThat(value.getFileId()).isEqualTo(id);
		assertThat(value.getFileCode()).isEqualTo(code);
	}

	private void assertRejected(ClipInfo model, String message) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		assertThatThrownBy(() -> writer.write(model, out)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining(message);
		assertThat(out.size()).isZero();
	}

	private ClipInfo parse(byte[] bytes) throws IOException {
		return parser.parse(new ByteArrayInputStream(bytes));
	}

	private byte[] write(ClipInfo model) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		writer.write(model, out);
		return out.toByteArray();
	}

	// Build the ClipInfo section independently of the writer, reusing only the unrelated later sections.
	private byte[] fixture(int tsLength, byte[] records) throws IOException {
		byte[] base = write(new ClipInfo());
		int oldEnd = ByteBuffer.wrap(base).getInt(8);
		int newEnd = 190 + tsLength + records.length;
		byte[] result = new byte[base.length + newEnd - oldEnd];
		System.arraycopy(base, 0, result, 0, 40);
		ByteBuffer header = ByteBuffer.wrap(result);
		for (int pos = 8; pos <= 24; pos += 4) {
			header.putInt(pos, ByteBuffer.wrap(base).getInt(pos) + newEnd - oldEnd);
		}
		header.putInt(40, newEnd - 44);
		result[46] = 1;
		result[47] = 1;
		result[51] = 1;
		header.putShort(188, (short) tsLength);
		if (tsLength != 0) {
			System.arraycopy(HexFormat.of().parseHex("8048444d56aabb"), 0, result, 190, tsLength);
		}
		System.arraycopy(records, 0, result, 190 + tsLength, records.length);
		System.arraycopy(base, oldEnd, result, newEnd, base.length - oldEnd);
		return result;
	}

	private static byte[] deltaBytes(byte[] bytes) {
		ByteBuffer buffer = ByteBuffer.wrap(bytes);
		int start = 190 + Short.toUnsignedInt(buffer.getShort(188));
		int count = Byte.toUnsignedInt(bytes[start + 1]);
		return Arrays.copyOfRange(bytes, start, start + 2 + count * 14);
	}
}
