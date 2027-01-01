/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-cli/src/main/java/org/brts/cli/low/M2tsCli.java' is part of BRTS.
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.brts.cli.BaseOptions;
import org.brts.cli.FeatureRunner;
import org.brts.common.m2ts.ExtractionCache;
import org.brts.common.m2ts.LpcmWavExtractor;
import org.brts.common.m2ts.M2tsExtractor;
import org.brts.common.m2ts.M2tsParser;
import org.brts.common.m2ts.SourceFingerprint;
import org.brts.common.m2ts.model.M2tsDescriptor;
import org.brts.common.m2ts.model.M2tsInfo;
import org.brts.common.m2ts.model.M2tsStreamInfo;
import org.brts.common.model.StreamCodingType;
import org.brts.common.utils.BrtsFileConfig;
import org.brts.common.utils.Extensions;
import org.brts.lowlevel.clpi.M2tsClpiRegenBuilder;
import org.brts.lowlevel.clpi.M2tsVideoMetadataProbe;
import org.brts.lowlevel.clpi.M2tsVideoMetadataProbeFactory;
import org.brts.lowlevel.igs.IgsDemuxer;
import org.brts.lowlevel.igs.IgsMuxer;
import org.brts.lowlevel.m2ts.M2tsClipWriterFactory;
import org.brts.lowlevel.m2ts.M2tsDumpFormatter;
import org.brts.lowlevel.m2ts.M2tsDumpTableFormatter;
import org.brts.lowlevel.m2ts.M2tsDumper;
import org.brts.lowlevel.m2ts.M2tsIgsMuxer;
import org.brts.lowlevel.m2ts.PreservingM2tsClipWriter;
import org.brts.lowlevel.model.clpi.ClipInfo;
import org.brts.lowlevel.writer.ClipInfoWriter;
import org.kohsuke.args4j.Option;

/**
 * CLI for M2TS (Blu-ray MPEG-2 Transport Stream) operations.
 */
public class M2tsCli {

	// =========================================================================
	// m2ts-info
	// =========================================================================

	public static class InfoOptions extends BaseOptions {

		@Option(name = "--input", required = true, usage = "Path to the .m2ts file to inspect")
		File input;

		@Option(name = "--output", usage = "Output JSON file path (default: stdout)")
		File output;

	}

	public static class Info extends FeatureRunner<InfoOptions> {

		@Override
		public String getCommandName() {
			return "m2ts-info";
		}

		@Override
		public String getDescription() {
			return "Inspect stream and timing metadata of an M2TS file";
		}

		@Override
		protected void execute(InfoOptions opts) throws Exception {
			M2tsInfo info = new M2tsParser().parse(opts.input.toPath());
			writeJson(opts.output, info);
			if (opts.output != null) {
				System.out.println("M2TS info → " + opts.output);
			}
		}

	}

	// =========================================================================
	// m2ts-probe
	// =========================================================================

	public static class ProbeOptions extends BaseOptions {

		@Option(name = "--input", required = true, usage = "Path to the .m2ts file to probe")
		File input;

		@Option(name = "--output", usage = "Output JSON file path (default: stdout)")
		File output;

	}

	/** Combined transport metadata and bounded decoded video metadata, keyed by transport PID. */
	public record ProbeResult(M2tsInfo info, Map<Integer, M2tsVideoMetadataProbe.Metadata> videoMetadataByPid) {
	}

	public static class Probe extends FeatureRunner<ProbeOptions> {

		@Override
		public String getCommandName() {
			return "m2ts-probe";
		}

		@Override
		public String getDescription() {
			return "Probe M2TS transport and decoded video metadata";
		}

		@Override
		protected void execute(ProbeOptions opts) throws Exception {
			Path inputPath = opts.input.toPath();
			M2tsInfo info = new M2tsParser().parse(inputPath);
			Map<Integer, StreamCodingType> videos = M2tsVideoMetadataProbeFactory.videoStreamsByPid(info);
			Map<Integer, M2tsVideoMetadataProbe.Metadata> videoMetadata = videos.isEmpty() ? Map.of()
					: M2tsVideoMetadataProbeFactory.createDefault(BrtsFileConfig.getInstance()::getProperty)
							.probe(inputPath, videos);
			writeJson(opts.output, new ProbeResult(info, videoMetadata));
			if (opts.output != null) {
				System.out.println("M2TS probe → " + opts.output);
			}
		}

	}

	// =========================================================================
	// m2ts-extract
	// =========================================================================

	public static class ExtractOptions extends BaseOptions {

