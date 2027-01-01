/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/main/java/org/brts/lowlevel/writer/ClipInfoWriter.java' is part of BRTS.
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

package org.brts.lowlevel.writer;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

import org.brts.common.io.ByteArrayBinaryWriter;
import org.brts.common.io.BinaryWriter;
import org.brts.common.model.StreamCodingType;
import org.brts.lowlevel.model.clpi.ClipInfo;
import org.brts.lowlevel.model.clpi.ClipInfo.AtcDelta;
import org.brts.lowlevel.model.clpi.ClipInfo.AtcSequence;
import org.brts.lowlevel.model.clpi.ClipInfo.StcSequence;
import org.brts.lowlevel.model.clpi.ClipStream;
import org.brts.lowlevel.model.clpi.EpMap;

import lombok.extern.slf4j.Slf4j;

/**
 * Writer for CLPI (Clip Information) binary files.
 * <p>
 * Generates a standards-compliant {@code XXXXX.clpi} file from a {@link ClipInfo} model. The output is compatible with
 * players that implement the Blu-ray Read-Only spec v2.x/3.x. Version 0200 is used unless the model explicitly requests
 * 0300. Version 0300 preserves HEVC color/HDR attributes; writing version 0100 is not supported.
 * <p>
 * Header layout (40 bytes):
 *
 * <pre>
 *   4 magic ("HDMV") + 4 version ("0200")
 *   5×4 offsets (SequenceInfo, ProgramInfo, CPI, ClipMark, ExtData)
 *   12 reserved bytes
 * </pre>
 *
 * The ClipInfo section always starts immediately at byte 40.
 */
@Slf4j
public class ClipInfoWriter implements BlurayFileWriter<ClipInfo> {

	private static final String MAGIC = "HDMV";

	private static final String DEFAULT_VERSION = "0200";

	private static final String VERSION_300 = "0300";

	/** Fixed header size: 8 magic/version + 20 offsets + 12 reserved. */
	private static final int HEADER_SIZE = 40;

	@Override
	public void write(ClipInfo model, OutputStream output) throws IOException {
		log.info("Writing CLPI file for clip: {}", model.getClipName());
		String version = model.getVersion() != null ? model.getVersion() : DEFAULT_VERSION;
		if (!DEFAULT_VERSION.equals(version) && !VERSION_300.equals(version)) {
			throw new IllegalArgumentException(
					"Unsupported CLPI write version: '" + version + "'; expected 0200 or 0300");
		}
		// Build each section independently, then assemble with correct offsets
		byte[] clipInfoSection = buildClipInfoSection(model);
		byte[] sequenceSection = buildSequenceInfoSection(model);
		byte[] programSection = buildProgramInfoSection(model, version);
		byte[] cpiSection = buildCpiSection(model);
		byte[] clipMarkSection = buildClipMarkSection();
		byte[] extensionSection = buildExtensionSection();

		int clipInfoEnd = HEADER_SIZE + clipInfoSection.length;
		int sequenceOffset = clipInfoEnd;
		int programOffset = sequenceOffset + sequenceSection.length;
		int cpiOffset = programOffset + programSection.length;
		int clipMarkOffset = cpiOffset + cpiSection.length;
		int extensionOffset = clipMarkOffset + clipMarkSection.length;

		@SuppressWarnings("resource")
		BinaryWriter w = new BinaryWriter(output);

		// File header (40 bytes)
		w.writeAscii(MAGIC);
		w.writeAscii(version);
		w.writeInt(sequenceOffset);
		w.writeInt(programOffset);
		w.writeInt(cpiOffset);
		w.writeInt(clipMarkOffset);
		w.writeInt(extensionOffset);
		w.writePadding(12); // reserved

		w.writeBytes(clipInfoSection);
		w.writeBytes(sequenceSection);
		w.writeBytes(programSection);
		w.writeBytes(cpiSection);
		w.writeBytes(clipMarkSection);
		w.writeBytes(extensionSection);
		log.info("Finished writing CLPI file for clip: {}", model.getClipName());
	}

	private byte[] buildExtensionSection() {
		return new byte[4]; // empty extension section (just length=0 ?)
	}

	// -------------------------------------------------------------------------
	// Section builders
	// -------------------------------------------------------------------------

