/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/main/java/org/brts/lowlevel/shrink/ShrinkBitrateBudget.java' is part of BRTS.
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
import java.util.Set;

import org.brts.common.utils.BrtsFileConfig;

/** Conservative transport budget; the final writer's byte limit remains authoritative. */
public final class ShrinkBitrateBudget {
	public static final String MINIMUM_BITRATE_PROPERTY = "brts.shrink.video.minimum.bitrate.kbps";
	public static final int DEFAULT_MINIMUM_BITRATE_KBPS = 1000;
	private static final int MAXIMUM_BITRATE_KBPS = 40_000;

	private ShrinkBitrateBudget() {
	}

	public static int minimumBitrateKbps() {
		int minimum = BrtsFileConfig.getInstance().parseIntProperty(MINIMUM_BITRATE_PROPERTY,
				DEFAULT_MINIMUM_BITRATE_KBPS);
		if (minimum < 1 || minimum > MAXIMUM_BITRATE_KBPS) {
			throw new IllegalArgumentException(
					MINIMUM_BITRATE_PROPERTY + " must be between 1 and " + MAXIMUM_BITRATE_KBPS + " kbps: " + minimum);
		}
		return minimum;
	}

	public static int calculate(M2tsShrinkInventory inventory, M2tsShrinkPlan plan, Set<Integer> retainedPids) {
		int rate = availableBitrateKbps(inventory, plan, retainedPids);
		if (rate == 0) {
			throw new IllegalArgumentException("Target cannot accommodate retained streams, overhead and 1 kbps video");
		}
		return rate;
	}

	/** Returns zero when the budget cannot accommodate a positive bitrate. */
	public static int availableBitrateKbps(M2tsShrinkInventory inventory, M2tsShrinkPlan plan,
			Set<Integer> retainedPids) {
		if (inventory.duration90k() <= 0 || plan.targetBytes() <= 0 || plan.safetyReserveBytes() < 0) {
			throw new IllegalArgumentException("Positive duration/target and nonnegative safety reserve are required");
		}
		BigInteger retained = BigInteger.ZERO;
		for (var track : inventory.tracks()) {
			if (track.sourcePacketCount() < 0 || track.codingType() == null) {
				throw new IllegalArgumentException("Invalid packet count/codec for PID " + track.pid());
			}
			if (retainedPids.contains(track.pid()) && !track.codingType().isVideo()) {
				var converted = plan.audioConversionEstimates().get(track.pid());
				if (converted != null) {
					retained = retained.add(BigInteger.valueOf(converted.estimatedTransportBytes()));
				} else {
					retained = retained
							.add(BigInteger.valueOf(track.sourcePacketCount()).multiply(BigInteger.valueOf(192)));
				}
			}
		}
		return availableBitrateKbps(plan.targetBytes(), plan.safetyReserveBytes(), inventory.duration90k(), retained);
	}

	static int availableBitrateKbps(long targetBytes, long safetyReserveBytes, long duration90k, BigInteger retained) {
		if (duration90k <= 0 || targetBytes <= 0 || safetyReserveBytes < 0 || retained.signum() < 0) {
			throw new IllegalArgumentException("Positive duration/target and nonnegative reserves are required");
		}
		BigInteger target = BigInteger.valueOf(targetBytes);
		// In addition to planner safety, reserve 2% of target for fresh PES/PSI/adaptation overhead.
		BigInteger muxReserve = target.add(BigInteger.valueOf(49)).divide(BigInteger.valueOf(50));
		BigInteger available = target.subtract(BigInteger.valueOf(safetyReserveBytes)).subtract(retained)
				.subtract(muxReserve);
		BigInteger rate = available.multiply(BigInteger.valueOf(184)).multiply(BigInteger.valueOf(8 * 90_000L))
				.divide(BigInteger.valueOf(192)).divide(BigInteger.valueOf(duration90k))
				.divide(BigInteger.valueOf(1000));
		return rate.max(BigInteger.ZERO).min(BigInteger.valueOf(MAXIMUM_BITRATE_KBPS)).intValueExact();
	}
}
