/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-cli/src/main/java/org/brts/cli/low/M2tsShrinkCli.java' is part of BRTS.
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
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import org.brts.cli.BaseOptions;
import org.brts.cli.FeatureRunner;
import org.brts.cli.JsonInputOption;
import org.brts.common.json.JsonMapperFactory;
import org.brts.common.m2ts.ExtractionCache;
import org.brts.common.m2ts.M2tsParser;
import org.brts.common.m2ts.TargetRootWorkspace;
import org.brts.common.utils.BrtsFileConfig;
import org.brts.common.validation.ExistingDirectory;
import org.brts.lowlevel.shrink.BatchWholeM2tsConverter;
import org.brts.lowlevel.shrink.M2tsShrinkCache;
import org.brts.lowlevel.shrink.M2tsShrinkConfig;
import org.brts.lowlevel.shrink.M2tsShrinkInputResolver;
import org.brts.lowlevel.shrink.M2tsShrinkInventory;
import org.brts.lowlevel.shrink.M2tsShrinkPlan;
import org.brts.lowlevel.shrink.M2tsShrinkPlanner;
import org.brts.lowlevel.shrink.WholeM2tsConverter.BatchExecutor;
import org.brts.lowlevel.shrink.WholeM2tsConverter.M2tsConversionRequest;
import org.brts.lowlevel.utils.video.VideoConversionParams.Engine;
import org.kohsuke.args4j.Option;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** Analyze shrink decisions and execute video-required conversion through a resumable batch. */
public class M2tsShrinkCli {
	@FunctionalInterface
	public interface CacheResolver {
		M2tsShrinkCache.Prepared prepare(Path root, String clip, M2tsShrinkConfig config, Path output, Path workDir)
				throws IOException;
	}

	public static class Options extends BaseOptions {

		@ExistingDirectory
		@Option(name = "--disc-root", required = true, usage = "Blu-ray disc root containing BDMV")
		Path discRoot;

		@NotNull(message = "--clip-id must contain exactly five digits")
		@Pattern(regexp = "[0-9]{5}", message = "--clip-id must contain exactly five digits")
		@Option(name = "--clip-id", required = true, usage = "Five-digit clip identifier, e.g. 00001")
		String clipId;

		@JsonInputOption(name = "--config", usage = "m2ts-shrink JSON filtering config")
		M2tsShrinkConfig config;

		@Positive(message = "--target-bytes must be positive")
		@Option(name = "--target-bytes", required = true, usage = "Maximum desired output M2TS size in bytes")
		long targetBytes;

		@Option(name = "--engine", usage = "Whole-M2TS conversion engine (FFMPEG, NVENCC, VCEENCC, QSVENCC)")
		Engine engine;

		@Option(name = "--report", usage = "Write the plan JSON to this path (default: print to stdout)")
		File report;

		@Option(name = "--output", required = true, usage = "Separate destination disc root for persistent cache and output (always required)")
		Path output;

		@Option(name = "--defer", usage = "Prepare extraction cache and batch/descriptors now; defer encoding and muxing")
		boolean defer;

		@Option(name = "--work-dir", usage = "Job workspace inside OUTPUT (default: OUTPUT/.brts-shrink/CLIP-ID/jobs/<key>); retained for resume")
		Path workDir;

		@Option(name = "--compute-sha256", usage = "Compute SHA-256 for verification")
		boolean computeSha256;
	}

	@RequiredArgsConstructor
	@Slf4j
	public static class Shrink extends FeatureRunner<Options> {

		private final CacheResolver resolver;
		private final M2tsShrinkPlanner planner;
		private final BatchExecutor executor;
		private final BatchWholeM2tsConverter.MetadataReader metadataReader;

		public Shrink() {
			this(new M2tsShrinkInputResolver(), new M2tsShrinkPlanner());
		}

		public Shrink(M2tsShrinkInputResolver resolver, M2tsShrinkPlanner planner) {
			this(resolver, planner, descriptor -> {
				try {
					new BatchRunCli.Run().runDescriptor(descriptor, false);
				} catch (IOException e) {
					throw e;
				} catch (Exception e) {
					throw new IOException("Shrink batch failed: " + descriptor, e);
				}
			});
		}

		public Shrink(M2tsShrinkInputResolver resolver, M2tsShrinkPlanner planner, BatchExecutor executor) {
			this(new M2tsShrinkCache(resolver)::prepare, planner, executor);
		}

