/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/test/java/org/brts/common/mkv/MkvAssWriterTest.java' is part of BRTS.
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

class MkvAssWriterTest {
	private static final long MS = 1_000_000;

	@Test
	void fallbackWarningsCarryTrackAndPacketContext() throws Exception {
		Logger logger = (Logger) LoggerFactory.getLogger(MkvAssWriter.class);
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			MkvAssWriter writer = writer(out, "", true, false);
			writer.packet(bytes("0,0,Undefined,,0,0,0,,text"), null, 0, "track 5 block 6");
			writer.finish();
			assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage).anyMatch(
					message -> message.contains("Missing subtitle timestamp") && message.contains("track 5 block 6"))
					.anyMatch(message -> message.contains("Missing subtitle duration")
							&& message.contains("track 5 block 6"))
					.anyMatch(message -> message.contains("Missing subtitle style 'Undefined'")
							&& message.contains("track 5"));
		} finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}

	@Test
	void emptyTrackHasValidStructureAndPartialResolutionIsCompleted() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		MkvAssWriter writer = writer(out,
				"[Script Info]\nScriptType: v4.00+\nPlayResY: 720\n[Aegisub Project Garbage]\nVideo File: example.mkv",
				true, false);
		writer.finish();
		String text = out.toString(StandardCharsets.UTF_8);
		assertThat(text).contains("PlayResX: 960", "PlayResY: 720", "[Aegisub Project Garbage]")
				.doesNotContain("Dialogue:").endsWith("Effect, Text\n");
		assertThat(text.indexOf("[V4+ Styles]")).isLessThan(text.indexOf("[Aegisub Project Garbage]"));
		assertThat(text.indexOf("[Aegisub Project Garbage]")).isLessThan(text.indexOf("[Events]"));
	}

	@Test
	void equalReadOrdersRetainDuplicateAndEmptyTextEvents() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		MkvAssWriter writer = writer(out, "", true, false);
		for (String text : new String[] { "first", "second", "first", "" }) {
			writer.packet(bytes("0,0,Default,,0,0,0,," + text), 0L, 1000 * MS, "block");
		}
		writer.finish();
		assertThat(out.toString(StandardCharsets.UTF_8).lines().filter(line -> line.startsWith("Dialogue:")))
				.hasSize(4);
		assertThat(out.toString(StandardCharsets.UTF_8)).contains("first\nDialogue:", "second\nDialogue:")
				.endsWith("Default,,0,0,0,,\n");
	}

	@Test
	void rebuildsMissingEventsAndPreservesLayerTextAndReadOrder() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		MkvAssWriter writer = writer(out,
				"\uFEFF[Script Info]\r\nScriptType: v4.00+\r\nPlayResX: 1896\r\nPlayResY: 1080\0", true, false);
		writer.packet(bytes("2,7,Default,Alice,0,0,0,,  Bonjour, élan{\\i1}\\Nfin  \0"), 1230 * MS, 3030 * MS,
				"track 5 block 2");
		writer.packet(bytes("1,2,Default,,10,20,30,,earlier read order"), 2000 * MS, 3000 * MS, "track 5 block 1");
		writer.finish();
		String text = out.toString(StandardCharsets.UTF_8);
		assertThat(text).containsOnlyOnce("[Events]").containsOnlyOnce("Format: Layer, Start, End");
		assertThat(text).contains("PlayResX: 1896", "PlayResY: 1080", "[V4+ Styles]",
				"Dialogue: 7,0:00:01.23,0:00:04.26,Default,Alice,0,0,0,,  Bonjour, élan{\\i1}\\Nfin  \n");
		assertThat(text.indexOf("earlier read order")).isLessThan(text.indexOf("Bonjour"));
		assertThat(text).doesNotContain("\0", "\uFEFF", "\r").endsWith("\n");
	}

	@Test
	void completeHeaderIsCanonicalizedWithoutDuplicateSections() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		String header = "[Script Info]\nScriptType: v4.00+\nPlayResY: 720\n" + "[V4+ Styles]\nFormat: "
				+ "Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
				+ "Style: Fancy,Arial,71,&H00FFFFFF,&H00FFFFFF,&H000F0F0F,&H000F0F0F,0,0,0,0,100,100,0,0,1,2,3,2,20,20,20,0\n"
				+ "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n";
		MkvAssWriter writer = writer(out, header, true, true);
		writer.packet(bytes("0,3,Fancy,,0,0,0,,text"), 0L, 1000 * MS, "block");
		writer.finish();
		String actual = out.toString(StandardCharsets.UTF_8);
		assertThat(actual).containsOnlyOnce("[Events]").containsOnlyOnce("Style: Fancy,Arial,71");
		assertThat(actual).doesNotContain("Style: Default").contains("Dialogue: 3,0:00:00.00,0:00:01.00,Fancy");
		assertThat(actual.replace("\r\n", "")).doesNotContain("\r", "\n");
	}

	@Test
	void missingDurationsUseNextStrictlyLaterStartWithoutChangingOverlaps() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		MkvAssWriter writer = writer(out, "", true, false);
		writer.packet(bytes("0,0,Unknown,,0,0,0,,fallback"), 0L, 0, "block 0");
		writer.packet(bytes("1,0,Unknown,,0,0,0,,same start"), 0L, 3_000 * MS, "block 1");
		writer.packet(bytes("2,0,Unknown,,0,0,0,,next"), 500 * MS, 0, "block 2");
		writer.finish();
		assertThat(out.toString(StandardCharsets.UTF_8)).contains("Style: Unknown,", "PlayResX: 384",
				"Dialogue: 0,0:00:00.00,0:00:00.50,Unknown,,0,0,0,,fallback",
				"Dialogue: 0,0:00:00.00,0:00:03.00,Unknown,,0,0,0,,same start",
				"Dialogue: 0,0:00:00.50,0:00:02.50,Unknown,,0,0,0,,next");
	}

	@Test
	void ssaDialectUsesMarkedAndIgnoresAssOnlyCrlfFlag() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		MkvAssWriter writer = writer(out, "[Script Info]\nScriptType: v4.00", true, true);
		writer.packet(bytes("1,,Default,Cher,0000,0000,0000,,Bonjour"), 160650 * MS, 1140 * MS, "SSA block");
		writer.finish();
		assertThat(out.toString(StandardCharsets.UTF_8))
				.contains("[V4 Styles]", "Format: Marked, Start, End",
						"Dialogue: Marked=0,0:02:40.65,0:02:41.79,Default,Cher,0000,0000,0000,,Bonjour\n")
				.doesNotContain("[V4+ Styles]", "\r");
	}

	@Test
	void compatibilityDialogueUsesContainerTimingAndKeepsTextCommas() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		MkvAssWriter writer = writer(out, "", true, false);
		writer.packet(bytes("Dialogue: 4,0:00:00.00,0:00:00.00,Default,,0,0,0,,a,b\r\n"), 1000 * MS, 1000 * MS,
				"block");
		writer.finish();
		assertThat(out.toString(StandardCharsets.UTF_8))
				.contains("Dialogue: 4,0:00:01.00,0:00:02.00,Default,,0,0,0,,a,b\n");
	}

	@Test
	void roundingCarriesAndNegativeStartClipsWithoutShiftingEnd() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		MkvAssWriter writer = writer(out, "", true, false);
		writer.packet(bytes("0,0,Default,,0,0,0,,carry"), 59995 * MS, 1000 * MS, "carry");
		writer.packet(bytes("1,0,Default,,0,0,0,,negative"), -500 * MS, 1000 * MS, "negative");
		writer.packet(bytes("2,0,Default,,0,0,0,,before zero"), -2000 * MS, 1000 * MS, "before zero");
		writer.finish();
		assertThat(out.toString(StandardCharsets.UTF_8)).contains("0:01:00.00,0:01:01.00", "0:00:00.00,0:00:00.50")
				.doesNotContain("before zero");
	}

	@Test
	void rejectsCorruptionRatherThanWritingMalformedAss() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		MkvAssWriter writer = writer(out, "", true, false);
		for (String malformed : new String[] { "1,0,Default", "x,0,Default,,0,0,0,,text", "0,-1,Default,,0,0,0,,text",
				"0,0,Default,,0,0,0,,te\0xt", "0,0,Default,,0,0,0,,te\nxt" }) {
			assertThatThrownBy(() -> writer.packet(bytes(malformed), 0L, 1, "track 5 block 6"))
					.isInstanceOf(java.io.IOException.class).hasMessageContaining("track 5");
		}
		assertThatThrownBy(() -> writer.packet(new byte[] { (byte) 0xc3, 0x28 }, 0L, 1, "track 5"))
				.hasMessageContaining("UTF-8");
		assertThat(out.size()).isZero();
	}

	@Test
	void integerTimebaseConversionDetectsOverflow() throws Exception {
		assertThat(MkvAssWriter.nanos(500, 2_000_000, 1, "track 5")).isEqualTo(1_000_000_000);
		assertThat(MkvAssWriter.nanos(90000, 1_000_000_000, 90000, "track 5")).isEqualTo(1_000_000_000);
		assertThatThrownBy(() -> MkvAssWriter.nanos(Long.MAX_VALUE, 2, 1, "track 5")).hasMessageContaining("overflow")
				.hasMessageContaining("track 5");
	}

	private static byte[] bytes(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}

	private static MkvAssWriter writer(ByteArrayOutputStream out, String header, boolean ass, boolean crlf)
			throws Exception {
		return new MkvAssWriter(out, bytes(header), ass, crlf, "track 5");
	}
}
