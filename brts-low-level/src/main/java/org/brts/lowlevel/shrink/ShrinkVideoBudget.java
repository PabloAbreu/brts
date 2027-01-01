/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/main/java/org/brts/lowlevel/shrink/ShrinkVideoBudget.java' is part of BRTS.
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

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import lombok.extern.slf4j.Slf4j;

/** Immutable execution-time budget: converted audio is measured only after its batch steps finish. */
@Slf4j
public record ShrinkVideoBudget(long targetBytes, long safetyReserveBytes, long duration90k,
		long fixedNonvideoTransportBytes, Map<Integer, String> convertedAudioFiles) {
	public ShrinkVideoBudget {
		if (targetBytes <= 0 || safetyReserveBytes < 0 || duration90k <= 0 || fixedNonvideoTransportBytes < 0) {
			throw new IllegalArgumentException("Invalid execution-time video budget");
		}
		convertedAudioFiles = Map.copyOf(convertedAudioFiles);
		if (convertedAudioFiles.isEmpty()) {
			throw new IllegalArgumentException("Execution-time video budget requires converted audio");
		}
		for (var file : convertedAudioFiles.values()) {
			if (!Path.of(file).isAbsolute()) {
				throw new IllegalArgumentException("Converted audio paths must be absolute: " + file);
			}
		}
	}

	public static ShrinkVideoBudget create(M2tsShrinkInventory inventory, M2tsShrinkPlan plan,
			Set<Integer> retainedPids, Map<Integer, String> convertedAudioFiles) {
		long fixed = 0;
		for (var track : inventory.tracks()) {
			if (retainedPids.contains(track.pid()) && !track.codingType().isVideo()
					&& !convertedAudioFiles.containsKey(track.pid())) {
				fixed = Math.addExact(fixed, track.sourceTransportBytes());
			}
		}
		return new ShrinkVideoBudget(plan.targetBytes(), plan.safetyReserveBytes(), inventory.duration90k(), fixed,
				convertedAudioFiles);
	}

	/** Measures converted syncframes; copied tracks use source packets and both safety allowances remain. */
	public int calculate() throws IOException {
		BigInteger retained = BigInteger.valueOf(fixedNonvideoTransportBytes);
		for (var entry : convertedAudioFiles.entrySet()) {
			Path audio = Path.of(entry.getValue());
			if (!Files.isRegularFile(audio, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException("Missing or empty converted audio for PID " + entry.getKey() + ": " + audio);
			}
			long size = Files.size(audio);
			if (size <= 0) {
				throw new IOException("Missing or empty converted audio for PID " + entry.getKey() + ": " + audio);
			}
			ConvertedAudioTransportBudget.Estimate estimate;
			try {
				estimate = ConvertedAudioTransportBudget.measure(audio);
			} catch (IOException e) {
				throw new IOException("Cannot budget converted audio PID " + entry.getKey() + ": " + e.getMessage(), e);
			}
			log.info(
					"Converted audio budget: PID={}, codec={}, frames={}, elementary={} bytes, transport={} bytes, "
							+ "packetization overhead={} bytes, unused payload={} bytes",
					entry.getKey(), estimate.codec(), estimate.frames(), estimate.elementaryBytes(),
					estimate.transportBytes(), estimate.transportBytes() - estimate.elementaryBytes(),
					estimate.unusedPayloadBytes());
			retained = retained.add(BigInteger.valueOf(estimate.transportBytes()));
		}
		int bitrate = ShrinkBitrateBudget.availableBitrateKbps(targetBytes, safetyReserveBytes, duration90k, retained);
		int minimum = ShrinkBitrateBudget.minimumBitrateKbps();
		if (bitrate < minimum) {
			throw new IOException("Measured audio leaves video bitrate " + bitrate + " kbps below minimum " + minimum
					+ " kbps (target=" + targetBytes + " bytes)");
		}
		return bitrate;
	}
}
