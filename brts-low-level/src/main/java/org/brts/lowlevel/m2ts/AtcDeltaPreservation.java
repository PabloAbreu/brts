/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/main/java/org/brts/lowlevel/m2ts/AtcDeltaPreservation.java' is part of BRTS.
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

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import org.brts.lowlevel.model.clpi.ClipInfo;
import org.brts.lowlevel.model.clpi.ClipInfo.AtcDelta;
import org.brts.lowlevel.model.clpi.ClipInfo.AtcSequence;
import org.brts.lowlevel.model.clpi.ClipInfo.StcSequence;
import org.brts.lowlevel.parser.ClipInfoParser;

/** CLPI-specific eligibility for preservation, not a guarantee of transport or seamless-playback compatibility. */
public final class AtcDeltaPreservation {

	private AtcDeltaPreservation() {
	}

	/**
	 * Reads and checks the source CLPI against the PCR PID from its source M2TS PMT. Inventory callers can use this
	 * before budgeting; the writer still performs its independent stream, timing and transport checks. Non-delta movie
	 * clips retain their existing eligibility. ATC-delta support is experimental and does not validate seamless clocks.
	 *
	 * @param clpiPath     source CLPI path
	 * @param sourcePcrPid PCR PID reported by the source M2TS PMT
	 * @return the parsed source CLPI
	 * @throws IOException if the CLPI cannot be read or its preservation topology is unsupported
	 */
	public static ClipInfo validate(Path clpiPath, int sourcePcrPid) throws IOException {
		try {
			ClipInfo clip = new ClipInfoParser().parse(clpiPath);
			check(clip.getApplicationType() == ClipInfo.APPLICATION_TYPE_MOVIE,
					"only movie CLPI application type is supported");
			if (clip.isAtcDelta()) {
				List<AtcSequence> atcs = clip.getAtcSequences();
				check(atcs != null && atcs.size() == 1 && atcs.get(0) != null,
						"ATC-delta requires exactly one ATC sequence");
				AtcSequence atc = atcs.get(0);
				check(atc.getSpnAtcStart() == 0, "ATC-delta spnAtcStart must be zero");
				check(atc.getOffsetStcId() == 0, "ATC-delta offsetStcId must be zero");
				List<StcSequence> stcs = atc.getStcSequences();
				check(stcs != null && stcs.size() == 1 && stcs.get(0) != null,
						"ATC-delta requires exactly one STC sequence");
				StcSequence stc = stcs.get(0);
				check(stc.getSpnStcStart() == 0, "ATC-delta spnStcStart must be zero");
				check(sourcePcrPid >= 0x20 && sourcePcrPid < 0x1fff && stc.getPcrPid() == sourcePcrPid,
						"ATC-delta STC PCR PID " + stc.getPcrPid() + " does not match valid source M2TS PCR PID "
								+ sourcePcrPid);
				byte[] table = deltaTable(clpiPath);
				check(table[0] == 0, "ATC-delta table reserved byte is nonzero and cannot be preserved");
				for (int i = 0; i < (table[1] & 0xff); i++)
					check(table[2 + i * 14 + 13] == 0,
							"ATC-delta record " + i + " reserved byte is nonzero and cannot be preserved");
			}
			return clip;
		} catch (IOException | RuntimeException e) {
			throw new IOException("CLPI preservation eligibility for " + clpiPath + ": " + e.getMessage(), e);
		}
	}

	/** Copies only source clock metadata, leaving the rebuilt EP map and packet count untouched. */
	static void copy(ClipInfo source, ClipInfo output) {
		if (!source.isAtcDelta())
			return;
		List<AtcDelta> deltas = new ArrayList<>();
		for (AtcDelta original : source.getAtcDeltas()) {
			AtcDelta delta = new AtcDelta();
			delta.setDelta(original.getDelta());
			delta.setFileId(original.getFileId());
			delta.setFileCode(original.getFileCode());
			deltas.add(delta);
		}
		AtcSequence originalAtc = source.getAtcSequences().getFirst();
		StcSequence originalStc = originalAtc.getStcSequences().getFirst();
		StcSequence stc = new StcSequence();
		stc.setPcrPid(originalStc.getPcrPid());
		stc.setSpnStcStart(originalStc.getSpnStcStart());
		stc.setPresentationStartTime45kHz(originalStc.getPresentationStartTime45kHz());
		stc.setPresentationEndTime45kHz(originalStc.getPresentationEndTime45kHz());
		AtcSequence atc = new AtcSequence();
		atc.setSpnAtcStart(originalAtc.getSpnAtcStart());
		atc.setOffsetStcId(originalAtc.getOffsetStcId());
		atc.setStcSequences(List.of(stc));
		output.setAtcDelta(true);
		output.setAtcDeltas(deltas);
		output.setAtcSequences(List.of(atc));
	}

