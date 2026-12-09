/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/main/java/org/brts/lowlevel/model/clpi/ClipInfo.java' is part of BRTS.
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

package org.brts.lowlevel.model.clpi;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;
import org.brts.common.model.Timestamp;

import java.util.List;

/**
 * Model for a CLPI (Clip Information) file — {@code STREAM/CLIPINF/XXXXX.clpi}.
 * <p>
 * The CLPI file accompanies each M2TS stream and carries:
 * <ul>
 * <li>Clip stream-type and codec metadata</li>
 * <li>PID map for all elementary streams in the clip</li>
 * <li>An Entry Point Map (EP_map) used for random access / chapter seeking</li>
 * <li>Sequence information (start/end PTS, byte offsets)</li>
 * </ul>
 */
@Getter
@Setter
public class ClipInfo {

	public static final int APPLICATION_TYPE_MOVIE = 1;
	public static final int APPLICATION_TYPE_TIME_BASED_SLIDESHOW = 2;
	public static final int APPLICATION_TYPE_BROWSABLE_SLIDESHOW_MAIN = 3;
	public static final int APPLICATION_TYPE_BROWSABLE_SLIDESHOW_SUBPATH = 4;
	public static final int APPLICATION_TYPE_INTERACTIVE_GRAPHICS = 5;
	public static final int APPLICATION_TYPE_TEXT_SUBTITLE = 6;

	/** CLPI version: writes support 0200 (default) and 0300; parsing also accepts 0100. */
	private String version = "0200";

	/**
	 * Base name of the associated M2TS file, without extension (5 digits, e.g. "00001").
	 */
	private String clipName;

	/** Blu-ray clip stream type (always 1 for AV clip in practice). */
	private int clipStreamType = 1;

	/**
	 * Application type (1 = Movie, 2 = Time-based slideshow, 3 = Browsable slideshow main, 4 = Browsable slideshow
	 * subpath, 5 = Interactive graphics, 6 = Text subtitle).
	 */
	private int applicationType = 1;

	/** Whether the ClipInfo section contains an ATC delta table. */
	@JsonProperty("isAtcDelta")
	private boolean isAtcDelta = false;

	/** Ordered ATC delta records; null and an empty list both represent zero records. */
	private List<AtcDelta> atcDeltas;

	/** An ATC delta record, with its unsigned 32-bit delta and fixed-width ASCII identifiers. */
	@Getter
	@Setter
	public static class AtcDelta {
		private long delta;
		private String fileId;
		private String fileCode;
	}

	/** TS recording rate in bytes per second. */
	private long tsRecordingRate;

	/** Total number of 192-byte source packets in the clip. */
	private long numSourcePackets;

	/**
	 * Legacy timing summary in 90 kHz ticks. For parsed clips this is normally the span from the first STC start to the
	 * last STC end; if that span is negative, it is the sum of the unsigned 32-bit STC durations. For discontinuous
	 * clocks, consult {@link #atcSequences} for the individual boundaries.
	 */
	private Timestamp duration;

	/** TS-recording start PTS, or the first parsed STC start (90 kHz). */
	private Timestamp tsRecordingStartPts;

	/** TS-recording end PTS, or the last parsed STC end (90 kHz). */
	private Timestamp tsRecordingEndPts;

	/**
	 * ATC sequences in file order. When non-null this is authoritative for writing, including an empty list; when null
	 * the writer synthesizes the legacy single sequence from the recording start/end timestamps.
	 */
	private List<AtcSequence> atcSequences;

	/** One ATC sequence and its ordered STC sequences. */
	@Getter
	@Setter
	public static class AtcSequence {
		/** Unsigned 32-bit source packet number at the start of the ATC sequence. */
		private long spnAtcStart;
		/** Unsigned 8-bit STC ID of the first sequence. */
		private int offsetStcId;
		private List<StcSequence> stcSequences;
	}

	/** One STC sequence; presentation times are unsigned 32-bit values in the 45 kHz clock domain. */
	@Getter
	@Setter
	public static class StcSequence {
		private int pcrPid;
		private long spnStcStart;
		private long presentationStartTime45kHz;
		private long presentationEndTime45kHz;
	}

	/** All program tracks (video, audio, PG, IG). */
	private List<ClipStream> streams;

	/** Entry-point map — used for chapter / seek access. */
	private EpMap epMap;

}