		public Shrink(CacheResolver resolver, M2tsShrinkPlanner planner, BatchExecutor executor) {
			this(resolver, planner, executor, new M2tsParser()::parse);
		}

		@Override
		public String getCommandName() {
			return "m2ts-shrink";
		}

		@Override
		public String getDescription() {
			return "Cache selected streams, downconvert configured audio and shrink video when needed; --defer postpones conversion/muxing";
		}

		@Override
		protected void execute(Options opts) throws Exception {
			if (opts.output == null) {
				throw new IllegalArgumentException(
						"--output is required for all shrink planning, including non-video decisions");
			}
			TargetRootWorkspace.prepare(opts.discRoot, opts.output, opts.workDir);
			M2tsShrinkConfig config = opts.config != null ? opts.config : new M2tsShrinkConfig();

			if (opts.engine == null) {
				opts.engine = Engine
						.parse(BrtsFileConfig.getInstance().propertyOrDefault("brts.video.converter.engine", "ffmpeg"));
			}
			var cache = resolver.prepare(opts.discRoot, opts.clipId, config, opts.output, opts.workDir);
			var inventory = cache.inventory();
			log.debug("Resolved inventory for clip ID {}: {}", opts.clipId, inventory);
			M2tsShrinkPlan plan = planner.plan(inventory, opts.clipId, config, opts.targetBytes, opts.engine);
			log.debug("Planned shrink for clip ID {}: {}", opts.clipId, plan);
			String json = JsonMapperFactory.get().writerWithDefaultPrettyPrinter().writeValueAsString(plan);
			if (opts.report == null) {
				System.out.println(json);
			} else {
				Path reportPath = opts.report.toPath().toAbsolutePath().normalize();
				if (plan.decision() == M2tsShrinkPlan.Decision.VIDEO_BITRATE_BELOW_MINIMUM) {
					protectPairFromReport(opts, inventory, reportPath);
				}
				Path parent = reportPath.getParent();
				if (parent != null) {
					Files.createDirectories(parent);
				}
				Files.writeString(reportPath, json);
				System.out.println("M2TS shrink plan → " + reportPath);
			}
			if (plan.decision() == M2tsShrinkPlan.Decision.VIDEO_BITRATE_BELOW_MINIMUM) {
				copyOriginalPair(opts, inventory, cache.cache().reference(), Files::createLink);
				System.err.println("Skipped shrink: " + plan.warnings().getLast()
						+ "; original M2TS/CLPI copied with all streams unchanged; no batch created"
						+ " (extraction cache retained at " + cache.cache().directory() + ")");
				return;
			}
			if (plan.decision() == M2tsShrinkPlan.Decision.AUDIO_PID_REMOVAL_FITS_ESTIMATE) {
				System.err.println("Decision: " + plan.decision()
						+ " (selection-only estimate; extraction cache retained at " + cache.cache().directory() + ")");
				return;
			}
			var converter = new BatchWholeM2tsConverter(opts.engine, executor, metadataReader);
			var request = new M2tsConversionRequest(inventory, plan, config, opts.output, opts.workDir, opts.clipId,
					opts.computeSha256, cache.cache().reference());
			if (opts.defer) {
				var prepared = converter.prepare(request);
				System.err.println("Deferred (extraction cache ready; no encoding or muxing): "
						+ JsonMapperFactory.get().writerWithDefaultPrettyPrinter().writeValueAsString(prepared));
				System.err.println("Run: brts low batch-run --descriptor \"" + prepared.batchDescriptor() + "\"");
			} else {
				var result = converter.convert(request);
				System.err.println("Executed: "
						+ JsonMapperFactory.get().writerWithDefaultPrettyPrinter().writeValueAsString(result));
			}
		}

		@FunctionalInterface
		interface LinkPublisher {
			void publish(Path target, Path staged) throws IOException;
		}

		private static void protectPairFromReport(Options opts, M2tsShrinkInventory inventory, Path report)
				throws IOException {
			Path canonicalReport = TargetRootWorkspace.canonical(report);
			for (Path pairFile : new Path[] { inventory.m2tsPath(), inventory.clpiPath(),
					opts.output.resolve("BDMV/STREAM/" + opts.clipId + ".m2ts"),
					opts.output.resolve("BDMV/CLIPINF/" + opts.clipId + ".clpi") }) {
				if (canonicalReport.equals(TargetRootWorkspace.canonical(pairFile))
						|| Files.exists(report) && Files.exists(pairFile) && Files.isSameFile(report, pairFile)) {
					throw new IOException("Plan report must not overwrite the source or destination M2TS/CLPI pair");
				}
			}
		}

