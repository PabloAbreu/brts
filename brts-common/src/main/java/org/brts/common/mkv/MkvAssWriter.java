/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/main/java/org/brts/common/mkv/MkvAssWriter.java' is part of BRTS.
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

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

import lombok.extern.slf4j.Slf4j;

/** Reconstructs standalone ASS/SSA from Matroska codec-private headers and timed blocks. */
@Slf4j
final class MkvAssWriter {
	static final String EVENT_FIELDS = "Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text";
	private static final String ASS_STYLE = "Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding";
	private static final String SSA_STYLE = "Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, TertiaryColour, BackColour, Bold, Italic, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, AlphaLevel, Encoding";
	private static final long SECOND = 1_000_000_000L;
	private static final long CENTISECOND = 10_000_000L;

	private final OutputStream out;
	private final String context;
	private final String newline;
	private final boolean ass;
	private final Map<String, List<String>> sections = new LinkedHashMap<>();
	private final Map<String, String> sectionNames = new LinkedHashMap<>();
	private final Map<String, String> styles = new LinkedHashMap<>();
	private final List<Event> events = new ArrayList<>();
	private String[] inputEventFields;

	MkvAssWriter(OutputStream out, byte[] header, boolean assCodec, boolean crlf, String context) throws IOException {
		this.out = out;
		this.context = context;
		String text = decode(header, context + " codec private");
		// FFmpeg may expose SSA with AV_CODEC_ID_ASS. The retained script identifies the dialect.
		ass = assCodec && !text.lines().anyMatch(line -> line.trim().equalsIgnoreCase("ScriptType: v4.00"));
		newline = ass && crlf ? "\r\n" : "\n";
		String section = "";
		for (String raw : text.replace("\r\n", "\n").replace('\r', '\n').split("\n")) {
			String line = raw.trim();
			if (line.startsWith("[") && line.endsWith("]")) {
				section = line.substring(1, line.length() - 1).toLowerCase(Locale.ROOT);
				sectionNames.putIfAbsent(section, line.substring(1, line.length() - 1));
				sections.computeIfAbsent(section, key -> new ArrayList<>());
			} else if (!line.isEmpty()) {
				if (section.isEmpty())
					throw invalid("header data outside a section");
				if (section.equals("events")) {
					if (line.toLowerCase(Locale.ROOT).startsWith("format:")) {
						inputEventFields = fields(line.substring(7));
						if (!inputEventFields[inputEventFields.length - 1].equals("text"))
							throw invalid("Text must be the last event field");
					} else if (!line.startsWith(";")) {
						throw invalid("unexpected event data in codec private");
					}
				} else {
					sections.get(section).add(raw);
				}
			}
		}
		normalizeStyles();
	}

	/** Converts ticks to nanoseconds without floating point or overflow. */
	static long nanos(long ticks, long numerator, long denominator, String context) throws IOException {
		if (numerator <= 0 || denominator <= 0)
			throw new IOException("Invalid subtitle time base: " + context);
		try {
			return BigInteger.valueOf(ticks).multiply(BigInteger.valueOf(numerator))
					.divide(BigInteger.valueOf(denominator)).longValueExact();
		} catch (ArithmeticException e) {
			throw new IOException("Subtitle timestamp overflow: " + context, e);
		}
	}

	void packet(byte[] data, Long startNs, long durationNs, String packetContext) throws IOException {
		String text = decode(data, packetContext);
		String[] parts;
		long readOrder;
		String layer;
		String[] tail;
		try {
			if (text.startsWith("Dialogue:")) {
				String[] format = inputEventFields == null ? fields((ass ? "Layer, " : "Marked, ") + EVENT_FIELDS)
						: inputEventFields;
				parts = text.substring(9).stripLeading().split(",", format.length);
				if (parts.length != format.length)
					throw invalid("incomplete Dialogue in " + packetContext);
				Map<String, String> values = new LinkedHashMap<>();
				for (int i = 0; i < format.length; i++)
					values.put(format[i], parts[i]);
				readOrder = events.size();
				layer = values.getOrDefault("layer", "0");
				tail = new String[7];
				String[] names = { "style", "name", "marginl", "marginr", "marginv", "effect", "text" };
				for (int i = 0; i < names.length; i++) {
					tail[i] = values.get(names[i]);
					if (tail[i] == null)
						throw invalid("missing " + names[i] + " in " + packetContext);
				}
			} else {
				// Text is the ninth field and can contain any number of commas.
				parts = text.split(",", 9);
				if (parts.length != 9)
					throw invalid("expected nine Matroska subtitle fields in " + packetContext);
				readOrder = Long.parseLong(parts[0].trim());
				if (readOrder < 0)
					throw invalid("negative ReadOrder in " + packetContext);
				layer = parts[1];
				tail = Arrays.copyOfRange(parts, 2, 9);
			}
			if (ass) {
				if (layer.isBlank())
					layer = "0";
				int number = Integer.parseInt(layer.trim());
				if (number < 0)
					throw invalid("negative Layer in " + packetContext);
				layer = Integer.toString(number);
			} else
				layer = "Marked=0";
			for (int i = 2; i <= 4; i++) {
				if (Integer.parseInt(tail[i].trim()) < 0)
					throw invalid("negative margin in " + packetContext);
			}
		} catch (NumberFormatException e) {
			throw new IOException("Invalid subtitle numeric field: " + packetContext, e);
		}
		if (tail[0].isBlank())
			tail[0] = "Default";
		if (startNs == null) {
			log.warn("Missing subtitle timestamp in {}; using zero", packetContext);
			startNs = 0L;
		}
		if (text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0)
			throw invalid("embedded physical newline in " + packetContext + "; use ASS line-break escapes");
		events.add(new Event(readOrder, layer, tail, startNs, durationNs, packetContext));
	}

