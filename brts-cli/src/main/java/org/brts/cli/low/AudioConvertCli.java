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
import org.brts.common.model.StreamCodingType;
import org.brts.common.utils.AudioUtils;
import org.brts.common.utils.AudioUtils.Ac3ConversionMode;
import org.brts.common.utils.AudioUtils.AudioInfo;
import org.kohsuke.args4j.Option;

/** CLI entry point for elementary-audio conversion, without extraction, retiming or muxing. */
public class AudioConvertCli {
	/** Supported conversion targets. DTS extracts the core only from DTS-HD HRA or DTS-HD MA sources. */
	public enum ConversionMode {
		AC3_640_KBPS_5_1, AC3_192_KBPS_STEREO, DTS;

		private Ac3ConversionMode ac3Mode() {
			return switch (this) {
			case AC3_640_KBPS_5_1 -> Ac3ConversionMode.AC3_640_KBPS_5_1;
			case AC3_192_KBPS_STEREO -> Ac3ConversionMode.AC3_192_KBPS_STEREO;
			case DTS -> throw new IllegalStateException("DTS is not an AC-3 conversion mode");
			};
		}
	}

	/** Required input, destination and conversion target. */
	public static class ConvertOptions extends BaseOptions {
		/** Probeable audio elementary stream, not headerless PCM. */
		@Option(name = "--input", required = true, metaVar = "FILE", usage = "Input audio elementary-stream file (not headerless PCM)")
		File input;

		/** Destination must not already exist. */
		@Option(name = "--output", required = true, metaVar = "FILE", usage = "Output raw elementary stream; existing files are never overwritten")
		File output;

		/** AC-3 profiles use 48 kHz; DTS extracts a core only from DTS-HD HRA/MA. */
		@Option(name = "--mode", required = true, metaVar = "MODE", usage = "AC3_640_KBPS_5_1, AC3_192_KBPS_STEREO (48 kHz), or DTS (DTS-HD core extraction only)")
		ConversionMode mode;
	}

	@FunctionalInterface
	interface Conversion {
		void convert(Path input, Path output, ConversionMode mode) throws IOException;
	}

	@FunctionalInterface
	interface TrueHdConversion {
		void convert(Path input, Path output) throws IOException;
	}

	@FunctionalInterface
	interface DtsConversion {
		void convert(Path input, Path output) throws IOException;
	}

	/** Converts audio using FFmpeg, with dedicated TrueHD-to-AC-3 and DTS-HD core extraction paths. */
	public static class Convert extends FeatureRunner<ConvertOptions> {
		private final Function<Path, AudioInfo> probe;
		private final Conversion conversion;
		private final TrueHdConversion trueHdConversion;
		private final DtsConversion dtsConversion;

		public Convert() {
			this(AudioUtils::probeAudioInfo,
					(input, output, mode) -> AudioUtils.convertToAc3(input, output, mode.ac3Mode()),
					AudioUtils::downgradeTrueHdToAc3, AudioUtils::reduceToDTSCore);
		}

		Convert(Function<Path, AudioInfo> probe, Conversion conversion, TrueHdConversion trueHdConversion,
				DtsConversion dtsConversion) {
			this.probe = Objects.requireNonNull(probe);
			this.conversion = Objects.requireNonNull(conversion);
			this.trueHdConversion = Objects.requireNonNull(trueHdConversion);
			this.dtsConversion = Objects.requireNonNull(dtsConversion);
		}

		@Override
		public String getCommandName() {
			return "audio-convert";
		}

		@Override
		public String getDescription() {
			return "Convert elementary audio to AC-3 or extract a DTS-HD core";
		}

		@Override
		protected void execute(ConvertOptions opts) throws IOException {
			Path input = opts.input.toPath();
			Path output = opts.output.toPath();
			AudioInfo sourceInfo = probe.apply(input);
			try {
				if (opts.mode == ConversionMode.DTS) {
					AudioUtils.validateDtsCoreExtraction(sourceInfo);
				} else {
					AudioUtils.validateAc3Conversion(sourceInfo, opts.mode.ac3Mode());
				}
			} catch (IllegalArgumentException e) {
				throw new IllegalArgumentException("Cannot convert audio '" + input + "': " + e.getMessage(), e);
			}
			if (opts.mode == ConversionMode.DTS) {
				dtsConversion.convert(input, output);
			} else if (sourceInfo.streamTypeByte() == StreamCodingType.DOLBY_TRUEHD.getCodingTypeByte()
					&& opts.mode == ConversionMode.AC3_640_KBPS_5_1) {
				trueHdConversion.convert(input, output);
			} else {
				conversion.convert(input, output, opts.mode);
			}
			System.out.println("Audio conversion complete → " + output + " (" + opts.mode + ")");
		}
	}
}