		@Option(name = "--input", required = true, usage = "Path to the .m2ts source file")
		File input;

		@Option(name = "--output", required = true, usage = "Output directory for elementary stream files")
		File outputDir;

		@Option(name = "--pids", usage = "Comma-separated list of PIDs to extract (default: all)")
		String pids;

		@Option(name = "--igs-demux", usage = "Also demux IGS streams into sub-folders with bitmaps and metadata")
		boolean igsDemux;

		@Option(name = "--preserve-timing", usage = "Preserve source timing in timing.json and extract PGS as timed SUP")
		boolean preserveTiming;

		@Option(name = "--lpcm-wav-pid", usage = "Source LPCM PID (decimal or 0x hex) for a separate lossless WAV; requires --lpcm-wav-output")
		String lpcmWavPid;

		@Option(name = "--lpcm-wav-output", usage = "New WAV/RF64 path for --lpcm-wav-pid; 16/24-bit stereo, 5.1(side), or 7.1 only; does not preserve source timestamps")
		File lpcmWavOutput;

		@Option(name = "--cache-reference", usage = "JSON file holding a pinned extraction cache reference (requires --validate-cache-only and --preserve-timing)")
		Path cacheReference;

		@Option(name = "--validate-cache-only", usage = "Validate the referenced cache and input/output identities without parsing, extracting or writing")
		boolean validateCacheOnly;

		@Option(name = "--source-sha256", usage = "Expected SHA-256 of the source M2TS; checked before extraction writes")
		String sourceSha256;

		@Option(name = "--source-clpi", usage = "Original CLPI to verify before extraction (requires --source-clpi-sha256)")
		File sourceClpi;

		@Option(name = "--source-clpi-sha256", usage = "Expected SHA-256 of --source-clpi")
		String sourceClpiSha256;

	}

	public static class Extract extends FeatureRunner<ExtractOptions> {

		@Override
		public String getCommandName() {
			return "m2ts-extract";
		}

		@Override
		public String getDescription() {
			return "Demux elementary streams from an M2TS file";
		}

