/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/main/java/org/brts/lowlevel/shrink/M2tsShrinkPlanner.java' is part of BRTS.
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

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.IntSupplier;

import org.brts.common.model.StreamCodingType;
import org.brts.lowlevel.utils.video.VideoConversionParams.Engine;

/** Estimates removal/downconversion savings before allocating any remaining target budget to video. */
public final class M2tsShrinkPlanner {

	public static final int SAFETY_RESERVE_PERCENT = 2;

	private final IntSupplier minimumBitrate;

	public M2tsShrinkPlanner() {
		this(ShrinkBitrateBudget::minimumBitrateKbps);
	}

	M2tsShrinkPlanner(IntSupplier minimumBitrate) {
		this.minimumBitrate = minimumBitrate;
	}

	public M2tsShrinkPlan plan(M2tsShrinkInventory inventory, String clipId, M2tsShrinkConfig config, long targetBytes,
			Engine engine) {
		if (inventory == null || config == null) {
			throw new IllegalArgumentException("Inventory and shrink config are required");
		}
		if (targetBytes <= 0) {
			throw new IllegalArgumentException("targetBytes must be positive");
		}
		config.validate(inventory);
		Set<Integer> audioToKeep = config.getAudioPids() == null ? null : new HashSet<>(config.getAudioPids());
		Set<Integer> subtitlesToKeep = config.getSubtitlePids() == null ? null
				: new HashSet<>(config.getSubtitlePids());
		List<Integer> retainedAudio = new ArrayList<>();
		List<Integer> retainedSubtitles = new ArrayList<>();
		List<Integer> removed = new ArrayList<>();
		Map<Integer, M2tsShrinkPlan.AudioConversionEstimate> conversionEstimates = new LinkedHashMap<>();
		long removedBytes = 0;
		for (M2tsShrinkInventory.Track track : inventory.tracks()) {
			StreamCodingType type = track.codingType();
			if (type != null && type.isAudio()) {
				if (audioToKeep == null || audioToKeep.contains(track.pid())) {
					retainedAudio.add(track.pid());
				} else {
					removed.add(track.pid());
					removedBytes = Math.addExact(removedBytes, track.sourceTransportBytes());
				}
			} else if (type != null && type.isSubtitle()) {
				if (subtitlesToKeep == null || subtitlesToKeep.contains(track.pid())) {
					retainedSubtitles.add(track.pid());
				} else {
					removed.add(track.pid());
					removedBytes = Math.addExact(removedBytes, track.sourceTransportBytes());
				}
			}
		}
		long reserve = targetBytes / 50 + (targetBytes % 50 == 0 ? 0 : 1);
		long muxReserve = reserve;
		long fitCeiling = Math.max(0, targetBytes - reserve - muxReserve);
		long afterRemoval = inventory.sourceBytes() - removedBytes;
		long afterAudio = afterRemoval;
		Map<Integer, M2tsShrinkConfig.AudioDownconversion> conversions = config.getAudioDownconversions() == null
				? Map.of()
				: config.getAudioDownconversions();
		for (var entry : conversions.entrySet()) {
			var track = inventory.track(entry.getKey());
			int bitrate = entry.getValue().getBitrateKbps();
			long estimatedBytes = estimateTransportBytes(bitrate, inventory.duration90k());
			afterAudio = Math.addExact(Math.subtractExact(afterAudio, track.sourceTransportBytes()), estimatedBytes);
			conversionEstimates.put(entry.getKey(),
					new M2tsShrinkPlan.AudioConversionEstimate(bitrate, estimatedBytes));
		}
		M2tsShrinkPlan.Decision decision = afterAudio > fitCeiling ? M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED
				: conversions.isEmpty() ? M2tsShrinkPlan.Decision.AUDIO_PID_REMOVAL_FITS_ESTIMATE
						: M2tsShrinkPlan.Decision.AUDIO_CONVERSION_FITS_ESTIMATE;
		List<String> warnings = new ArrayList<>();
		warnings.add("Audio conversion output budgets are estimates; final M2TS size validation remains authoritative");
		warnings.add(
				"Source packet counts precisely measure input PID bytes, not future remux overhead or encoder output");
		if (conversions.containsValue(M2tsShrinkConfig.AudioDownconversion.DTS))
			warnings.add("DTS core output is budgeted at 1,509 kbps as a conservative upper bound");
		if (conversions.containsValue(M2tsShrinkConfig.AudioDownconversion.TRUEHD_AC3_CORE))
			warnings.add("TrueHD AC-3 core output is budgeted at 640 kbps; actual core attributes can differ");
		var result = new M2tsShrinkPlan("PLANNED",
				new M2tsShrinkPlan.M2tsShrinkInput(inventory.m2tsPath().toString(), inventory.clpiPath().toString(),
						clipId, inventory.duration90k()),
				targetBytes, reserve, inventory.sourceBytes(), removedBytes, afterRemoval, afterAudio, decision,
				retainedAudio, retainedSubtitles, removed, conversions, conversionEstimates, engine, warnings);
		if (decision == M2tsShrinkPlan.Decision.VIDEO_CONVERSION_REQUIRED) {
			int minimum = minimumBitrate.getAsInt();
			if (minimum < 1 || minimum > 40_000) {
				throw new IllegalArgumentException(
						"Minimum video bitrate must be between 1 and 40000 kbps: " + minimum);
			}
			Set<Integer> retained = new HashSet<>(retainedAudio);
			retained.addAll(retainedSubtitles);
			int bitrate = ShrinkBitrateBudget.availableBitrateKbps(inventory, result, retained);
			if (bitrate < minimum) {
				if (!conversions.isEmpty() && ShrinkBitrateBudget.availableBitrateKbps(targetBytes, reserve,
						inventory.duration90k(), BigInteger.ZERO) >= minimum) {
					warnings.add(
							"Estimated video bitrate is below minimum; measure converted audio before enforcing the video minimum");
					return new M2tsShrinkPlan(result.status(), result.input(), targetBytes, reserve,
							inventory.sourceBytes(), removedBytes, afterRemoval, afterAudio, decision, retainedAudio,
							retainedSubtitles, removed, conversions, conversionEstimates, engine, warnings);
				}
				warnings.add("Calculated video bitrate " + bitrate + " kbps is below the configured minimum " + minimum
						+ " kbps; keep the original M2TS/CLPI pair unchanged; the target may not be met");
				return new M2tsShrinkPlan(result.status(), result.input(), targetBytes, reserve,
						inventory.sourceBytes(), removedBytes, afterRemoval, afterAudio,
						M2tsShrinkPlan.Decision.VIDEO_BITRATE_BELOW_MINIMUM, retainedAudio, retainedSubtitles, removed,
						conversions, conversionEstimates, engine, warnings);
			}
		}
		return result;
	}

	private static long estimateTransportBytes(int bitrateKbps, long duration90k) {
		BigInteger numerator = BigInteger.valueOf(bitrateKbps).multiply(BigInteger.valueOf(duration90k))
				.multiply(BigInteger.valueOf(1000L * 192));
		BigInteger denominator = BigInteger.valueOf(90_000L * 8 * 184);
		return numerator.add(denominator).subtract(BigInteger.ONE).divide(denominator).longValueExact();
	}
}