	void finish() throws IOException {
		// A separate chronological view supplies fallback durations; output remains in ReadOrder.
		TreeSet<Long> starts = new TreeSet<>();
		for (Event event : events)
			starts.add(event.start);
		for (Event event : events) {
			if (!styles.containsKey(event.tail[0])) {
				log.warn("Missing subtitle style '{}' in {}; generating a default definition", event.tail[0], context);
				styles.put(event.tail[0], defaultStyle(event.tail[0]));
			}
			long duration = event.duration;
			if (duration <= 0) {
				duration = 2 * SECOND;
				Long next = starts.higher(event.start);
				if (next != null) {
					// Saturating difference: extreme timestamps must not wrap to a negative duration.
					BigInteger gap = BigInteger.valueOf(next).subtract(BigInteger.valueOf(event.start));
					duration = gap.min(BigInteger.valueOf(duration)).longValueExact();
				}
				log.warn("Missing subtitle duration in {}; using {} ms", event.context, duration / 1_000_000);
			}
			try {
				event.end = Math.addExact(event.start, duration);
			} catch (ArithmeticException e) {
				throw new IOException("Subtitle end timestamp overflow: " + event.context, e);
			}
			if (event.start < 0)
				log.warn("Clipping negative subtitle timestamp in {}", event.context);
		}
		List<String> info = new ArrayList<>(sections.getOrDefault("script info", List.of()));
		info.removeIf(line -> line.trim().toLowerCase(Locale.ROOT).startsWith("scripttype:"));
		info.add(0, "ScriptType: " + (ass ? "v4.00+" : "v4.00"));
		boolean hasX = hasHeader(info, "playresx:");
		boolean hasY = hasHeader(info, "playresy:");
		if (!hasX && !hasY) {
			log.warn("Missing subtitle script resolution in {}; using 384x288", context);
			info.add("PlayResX: 384");
			info.add("PlayResY: 288");
		} else if (!hasX || !hasY) {
			String present = hasX ? "playresx:" : "playresy:";
			int value = resolution(info, present);
			long derived = hasX ? (value == 1280 ? 1024 : (long) value * 3 / 4)
					: (value == 1024 ? 1280 : (long) value * 4 / 3);
			derived = Math.max(1, derived);
			log.warn("Missing subtitle {} in {}; deriving {} from retained resolution", hasX ? "PlayResY" : "PlayResX",
					context, derived);
			info.add((hasX ? "PlayResY: " : "PlayResX: ") + derived);
		}
		writeSection("Script Info", info);
		List<String> styleLines = new ArrayList<>();
		styleLines.add("Format: " + (ass ? ASS_STYLE : SSA_STYLE));
		styleLines.addAll(styles.values());
		writeSection(ass ? "V4+ Styles" : "V4 Styles", styleLines);
		for (var section : sections.entrySet()) {
			String name = section.getKey();
			if (!name.equals("script info") && !name.equals("events") && !name.equals("v4+ styles")
					&& !name.equals("v4 styles"))
				writeSection(sectionNames.get(name), section.getValue());
		}
		writeLine("[Events]");
		writeLine("Format: " + (ass ? "Layer, " : "Marked, ") + EVENT_FIELDS);
		events.sort(Comparator.comparingLong(event -> event.order));
		for (Event event : events) {
			if (event.end <= 0)
				continue;
			long start = centiseconds(Math.max(0, event.start));
			long end = centiseconds(event.end);
			if (end <= start)
				end = start + 1;
			writeLine("Dialogue: " + event.layer + "," + timestamp(start) + "," + timestamp(end) + ","
					+ String.join(",", event.tail));
		}
	}

