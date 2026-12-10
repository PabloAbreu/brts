/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-cli/src/main/java/org/brts/cli/low/AudioConvertCli.java' is part of BRTS.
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

package org.brts.cli.low;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Function;

import org.brts.cli.BaseOptions;
import org.brts.cli.FeatureRunner;
import org.brts.common.utils.AudioUtils;
import org.brts.common.utils.AudioUtils.Ac3ConversionMode;
import org.brts.common.utils.AudioUtils.AudioInfo;
import org.kohsuke.args4j.Option;

/** CLI entry point for elementary-audio conversion, without extraction, retiming or muxing. */
public class AudioConvertCli {

	/** Required input, destination and AC-3 profile. */
	public static class ConvertOptions extends BaseOptions {
		/** Probeable audio elementary stream, not headerless PCM. */
		@Option(name = "--input", required = true, metaVar = "FILE", usage = "Input audio elementary-stream file (not headerless PCM)")
		File input;

		/** Destination must not already exist. */
		@Option(name = "--output", required = true, metaVar = "FILE", usage = "Output raw AC-3 elementary stream; existing files are never overwritten")
		File output;

		/** Both profiles use 48 kHz; channel expansion and exact source/profile matches are rejected. */
		@Option(name = "--mode", required = true, metaVar = "MODE", usage = "AC3_640_KBPS_5_1 or AC3_192_KBPS_STEREO (48 kHz); no upmix or already-matching profiles")
		Ac3ConversionMode mode;
	}

	@FunctionalInterface
	interface Conversion {
		void convert(Path input, Path output, Ac3ConversionMode mode) throws IOException;
	}

	@FunctionalInterface
	interface TrueHdConversion {
		void convert(Path input, Path output) throws IOException;
	}

	/** Converts one elementary-audio file using FFmpeg; TrueHD surround uses the dedicated downgrade helper. */
	public static class Convert extends FeatureRunner<ConvertOptions> {
		private final Function<Path, AudioInfo> probe;
		private final Conversion conversion;
		private final TrueHdConversion trueHdConversion;

		public Convert() {
			this(AudioUtils::probeAudioInfo, AudioUtils::convertToAc3, AudioUtils::downgradeTrueHdToAc3);
		}

		Convert(Function<Path, AudioInfo> probe, Conversion conversion, TrueHdConversion trueHdConversion) {
			this.probe = Objects.requireNonNull(probe);
			this.conversion = Objects.requireNonNull(conversion);
			this.trueHdConversion = Objects.requireNonNull(trueHdConversion);
		}

		@Override
		public String getCommandName() {
			return "audio-convert";
		}

		@Override
		public String getDescription() {
			return "Convert elementary audio to 48 kHz AC-3 (640 kbps 5.1 or 192 kbps stereo), without upmixing";
		}

		@Override
		protected void execute(ConvertOptions opts) throws IOException {
			Path input = opts.input.toPath();
			Path output = opts.output.toPath();
			AudioInfo sourceInfo = probe.apply(input);
			try {
				AudioUtils.validateAc3Conversion(sourceInfo, opts.mode);
			} catch (IllegalArgumentException e) {
				throw new IllegalArgumentException("Cannot convert audio '" + input + "': " + e.getMessage(), e);
			}
			if (sourceInfo.streamTypeByte() == 0x83 && opts.mode == Ac3ConversionMode.AC3_640_KBPS_5_1) {
				trueHdConversion.convert(input, output);
			} else {
				conversion.convert(input, output, opts.mode);
			}
			System.out.println("Audio conversion complete → " + output + " (" + opts.mode + ")");
		}
	}
}