	private byte[] buildClipInfoSection(ClipInfo m) throws IOException {
		List<AtcDelta> deltas = m.getAtcDeltas() != null ? m.getAtcDeltas() : List.of();
		if (!m.isAtcDelta() && !deltas.isEmpty()) {
			throw new IllegalArgumentException("CLPI ATC delta records require the isAtcDelta flag");
		}
		unsignedSequenceValue(deltas.size(), 0xFF, "ATC delta count");
		ByteArrayBinaryWriter wi = new ByteArrayBinaryWriter();
		wi.writePadding(2); // reserved (2 bytes per spec)
		wi.writeByte(m.getClipStreamType());
		wi.writeByte(m.getApplicationType());
		// 31 reserved bits + 1 is_atc_delta bit
		wi.writeInt(m.isAtcDelta() ? 1 : 0);
		wi.writeInt(m.getTsRecordingRate());
		wi.writeInt(m.getNumSourcePackets());
		wi.writePadding(128); // 128 reserved bytes
		// ts_type_info_block
		wi.writeShort(30);// length=30
		wi.writeByte(0x80);// no clue what that is
		wi.writeAscii("HDMV");// always seems to be there
		wi.writePadding(25);// up to 32 bytes total for ts_type_info_block with length
		if (m.isAtcDelta()) {
			wi.writeByte(0); // reserved
			wi.writeByte(deltas.size());
			for (int i = 0; i < deltas.size(); i++) {
				AtcDelta delta = deltas.get(i);
				if (delta == null) {
					throw new IllegalArgumentException("CLPI ATC delta record " + i + " is null");
				}
				wi.writeInt(unsignedSequenceValue(delta.getDelta(), 0xFFFF_FFFFL, "ATC delta " + i));
				writeDeltaAscii(wi, delta.getFileId(), 5, "file ID", i);
				writeDeltaAscii(wi, delta.getFileCode(), 4, "file code", i);
				wi.writeByte(0); // reserved
			}
		}

		return wi.toSizePrefixedByteArray();
	}

	private void writeDeltaAscii(ByteArrayBinaryWriter w, String value, int length, String field, int index)
			throws IOException {
		if (value == null || value.length() != length || value.chars().anyMatch(c -> c > 0x7F)) {
			throw new IllegalArgumentException(
					"CLPI ATC delta " + index + " " + field + " must be exactly " + length + " ASCII characters");
		}
		w.writeAscii(value);
	}

	private byte[] buildSequenceInfoSection(ClipInfo m) throws IOException {
		ByteArrayBinaryWriter w = new ByteArrayBinaryWriter();

		ByteArrayBinaryWriter wi = new ByteArrayBinaryWriter();
		wi.writePadding(1); // reserved
		List<AtcSequence> sequences = m.getAtcSequences();
		if (sequences == null) {
			StcSequence stc = new StcSequence();
			stc.setPcrPid(0x1001);
			stc.setPresentationStartTime45kHz(
					m.getTsRecordingStartPts() != null ? m.getTsRecordingStartPts().getTicks() / 2 : 0);
			stc.setPresentationEndTime45kHz(
					m.getTsRecordingEndPts() != null ? m.getTsRecordingEndPts().getTicks() / 2 : 0);
			AtcSequence atc = new AtcSequence();
			atc.setStcSequences(List.of(stc));
			sequences = List.of(atc);
		}
		wi.writeByte((int) unsignedSequenceValue(sequences.size(), 0xFF, "ATC sequence count"));
		for (int a = 0; a < sequences.size(); a++) {
			AtcSequence atc = sequences.get(a);
			if (atc == null) {
				throw new IllegalArgumentException("CLPI ATC sequence " + a + " is null");
			}
			String context = "ATC sequence " + a;
			wi.writeInt(unsignedSequenceValue(atc.getSpnAtcStart(), 0xFFFF_FFFFL, context + " spnAtcStart"));
			List<StcSequence> stcs = atc.getStcSequences() != null ? atc.getStcSequences() : List.of();
			wi.writeByte((int) unsignedSequenceValue(stcs.size(), 0xFF, context + " STC sequence count"));
			wi.writeByte((int) unsignedSequenceValue(atc.getOffsetStcId(), 0xFF, context + " offsetStcId"));
			for (int s = 0; s < stcs.size(); s++) {
				StcSequence stc = stcs.get(s);
				if (stc == null) {
					throw new IllegalArgumentException("CLPI STC sequence " + a + "." + s + " is null");
				}
				String stcContext = "STC sequence " + a + "." + s;
				wi.writeShort((int) unsignedSequenceValue(stc.getPcrPid(), 0xFFFF, stcContext + " pcrPid"));
				wi.writeInt(unsignedSequenceValue(stc.getSpnStcStart(), 0xFFFF_FFFFL, stcContext + " spnStcStart"));
				wi.writeInt(unsignedSequenceValue(stc.getPresentationStartTime45kHz(), 0xFFFF_FFFFL,
						stcContext + " presentationStartTime45kHz"));
				wi.writeInt(unsignedSequenceValue(stc.getPresentationEndTime45kHz(), 0xFFFF_FFFFL,
						stcContext + " presentationEndTime45kHz"));
			}
		}

		w.writeBytes(wi.toSizePrefixedByteArray());
		w.padToFour();
		return w.toByteArray();
	}