	private void normalizeStyles() throws IOException {
		String[] canonical = fields(ass ? ASS_STYLE : SSA_STYLE);
		String[] format = canonical;
		for (String raw : sections.getOrDefault(ass ? "v4+ styles" : "v4 styles", List.of())) {
			String line = raw.trim();
			if (line.toLowerCase(Locale.ROOT).startsWith("format:"))
				format = fields(line.substring(7));
			else if (line.toLowerCase(Locale.ROOT).startsWith("style:")) {
				String[] values = line.substring(6).stripLeading().split(",", -1);
				if (values.length != format.length)
					throw invalid("malformed style definition");
				String[] ordered = new String[canonical.length];
				for (int i = 0; i < canonical.length; i++) {
					int index = Arrays.asList(format).indexOf(canonical[i]);
					if (index < 0)
						throw invalid("missing style field " + canonical[i]);
					ordered[i] = values[index];
				}
				if (ordered[0].isBlank())
					throw invalid("empty style name");
				styles.put(ordered[0], "Style: " + String.join(",", ordered));
			}
		}
		if (styles.isEmpty()) {
			log.warn("Missing subtitle styles in {}; generating Default", context);
			styles.put("Default", defaultStyle("Default"));
		}
	}

	private String defaultStyle(String name) {
		return "Style: " + name
				+ (ass ? ",Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,1,0,2,10,10,10,1"
						: ",Arial,20,16777215,255,0,0,0,0,1,1,0,2,10,10,10,0,1");
	}

	private static boolean hasHeader(List<String> lines, String name) {
		return lines.stream().anyMatch(line -> line.trim().toLowerCase(Locale.ROOT).startsWith(name));
	}

	private int resolution(List<String> info, String name) throws IOException {
		String line = info.stream().filter(value -> value.trim().toLowerCase(Locale.ROOT).startsWith(name)).findFirst()
				.orElseThrow();
		try {
			int value = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
			if (value <= 0)
				throw invalid("nonpositive script resolution");
			return value;
		} catch (NumberFormatException e) {
			throw new IOException("Invalid script resolution in " + context, e);
		}
	}

	private static String[] fields(String text) {
		return text.trim().toLowerCase(Locale.ROOT).split("\\s*,\\s*");
	}

	private static String decode(byte[] data, String context) throws IOException {
		int end = data.length;
		while (end > 0 && data[end - 1] == 0)
			end--;
		try {
			String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data, 0, end)).toString();
			if (text.startsWith("\uFEFF"))
				text = text.substring(1);
			if (text.indexOf('\0') >= 0)
				throw new IOException("Embedded NUL in subtitle data: " + context);
			for (int i = 0; i < text.length(); i++) {
				char value = text.charAt(i);
				if ((value < 32 && value != '\n' && value != '\r' && value != '\t') || value == 127)
					throw new IOException("Invalid control character in subtitle data: " + context);
			}
			// Packets from compatibility sources may have a terminal physical line ending.
			return text.replaceFirst("[\\r\\n]+$", "");
		} catch (CharacterCodingException e) {
			throw new IOException("Invalid UTF-8 subtitle data: " + context, e);
		}
	}

	private static long centiseconds(long nanos) {
		return nanos / CENTISECOND + (nanos % CENTISECOND >= CENTISECOND / 2 ? 1 : 0);
	}

	private static String timestamp(long cs) {
		return String.format(Locale.ROOT, "%d:%02d:%02d.%02d", cs / 360000, cs / 6000 % 60, cs / 100 % 60, cs % 100);
	}

	private void writeSection(String name, List<String> lines) throws IOException {
		writeLine("[" + name + "]");
		for (String line : lines)
			writeLine(line);
		writeLine("");
	}

	private void writeLine(String line) throws IOException {
		out.write((line + newline).getBytes(StandardCharsets.UTF_8));
	}

	private IOException invalid(String detail) {
		return new IOException("Invalid ASS/SSA in " + context + ": " + detail);
	}

	private static final class Event {
		final long order;
		final String layer;
		final String[] tail;
		final long start;
		final long duration;
		final String context;
		long end;

		Event(long order, String layer, String[] tail, long start, long duration, String context) {
			this.order = order;
			this.layer = layer;
			this.tail = tail;
			this.start = start;
			this.duration = duration;
			this.context = context;
		}
	}
}