		@Override
		protected void execute(ExtractOptions opts) throws Exception {
			Path inputPath = opts.input.toPath();
			Path outputDir = opts.outputDir.toPath();

			if (opts.validateCacheOnly || opts.cacheReference != null) {
				if (!opts.validateCacheOnly || opts.cacheReference == null || !opts.preserveTiming)
					throw new IllegalArgumentException(
							"--cache-reference, --validate-cache-only and --preserve-timing are required together");
				if (opts.pids != null || opts.igsDemux || opts.sourceSha256 != null || opts.sourceClpi != null
						|| opts.sourceClpiSha256 != null || opts.lpcmWavPid != null || opts.lpcmWavOutput != null)
					throw new IllegalArgumentException(
							"Cache validation does not permit extraction or source fingerprint options");
				var reference = loadJson(opts.cacheReference.toFile(), ExtractionCache.Reference.class);
				var cache = ExtractionCache.validate(reference);
				if (!inputPath.toRealPath().equals(Path.of(cache.manifest().source().path()))
						|| !outputDir.toRealPath().equals(cache.directory()))
					throw new IllegalArgumentException(
							"Cache validation --input/--output must match the cached source/directory");
				System.out.println("Extraction cache validated → " + cache.directory());
				return;
			}

			if ((opts.lpcmWavPid == null) != (opts.lpcmWavOutput == null))
				throw new IllegalArgumentException("--lpcm-wav-pid and --lpcm-wav-output must be supplied together");
			Integer wavPid = opts.lpcmWavPid == null ? null : parsePid(opts.lpcmWavPid);
			if (opts.lpcmWavOutput != null
					&& Files.exists(opts.lpcmWavOutput.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
				throw new java.nio.file.FileAlreadyExistsException(opts.lpcmWavOutput.toString());
			if ((opts.sourceClpi == null) != (opts.sourceClpiSha256 == null))
				throw new IllegalArgumentException("--source-clpi and --source-clpi-sha256 must be supplied together");
			if (opts.sourceSha256 != null)
				SourceFingerprint.verify(inputPath, opts.sourceSha256);
			if (opts.sourceClpi != null)
				SourceFingerprint.verify(opts.sourceClpi.toPath(), opts.sourceClpiSha256);

			M2tsParser parser = new M2tsParser();
			M2tsInfo info = parser.parse(inputPath);

			Set<Integer> pidFilter = null;
			if (opts.pids != null && !opts.pids.isBlank()) {
				pidFilter = Arrays.stream(opts.pids.split(",")).map(String::trim)
						.map(s -> s.startsWith("0x") || s.startsWith("0X") ? Integer.parseInt(s.substring(2), 16)
								: Integer.parseInt(s))
						.collect(Collectors.toCollection(HashSet::new));
			}

			if (wavPid != null) {
				if (pidFilter != null && !pidFilter.isEmpty() && !pidFilter.contains(wavPid))
					throw new IllegalArgumentException("--lpcm-wav-pid must be included in --pids");
				if (info.getStreams() == null || info
						.getStreams().stream().filter(s -> s.getPid() == wavPid
								&& s.getCodingType() == StreamCodingType.LPCM && s.getStreamTypeByte() == 0x80)
						.count() != 1)
					throw new IllegalArgumentException("--lpcm-wav-pid must select one LPCM PMT stream: " + wavPid);
				Path wav = resolveExistingAncestors(opts.lpcmWavOutput.toPath());
				Path dir = resolveExistingAncestors(outputDir);
				if (dir.startsWith(wav) || overlaps(wav, dir.resolve("timing.json")))
					throw new IllegalArgumentException("--lpcm-wav-output must be separate from extraction artifacts");
				Path source = inputPath.toRealPath();
				Path clpi = opts.sourceClpi == null ? null : opts.sourceClpi.toPath().toRealPath();
				for (M2tsStreamInfo stream : info.getStreams()) {
					Path artifact = dir.resolve(
							String.format("pid_%04x.%s", stream.getPid(), Extensions.extensionForStream(stream)));
					if (overlaps(wav, artifact)
							|| opts.igsDemux && stream.getCodingType() == StreamCodingType.INTERACTIVE_GRAPHICS
									&& overlaps(wav, dir.resolve(String.format("pid_%04x_igs", stream.getPid()))))
						throw new IllegalArgumentException(
								"--lpcm-wav-output must be separate from extraction artifacts");
					if (pidFilter == null || pidFilter.isEmpty() || pidFilter.contains(stream.getPid())) {
						Path resolved = resolveExistingAncestors(artifact);
						if (sameFile(resolved, source) || sameFile(resolved, clpi))
							throw new IllegalArgumentException(
									"Extraction artifact would overwrite a source file: " + artifact);
					}
				}
				if (opts.preserveTiming) {
					Path timing = resolveExistingAncestors(dir.resolve("timing.json"));
					if (sameFile(timing, source) || sameFile(timing, clpi))
						throw new IllegalArgumentException("Timing artifact would overwrite a source file: " + timing);
				}
			}
			new M2tsExtractor().extract(inputPath, info, outputDir, pidFilter, opts.preserveTiming, opts.sourceSha256);
			if (wavPid != null) {
				new LpcmWavExtractor().extract(inputPath, wavPid, opts.lpcmWavOutput.toPath(), opts.sourceSha256);
				System.out.println("LPCM WAV → " + opts.lpcmWavOutput);
			}
			System.out.println("Extraction complete → " + outputDir);

			// Optionally demux IGS streams
			if (opts.igsDemux && info.getStreams() != null) {
				IgsDemuxer igsDemuxer = new IgsDemuxer();
				for (M2tsStreamInfo stream : info.getStreams()) {
					if (stream.getCodingType() == StreamCodingType.INTERACTIVE_GRAPHICS) {
						String igsFileName = String.format("pid_%04x.igs", stream.getPid());
						Path igsFile = outputDir.resolve(igsFileName);
						if (igsFile.toFile().exists()) {
							Path igsOutDir = outputDir.resolve(String.format("pid_%04x_igs", stream.getPid()));
							igsDemuxer.demux(igsFile, igsOutDir);
							System.out.println("IGS demuxed → " + igsOutDir);
						}
					}
				}
			}
		}

		private static int parsePid(String value) {
			try {
				String text = value.trim();
				int pid = text.startsWith("0x") || text.startsWith("0X") ? Integer.parseInt(text.substring(2), 16)
						: Integer.parseInt(text);
				if (pid <= 0 || pid > 0x1ffe)
					throw new NumberFormatException();
				return pid;
			} catch (NumberFormatException e) {
				throw new IllegalArgumentException("Invalid --lpcm-wav-pid: " + value, e);
			}
		}

		private static Path resolveExistingAncestors(Path path) throws IOException {
			Path absolute = path.toAbsolutePath().normalize();
			Path ancestor = absolute;
			while (!Files.exists(ancestor, java.nio.file.LinkOption.NOFOLLOW_LINKS))
				ancestor = ancestor.getParent();
			return ancestor.toRealPath().resolve(ancestor.relativize(absolute));
		}

		private static boolean overlaps(Path first, Path second) {
			return first.startsWith(second) || second.startsWith(first);
		}

		private static boolean sameFile(Path artifact, Path source) throws IOException {
			return source != null
					&& (artifact.equals(source) || Files.exists(artifact) && Files.isSameFile(artifact, source));
		}

	}

	// =========================================================================
	// igs-demux
	// =========================================================================

	public static class IgsDemuxOptions extends BaseOptions {

		@Option(name = "--input", required = true, usage = "Path to a raw .igs elementary stream file")
		File input;

		@Option(name = "--output", required = true, usage = "Output directory for demuxed IGS resources")
		File outputDir;

	}

	public static class IgsDemux extends FeatureRunner<IgsDemuxOptions> {

		@Override
		public String getCommandName() {
			return "igs-demux";
		}

		@Override
		public String getDescription() {
			return "Demux a raw IGS elementary stream into resources";
		}

		@Override
		protected void execute(IgsDemuxOptions opts) throws Exception {
			new IgsDemuxer().demux(opts.input.toPath(), opts.outputDir.toPath());
			System.out.println("IGS demux complete → " + opts.outputDir);
		}

	}

	// =========================================================================
	// igs-mux
	// =========================================================================

	public static class IgsMuxOptions extends BaseOptions {

		@Option(name = "--input", required = true, usage = "Path to a demuxed IGS directory (with igs_manifest.json)")
		File inputDir;

		@Option(name = "--output", required = true, usage = "Output .igs file path")
		File output;

	}

	public static class IgsMux extends FeatureRunner<IgsMuxOptions> {

		@Override
		public String getCommandName() {
			return "igs-mux";
		}

		@Override
		public String getDescription() {
			return "Mux demuxed IGS resources back into an IGS stream";
		}

		@Override
		protected void execute(IgsMuxOptions opts) throws Exception {
			new IgsMuxer().mux(opts.inputDir.toPath(), opts.output.toPath());
			System.out.println("IGS mux complete → " + opts.output);
		}

	}

	// =========================================================================
	// m2ts-create
	// =========================================================================

	public static class CreateOptions extends BaseOptions {

		@Option(name = "--descriptor", required = true, usage = "Path to the .m2ts-descriptor.json file describing the mux")
		File descriptor;

		@Option(name = "--output", required = true, usage = "Output directory for the .m2ts file (e.g. BDMV/STREAM/)")
		File outputDir;

		@Option(name = "--clpi", usage = "Output directory for the matching .clpi file (e.g. BDMV/CLIPINF/); "
				+ "if omitted the CLPI is written next to the M2TS")
		File clpiDir;

	}

	public static class Create extends FeatureRunner<CreateOptions> {

		@Override
		public String getCommandName() {
			return "m2ts-create";
		}

		@Override
		public String getDescription() {
			return "Mux elementary streams into a new M2TS file with matching CLPI";
		}

		@Override
		protected void execute(CreateOptions opts) throws Exception {
			M2tsDescriptor descriptor = loadJson(opts.descriptor, M2tsDescriptor.class);

			String outputName = descriptor.getOutputName();
			if (outputName == null || outputName.isBlank()) {
				throw new IllegalArgumentException("'outputName' is required in the descriptor");
			}

			Path outputDir = opts.outputDir.toPath();
			Path m2tsPath = outputDir.resolve(outputName + ".m2ts");

			Path clpiDir = opts.clpiDir != null ? opts.clpiDir.toPath() : outputDir;
			Path clpiPath = clpiDir.resolve(outputName + ".clpi");

			// --- Write M2TS and matching CLPI ---
			boolean preservation = descriptor.getSourceM2ts() != null || descriptor.getSourceClpi() != null
					|| descriptor.getTimingManifest() != null || descriptor.getMaximumOutputBytes() != null
					|| descriptor.getExtractionCacheReference() != null;
			if (preservation) {
				new PreservingM2tsClipWriter().write(descriptor, m2tsPath, clpiPath);
			} else {
				M2tsClipWriterFactory.createWriter().write(descriptor, m2tsPath, clpiPath);
			}
			System.out.println("M2TS written → " + m2tsPath);
			System.out.println("CLPI written → " + clpiPath);
		}

	}

	// =========================================================================
	// m2ts-igs-mux
	// =========================================================================

	public static class M2tsIgsMuxOptions extends BaseOptions {

		@Option(name = "--descriptor", required = true, usage = "Path to the .m2ts-descriptor.json file describing the mux")
		File descriptor;

		@Option(name = "--output", required = true, usage = "Output directory for the .m2ts file (e.g. BDMV/STREAM/)")
		File outputDir;

		@Option(name = "--clpi", usage = "Output directory for the matching .clpi file (e.g. BDMV/CLIPINF/); "
				+ "if omitted the CLPI is written next to the M2TS")
		File clpiDir;

	}

	public static class M2tsIgsMux extends FeatureRunner<M2tsIgsMuxOptions> {

		@Override
		public String getCommandName() {
			return "m2ts-igs-mux";
		}

		@Override
		public String getDescription() {
			return "Mux an IGS stream into a new M2TS file with matching CLPI";
		}

		@Override
		protected void execute(M2tsIgsMuxOptions opts) throws Exception {
			M2tsDescriptor descriptor = loadJson(opts.descriptor, M2tsDescriptor.class);

			String outputName = descriptor.getOutputName();
			if (outputName == null || outputName.isBlank()) {
				throw new IllegalArgumentException("'outputName' is required in the descriptor");
			}

			Path outputDir = opts.outputDir.toPath();
			Path m2tsPath = outputDir.resolve(outputName + ".m2ts");

			Path clpiDir = opts.clpiDir != null ? opts.clpiDir.toPath() : outputDir;
			Path clpiPath = clpiDir.resolve(outputName + ".clpi");

			M2tsIgsMuxer m2tsigsMuxer = new M2tsIgsMuxer();
			m2tsigsMuxer.mux(Path.of(descriptor.getStreams().get(0).getFile()), m2tsPath);

			ClipInfo clipInfo = new M2tsClpiRegenBuilder().build(m2tsPath, outputName);

			new ClipInfoWriter().write(clipInfo, clpiPath);

			System.out.println("CLPI written → " + clpiPath);
		}

	}

	// =========================================================================
	// m2ts-dump
	// =========================================================================

	public static class DumpOptions extends BaseOptions {

		@Option(name = "--input", required = true, usage = "Path to the .m2ts file to dump")
		File input;

		@Option(name = "--start", usage = "First packet number to dump (0-based, default: 0)")
		long start = 0;

		@Option(name = "--stop", usage = "Last packet number to dump (inclusive, default: last packet)")
		long stop = -1;

		@Option(name = "--keep-tables", usage = "Include PAT/PMT/PCR PIDs in the dump")
		boolean keepTables = false;

		@Option(name = "--ansi-colors", usage = "Enable ANSI colors in the output")
		boolean ansiColors = false;

		@Option(name = "--format", usage = "Output format: table (default)")
		String format = "table";

	}

	public static class Dump extends FeatureRunner<DumpOptions> {

		@Override
		public String getCommandName() {
			return "m2ts-dump";
		}

		@Override
		public String getDescription() {
			return "Dump M2TS packet information for debugging";
		}

		@Override
		protected void execute(DumpOptions opts) throws Exception {
			Path inputPath = opts.input.toPath();
			long fileSize = Files.size(inputPath);
			long totalPackets = fileSize / M2tsParser.SOURCE_PACKET_SIZE;

			long start = opts.start;
			long stop = opts.stop >= 0 ? opts.stop : totalPackets - 1;

			if (start < 0 || start >= totalPackets) {
				System.err.println("Start packet " + start + " out of range (0.." + (totalPackets - 1) + ")");
				System.exit(1);
			}
			if (stop >= totalPackets) {
				stop = totalPackets - 1;
			}
			if (stop < start) {
				System.err.println("Stop packet (" + stop + ") must be >= start packet (" + start + ")");
				System.exit(1);
			}

			M2tsInfo info = new M2tsParser().parse(inputPath);

			System.out.printf("Dumping packets %d..%d of %s (%d total packets)%n", start, stop, inputPath.getFileName(),
					totalPackets);

			M2tsDumpFormatter formatter = createFormatter(opts, info);
			new M2tsDumper(info, formatter).dump(inputPath, start, stop, opts.keepTables);
		}

		private M2tsDumpFormatter createFormatter(DumpOptions opts, M2tsInfo info) {
			switch (opts.format) {
			case "table":
				return new M2tsDumpTableFormatter(info, opts.ansiColors);
			default:
				throw new IllegalArgumentException("Unknown dump format: '" + opts.format + "'. Supported: table");
			}
		}

	}

}