	private long unsignedSequenceValue(long value, long max, String field) {
		if (value < 0 || value > max) {
			throw new IllegalArgumentException("CLPI " + field + " must be between 0 and " + max + ", got " + value);
		}
		return value;
	}

	private byte[] buildProgramInfoSection(ClipInfo m, String version) throws IOException {
		ByteArrayBinaryWriter w = new ByteArrayBinaryWriter();

		ByteArrayBinaryWriter wi = new ByteArrayBinaryWriter();
		wi.writePadding(1); // reserved
		wi.writeByte(1); // num_program = 1

		// For each program:
		wi.writeInt(0); // spn_program_sequence_begin (always 0 = file start ?)
		wi.writeShort(0x0100); // program_map_PID = 256
		List<ClipStream> streams = m.getStreams() != null ? m.getStreams() : List.of();
		wi.writeByte(streams.size());
		wi.writeByte(0); // num_groups (what is that ?)

		for (ClipStream s : streams) {
			wi.writeShort(s.getPid());
			int streamInfoSize = 21;// seen in actual files
			// codingType + payload + 12 '0' + 4 0
			wi.writeByte(streamInfoSize);

			wi.writeByte(s.getCodingType().getCodingTypeByte());
			if (s.getCodingType().isVideo()) {
				int vf = (s.getVideoFormat() != null ? s.getVideoFormat() : 0);
				int fr = (s.getFrameRate() != null ? s.getFrameRate() : 0);
				wi.writeByte((vf << 4) | fr);
				int aspectAndFlags = (s.getAspectRatio() != null ? s.getAspectRatio() : 0) << 4;
				boolean version300 = VERSION_300.equals(version);
				boolean hevc300 = version300 && s.getCodingType() == StreamCodingType.H265_HEVC;
				if (version300 && Boolean.TRUE.equals(s.getOcFlag())) {
					aspectAndFlags |= 0x02;
				}
				if (hevc300 && Boolean.TRUE.equals(s.getCrFlag())) {
					aspectAndFlags |= 0x01;
				}
				wi.writeByte(aspectAndFlags);
				if (hevc300) {
					int dynamicRange = unsignedNibble(s.getDynamicRangeType(), "dynamicRangeType", s.getPid());
					int colorSpace = unsignedNibble(s.getColorSpace(), "colorSpace", s.getPid());
					wi.writeByte((dynamicRange << 4) | colorSpace);
					wi.writeByte(Boolean.TRUE.equals(s.getHdrPlusFlag()) ? 0x80 : 0);
				} else {
					wi.writeShort(0); // reserved
				}
				// pad with '0' and 4 zeroes (seen in actual files, not sure if
				// required or just reserved)
			} else if (s.getCodingType().isAudio()) {
				int ch = (s.getAudioChannelLayout() != null ? s.getAudioChannelLayout() : 0);
				int sr = (s.getSampleRate() != null ? s.getSampleRate() : 0);
				wi.writeByte((ch << 4) | sr);
				String lang = s.getLanguage() != null ? s.getLanguage() : "und";
				wi.writeAscii(String.format("%-3s", lang).substring(0, 3));
			}
			// never seen that in real files
			else if (s.getCodingType() == StreamCodingType.TEXT_SUBTITLE) {
				wi.writeByte(s.getCharacterCode() != null ? s.getCharacterCode() : 0);
				String lang = s.getLanguage() != null ? s.getLanguage() : "und";
				wi.writeAscii(String.format("%-3s", lang).substring(0, 3));
			} else /*
					 * if (s.getCodingType()== StreamCodingType.PRESENTATION_GRAPHICS || s.getCodingType() ==
					 * StreamCodingType.INTERACTIVE_GRAPHICS)
					 */ {
				String lang = s.getLanguage() != null ? s.getLanguage() : "und";
				wi.writeAscii(String.format("%-3s", lang).substring(0, 3));
				wi.writeByte(0);// found in real files, not sure what it is (null
								// terminator ?)
			}
			wi.writePadding(streamInfoSize - 9, '0');
			wi.writePadding(4);
		}

		w.writeBytes(wi.toSizePrefixedByteArray());
		w.padToFour();
		return w.toByteArray();
	}