	static void validateOutput(ClipInfo source, ClipInfo output) throws IOException {
		check(source.isAtcDelta() == output.isAtcDelta(), "regenerated CLPI ATC-delta flag changed");
		if (!source.isAtcDelta())
			return;
		List<AtcDelta> a = source.getAtcDeltas();
		List<AtcDelta> b = output.getAtcDeltas();
		check(a != null && b != null && a.size() == b.size(), "regenerated CLPI ATC-delta count changed");
		for (int i = 0; i < a.size(); i++) {
			AtcDelta x = a.get(i), y = b.get(i);
			check(x != null && y != null && x.getDelta() == y.getDelta() && Objects.equals(x.getFileId(), y.getFileId())
					&& Objects.equals(x.getFileCode(), y.getFileCode()),
					"regenerated CLPI ATC-delta record " + i + " changed");
		}
		List<AtcSequence> as = source.getAtcSequences(), bs = output.getAtcSequences();
		check(as != null && bs != null && as.size() == 1 && bs.size() == 1 && as.get(0) != null && bs.get(0) != null,
				"regenerated CLPI ATC sequence count changed");
		AtcSequence x = as.get(0), y = bs.get(0);
		check(x.getSpnAtcStart() == y.getSpnAtcStart() && x.getOffsetStcId() == y.getOffsetStcId(),
				"regenerated CLPI ATC sequence changed");
		check(x.getStcSequences() != null && y.getStcSequences() != null && x.getStcSequences().size() == 1
				&& y.getStcSequences().size() == 1 && x.getStcSequences().get(0) != null
				&& y.getStcSequences().get(0) != null, "regenerated CLPI STC sequence count changed");
		StcSequence xs = x.getStcSequences().get(0), ys = y.getStcSequences().get(0);
		check(xs.getPcrPid() == ys.getPcrPid() && xs.getSpnStcStart() == ys.getSpnStcStart()
				&& xs.getPresentationStartTime45kHz() == ys.getPresentationStartTime45kHz()
				&& xs.getPresentationEndTime45kHz() == ys.getPresentationEndTime45kHz(),
				"regenerated CLPI STC sequence changed");
	}

	static void validateTableBytes(Path source, Path output) throws IOException {
		check(Arrays.equals(deltaTable(source), deltaTable(output)), "regenerated CLPI ATC-delta table bytes changed");
	}

	/** The parser's last ATS is only the end of its scan, not necessarily the end of the clip. */
	static ArrivalBounds arrivalBounds(Path path) throws IOException {
		try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "r")) {
			long length = file.length();
			check(length >= 192 && length % 192 == 0, "invalid M2TS length for arrival-clock diagnostics: " + path);
			long first = Integer.toUnsignedLong(file.readInt()) & 0x3fff_ffffL;
			file.seek(length - 192);
			long last = Integer.toUnsignedLong(file.readInt()) & 0x3fff_ffffL;
			return new ArrivalBounds(first, last);
		}
	}

	record ArrivalBounds(long first27MHz, long last27MHz) {
	}

	private static byte[] deltaTable(Path path) throws IOException {
		try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "r")) {
			file.seek(188); // ts_type_info_block length, after the fixed ClipInfo fields
			int tsTypeLength = file.readUnsignedShort();
			file.seek(190L + tsTypeLength);
			int reserved = file.readUnsignedByte();
			int count = file.readUnsignedByte();
			byte[] table = new byte[2 + count * 14];
			table[0] = (byte) reserved;
			table[1] = (byte) count;
			file.readFully(table, 2, count * 14);
			return table;
		}
	}

	private static void check(boolean condition, String reason) throws IOException {
		if (!condition)
			throw new IOException(reason);
	}
}
