/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/main/java/org/brts/lowlevel/shrink/M2tsShrinkConfig.java' is part of BRTS.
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

package org.brts.lowlevel.shrink;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.brts.common.model.StreamCodingType;

import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;

/** Stream selection for {@code m2ts-shrink}; transformations/hints are analysis-only. */
@Data
@NoArgsConstructor
public class M2tsShrinkConfig {
	/** Audio PIDs to retain. Missing/null retains all audio tracks; empty retains none. */
	private List<Integer> audioPids;

	/** PGS/text subtitle PIDs to retain. Missing/null retains all subtitle tracks; empty retains none. */
	private List<Integer> subtitlePids;

	/** Explicit conversion target for each retained audio PID; omitted PIDs are copied unchanged. */
	private Map<Integer, AudioDownconversion> audioDownconversions = new LinkedHashMap<>();

	/**
	 * Audio transformations represented in plans. Core modes preserve the embedded lossy stream; their bitrates are
	 * conservative planning estimates and their channel counts are determined from the extracted output. AC-3 profiles
	 * always encode at the specified bitrate and channel count.
	 */
	@RequiredArgsConstructor
	@Getter
	public enum AudioDownconversion {
		AC3_640_KBPS_5_1(640, 6, 0x81),
		AC3_192_KBPS_STEREO(192, 2, 0x81),
		TRUEHD_AC3_CORE(640, null, 0x81),
		DTS(1509, null, 0x82);

		private final int bitrateKbps;
		private final Integer channels;
		private final int streamTypeByte;
	}

	/** Validates shape and PID-level consistency against streams discovered in the M2TS/CLPI pair. */
	public void validate(M2tsShrinkInventory inventory) {
		List<Integer> selectedAudio = normalized(audioPids, "audioPids");
		List<Integer> selectedSubtitles = normalized(subtitlePids, "subtitlePids");
		if (selectedAudio.stream().anyMatch(selectedSubtitles::contains)) {
			throw new IllegalArgumentException("A PID cannot be listed in both audioPids and subtitlePids");
		}
		for (int pid : selectedAudio) {
			var track = inventory.track(pid);
			if (track == null || track.codingType() == null || !track.codingType().isAudio()) {
				throw new IllegalArgumentException("audioPids contains unknown or non-audio PID " + pid);
			}
		}
		for (int pid : selectedSubtitles) {
			var track = inventory.track(pid);
			if (track == null || track.codingType() == null || !track.codingType().isSubtitle()) {
				throw new IllegalArgumentException("subtitlePids contains unknown or non-subtitle PID " + pid);
			}
		}
		if (audioDownconversions != null) {
			for (var entry : audioDownconversions.entrySet()) {
				int pid = requirePid(entry.getKey(), "audioDownconversions");
				var track = inventory.track(pid);
				if ((audioPids != null && !selectedAudio.contains(pid)) || track == null || track.codingType() == null
						|| !track.codingType().isAudio()) {
					throw new IllegalArgumentException(
							"audioDownconversions PID " + pid + " must be a retained audio PID");
				}
				AudioDownconversion mode = entry.getValue();
				if (mode == null)
					throw new IllegalArgumentException("audioDownconversions PID " + pid + " must have a mode");
				validateDownconversion(track, pid, mode);
			}
		}
	}

	private static void validateDownconversion(M2tsShrinkInventory.Track track, int pid, AudioDownconversion mode) {
		if (mode == AudioDownconversion.TRUEHD_AC3_CORE) {
			if (track.codingType() != StreamCodingType.DOLBY_TRUEHD) {
				throw new IllegalArgumentException("TrueHD AC-3 core extraction requires a TrueHD PID; got " + pid);
			}
			return;
		}
		if (mode == AudioDownconversion.DTS) {
			if (track.codingType() != StreamCodingType.DTS_HD
					&& track.codingType() != StreamCodingType.DTS_HD_MASTER_AUDIO) {
				throw new IllegalArgumentException("DTS core extraction requires a DTS-HD HRA/MA PID; got " + pid);
			}
			return;
		}
		if (track.codingType() == StreamCodingType.LPCM
				&& (mode == AudioDownconversion.AC3_640_KBPS_5_1 || mode == AudioDownconversion.AC3_192_KBPS_STEREO)) {
			throw new IllegalArgumentException("LPCM-to-AC-3 conversion is disabled for PID " + pid
					+ " until encoder sample alignment is verified; remove the PID from audioDownconversions"
					+ " to retain it unchanged, or select audioPids that omit it to drop it");
		}
		// Channel/no-op metadata is validated against the extracted ES by audio-convert's FFmpeg probe.
	}

	private static List<Integer> normalized(List<Integer> pids, String field) {
		if (pids == null) {
			return List.of();
		}
		List<Integer> result = new ArrayList<>();
		for (Integer pid : pids) {
			int validPid = requirePid(pid, field);
			if (result.contains(validPid)) {
				throw new IllegalArgumentException(field + " contains duplicate PID " + validPid);
			}
			result.add(validPid);
		}
		return result;
	}

	private static int requirePid(Integer pid, String field) {
		if (pid == null || pid < 0x20 || pid > 0x1FFE) {
			throw new IllegalArgumentException(field + " PID must be in 0x20..0x1FFE, got " + pid);
		}
		return pid;
	}
}