	private int unsignedNibble(Integer value, String field, int pid) {
		if (value == null) {
			return 0;
		}
		if (value < 0 || value > 15) {
			throw new IllegalArgumentException("CLPI 0300 " + field + " for PID 0x" + Integer.toHexString(pid)
					+ " must be between 0 and 15, got " + value);
		}
		return value;
	}

	private byte[] buildCpiSection(ClipInfo m) throws IOException {
		ByteArrayBinaryWriter w = new ByteArrayBinaryWriter();

		if (m.getEpMap() == null || m.getEpMap().getStreams() == null || m.getEpMap().getStreams().isEmpty()) {
			w.writeInt(0); // empty CPI
			return w.toByteArray();
		}

		ByteArrayBinaryWriter wi = new ByteArrayBinaryWriter();

		// 12 reserved bits + 4-bit CPI type = 2 bytes
		wi.writeShort(0x0001); // type = 1 (EP_map)

		// After this 2-byte type field, the EP_map starts. Offsets in stream headers
		// are relative to the start of this EP_map block (i.e., right after the type
		// field).
		// We track the ep_map content separately so we know the offset base.
		List<EpMap.EpMapStream> streams = m.getEpMap().getStreams();

		// reserved + num_stream_pid
		wi.writeByte(0); // reserved
		wi.writeByte(streams.size());

		// Per-stream header size: 2 (pid) + 4 (block1) + 2 (block2) + 4 (addr) = 12 bytes
		int streamHeadersSize = 2 + streams.size() * 12; // +2 for reserved+count above

		// Build per-stream coarse/fine data to calculate offsets
		List<byte[]> streamDataBlocks = new ArrayList<>();
		List<int[]> streamCoarseCounts = new ArrayList<>();
		List<int[]> streamFineCounts = new ArrayList<>();

		for (EpMap.EpMapStream eps : streams) {
			List<EpMap.EpMapEntry> entries = eps.getEntries() != null ? eps.getEntries() : List.of();
			byte[] streamData = buildEpMapStreamData(entries);
			streamDataBlocks.add(streamData);

			int[] counts = computeCoarseFineCounts(entries);
			streamCoarseCounts.add(counts);
			streamFineCounts.add(new int[] { entries.size() });
		}

		// Calculate stream offsets (relative to ep_map start = right after the 2-byte
		// type field)
		int currentStreamOffset = streamHeadersSize;
		for (int i = 0; i < streams.size(); i++) {
			EpMap.EpMapStream eps = streams.get(i);
			List<EpMap.EpMapEntry> entries = eps.getEntries() != null ? eps.getEntries() : List.of();
			int numCoarse = streamCoarseCounts.get(i)[0];
			int numFine = entries.size();

			wi.writeShort(eps.getPid());

			// Pack: 10 reserved + 4 ep_stream_type + 16 num_coarse + 2 high_fine = 32
			// bits
			long block1 = ((long) (eps.getEpType() & 0x0F) << 18) | ((long) (numCoarse & 0xFFFF) << 2)
					| ((numFine >> 16) & 0x3);
			wi.writeInt(block1);
			// 16 low bits of num_fine
			wi.writeShort(numFine & 0xFFFF);
			// ep_map_stream_start_addr (relative to ep_map block start)
			wi.writeInt(currentStreamOffset);

			currentStreamOffset += streamDataBlocks.get(i).length;
		}

		// Write all stream data blocks
		for (byte[] block : streamDataBlocks) {
			wi.writeBytes(block);
		}

		return wi.toSizePrefixedByteArray();
	}