		static void copyOriginalPair(Options opts, M2tsShrinkInventory inventory, ExtractionCache.Reference reference,
				LinkPublisher publisher) throws IOException {
			if (opts.clipId == null || !opts.clipId.matches("[0-9]{5}")) {
				throw new IllegalArgumentException("clipId must contain exactly five digits");
			}
			Path root = TargetRootWorkspace.prepare(opts.discRoot, opts.output, opts.workDir);
			Path sourceRoot = TargetRootWorkspace.canonical(opts.discRoot);
			Path source = inventory.m2tsPath().toRealPath();
			Path sourceClpi = inventory.clpiPath().toRealPath();
			if (!source.getFileName().toString().equals(opts.clipId + ".m2ts")
					|| !sourceClpi.getFileName().toString().equals(opts.clipId + ".clpi")
					|| !source.equals(sourceRoot.resolve("BDMV/STREAM/" + opts.clipId + ".m2ts").toRealPath())
					|| !sourceClpi.equals(sourceRoot.resolve("BDMV/CLIPINF/" + opts.clipId + ".clpi").toRealPath())
					|| !source.startsWith(sourceRoot) || !sourceClpi.startsWith(sourceRoot)) {
				throw new IOException("Clip ID and source root must match the original M2TS/CLPI pair");
			}
			var validated = ExtractionCache.validate(reference);
			if (!validated.manifest().targetRoot().equals(root.toString())
					|| !validated.manifest().source().path().equals(source.toString())
					|| !validated.manifest().clpi().path().equals(sourceClpi.toString())) {
				throw new IOException("Extraction cache does not match the source pair and output root");
			}
			Path output = root.resolve("BDMV/STREAM/" + opts.clipId + ".m2ts");
			Path outputClpi = root.resolve("BDMV/CLIPINF/" + opts.clipId + ".clpi");
			checkDestination(root, output);
			checkDestination(root, outputClpi);
			Path staged = null;
			Path stagedClpi = null;
			boolean published = false;
			boolean publishedClpi = false;
			try {
				staged = Files.createTempFile(output.getParent(), ".brts-skip-", ".m2ts");
				stagedClpi = Files.createTempFile(outputClpi.getParent(), ".brts-skip-", ".clpi");
				TargetRootWorkspace.requireInside(root, staged);
				TargetRootWorkspace.requireInside(root, stagedClpi);
				Files.copy(source, staged, StandardCopyOption.REPLACE_EXISTING);
				Files.copy(sourceClpi, stagedClpi, StandardCopyOption.REPLACE_EXISTING);
				ExtractionCache.validate(reference);
				checkDestination(root, output);
				checkDestination(root, outputClpi);
				publisher.publish(output, staged);
				published = true;
				checkDestination(root, outputClpi);
				publisher.publish(outputClpi, stagedClpi);
				publishedClpi = true;
			} catch (IOException | RuntimeException failure) {
				if (publishedClpi)
					rollback(outputClpi, stagedClpi, failure);
				if (published)
					rollback(output, staged, failure);
				cleanup(staged, failure);
				cleanup(stagedClpi, failure);
				throw failure;
			}
			var cleanupFailure = new IOException("Original pair was copied, but staging cleanup failed");
			cleanup(staged, cleanupFailure);
			cleanup(stagedClpi, cleanupFailure);
			if (cleanupFailure.getSuppressed().length > 0)
				log.warn(cleanupFailure.getMessage(), cleanupFailure);
		}

		private static void checkDestination(Path root, Path target) throws IOException {
			if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException("Destination M2TS/CLPI pair already exists: " + target);
			}
			TargetRootWorkspace.requireInside(root, target);
		}

		private static void rollback(Path target, Path staged, Exception failure) {
			try {
				if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
					if (Files.isSymbolicLink(target) || !Files.isSameFile(target, staged))
						throw new IOException("Refusing to remove unrelated destination: " + target);
					Files.delete(target);
				}
			} catch (IOException e) {
				failure.addSuppressed(e);
			}
		}

		private static void cleanup(Path path, Exception failure) {
			try {
				if (path != null)
					Files.deleteIfExists(path);
			} catch (IOException e) {
				failure.addSuppressed(e);
			}
		}
	}
}