	/**
	 * Builds the binary EP_map data block for one stream (coarse + fine entries). Layout: fine_start_offset (4 bytes) +
	 * coarse entries + fine entries.
	 */
	private byte[] buildEpMapStreamData(List<EpMap.EpMapEntry> entries) throws IOException {
		if (entries.isEmpty()) {
			ByteArrayBinaryWriter w = new ByteArrayBinaryWriter();
			w.writeInt(4); // fine_start = after this field itself
			return w.toByteArray();
		}

		// Decompose into coarse/fine
		List<int[]> coarseList = new ArrayList<>(); // [ref_fine_id, pts_coarse,
													// spn_coarse]
		List<int[]> fineList = new ArrayList<>(); // [block: 1+3+11+17 = 32 bits]

		int prevCoarsePtsKey = -1;
		long prevCoarseSpnKey = -1;

		for (int i = 0; i < entries.size(); i++) {
			EpMap.EpMapEntry e = entries.get(i);
			long pts45 = e.getPtsTicks() / 2; // 90 kHz → 45 kHz
			long spn = e.getSpn();

			int coarsePtsKey = (int) (pts45 >> 18);
			long coarseSpnKey = spn >> 17;

			if (coarsePtsKey != prevCoarsePtsKey || coarseSpnKey != prevCoarseSpnKey) {
				int coarsePts = (int) ((pts45 >> 18) & 0x3FFF);
				int coarseSpn = (int) (spn & 0xFFFFFFFFL);
				coarseList.add(new int[] { i, coarsePts, coarseSpn });
				prevCoarsePtsKey = coarsePtsKey;
				prevCoarseSpnKey = coarseSpnKey;
			}

			// Fine entry
			int ptsEpFine = (int) ((pts45 >> 8) & 0x7FF);
			int spnEpFine = (int) (spn & 0x1FFFF);
			int fineBlock = ((e.isAngleChangePoint() ? 1 : 0) << 31) | ((e.getIEndPositionOffset() & 0x07) << 28)
					| ((ptsEpFine & 0x7FF) << 17) | (spnEpFine & 0x1FFFF);
			fineList.add(new int[] { fineBlock });
		}

		ByteArrayBinaryWriter w = new ByteArrayBinaryWriter();

		// fine_start_offset: 4 bytes for this field + coarse entries (8 bytes each)
		int fineStartOffset = 4 + coarseList.size() * 8;
		w.writeInt(fineStartOffset);

		// Write coarse entries (8 bytes each: 18+14=32 bits + 32 bits)
		for (int[] c : coarseList) {
			long cBlock = ((long) (c[0] & 0x3FFFF) << 14) | (c[1] & 0x3FFF);
			w.writeInt(cBlock);
			w.writeInt(c[2]); // spn_ep (full 32 bits)
		}

		// Write fine entries (4 bytes each)
		for (int[] f : fineList) {
			w.writeInt(f[0] & 0xFFFFFFFFL);
		}

		return w.toByteArray();
	}

	/** Computes the number of coarse entries for a set of EP entries. */
	private int[] computeCoarseFineCounts(List<EpMap.EpMapEntry> entries) {
		if (entries.isEmpty())
			return new int[] { 0 };

		int count = 0;
		int prevCoarsePtsKey = -1;
		long prevCoarseSpnKey = -1;

		for (EpMap.EpMapEntry e : entries) {
			long pts45 = e.getPtsTicks() / 2;
			int coarsePtsKey = (int) (pts45 >> 18);
			long coarseSpnKey = e.getSpn() >> 17;
			if (coarsePtsKey != prevCoarsePtsKey || coarseSpnKey != prevCoarseSpnKey) {
				count++;
				prevCoarsePtsKey = coarsePtsKey;
				prevCoarseSpnKey = coarseSpnKey;
			}
		}
		return new int[] { count };
	}

	private byte[] buildClipMarkSection() throws IOException {
		ByteArrayBinaryWriter w = new ByteArrayBinaryWriter();
		w.writeInt(0);// found in real files
		// or maybe it could be more complicated:
		// w.writeInt(2); // section length = 2
		// w.writeShort(0); // num_clip_mark = 0
		return w.toByteArray();
	}

}
