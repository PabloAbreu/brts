/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-high-level/src/main/java/org/brts/highlevel/shrink/DiscShrinkOrchestrator.java' is part of BRTS.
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

package org.brts.highlevel.shrink;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.brts.common.json.JsonMapperFactory;
import org.brts.common.m2ts.TargetRootWorkspace;
import org.brts.common.m2ts.model.M2tsDescriptor;
import org.brts.common.m2ts.model.M2tsInfo;
import org.brts.common.m2ts.model.M2tsTimingManifest;
import org.brts.common.model.StreamCodingType;
import org.brts.lowlevel.m2ts.AtcDeltaPreservation;
import org.brts.lowlevel.m2ts.M2tsStreamSupport;
import org.brts.lowlevel.m2ts.PreservingM2tsClipWriter;
import org.brts.lowlevel.model.clpi.ClipInfo;
import org.brts.lowlevel.model.mpls.MoviePlaylist;
import org.brts.lowlevel.model.mpls.PlayItem;
import org.brts.lowlevel.model.mpls.PlayItemStream;
import org.brts.lowlevel.model.mpls.SubPath;
import org.brts.lowlevel.parser.ClipInfoParser;
import org.brts.lowlevel.parser.MoviePlaylistParser;
import org.brts.lowlevel.shrink.BatchWholeM2tsConverter;
import org.brts.lowlevel.shrink.M2tsShrinkCache;
import org.brts.lowlevel.shrink.M2tsShrinkConfig;
import org.brts.lowlevel.shrink.M2tsShrinkConfig.AudioDownconversion;
import org.brts.lowlevel.shrink.M2tsShrinkInputResolver;
import org.brts.lowlevel.shrink.M2tsShrinkInventory;
import org.brts.lowlevel.shrink.M2tsShrinkPlan;
import org.brts.lowlevel.shrink.M2tsShrinkPlanner;
import org.brts.lowlevel.shrink.MplsShrinkFilter;
import org.brts.lowlevel.shrink.MplsShrinkFilter.AudioAttributes;
import org.brts.lowlevel.shrink.WholeM2tsConverter;
import org.brts.lowlevel.utils.video.VideoConversionParams.Engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.SerializationFeature;

import lombok.extern.slf4j.Slf4j;

/** Executes a conservative whole-disc shrink campaign into a separate output root. */
@Slf4j
public final class DiscShrinkOrchestrator {
	private static final int PLAN_SCHEMA_VERSION = 1;
	private static final String WORK_DIRECTORY = ".brts-shrink";
	private static final String PLAN_FILE_NAME = "disc-shrink-plan.json";

	private final WholeM2tsConverter.BatchExecutor batchExecutor;
	private final M2tsShrinkCache.Discovery discovery;
	private final MetadataPublisher publisher;

	public DiscShrinkOrchestrator(WholeM2tsConverter.BatchExecutor batchExecutor) {
		this(batchExecutor, new M2tsShrinkInputResolver()::discover);
	}

	DiscShrinkOrchestrator(WholeM2tsConverter.BatchExecutor batchExecutor, M2tsShrinkCache.Discovery discovery) {
		this(batchExecutor, discovery, DiscShrinkOrchestrator::replaceMetadata);
	}

	DiscShrinkOrchestrator(WholeM2tsConverter.BatchExecutor batchExecutor, M2tsShrinkCache.Discovery discovery,
			MetadataPublisher publisher) {
		this.batchExecutor = Objects.requireNonNull(batchExecutor);
		this.discovery = Objects.requireNonNull(discovery);
		this.publisher = Objects.requireNonNull(publisher);
	}

	public Result shrink(Path input, Path output, DiscShrinkDescriptor descriptor, long targetBytes, Engine engine)
			throws IOException {
		return shrink(input, output, descriptor, targetBytes, engine, false, false);
	}

	public Result shrink(Path input, Path output, DiscShrinkDescriptor descriptor, long targetBytes, Engine engine,
			boolean dryRun, boolean resume) throws IOException {
		if (dryRun && resume) {
			throw new IllegalArgumentException("--dry-run and --resume are incompatible");
		}
		Path source = input.toRealPath();
		Path destination = TargetRootWorkspace.canonical(output);
		if (!Files.isDirectory(source.resolve("BDMV"))) {
			throw new IOException("Input must be a disc root containing BDMV: " + source);
		}
		if (targetBytes <= 0 || engine == null) {
			throw new IllegalArgumentException("targetBytes must be positive and engine is required");
		}
		if (destination.startsWith(source) || source.startsWith(destination)) {
			throw new IOException("Input and output disc roots must be separate");
		}
		if (resume) {
			if (!Files.isDirectory(destination, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException("--resume requires the output directory created by --dry-run: " + destination);
			}
			validateResumeOutput(destination);
		} else if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
			if (!Files.isDirectory(destination)) {
				throw new IOException("Output must be a nonexistent or empty directory: " + destination);
			}
			try (var children = Files.list(destination)) {
				if (children.findAny().isPresent()) {
					throw new IOException("Output must be a nonexistent or empty directory: " + destination);
				}
			}
		} else {
			Files.createDirectories(destination);
		}
		if (!TargetRootWorkspace.canonical(destination).equals(destination)) {
			throw new IOException("Output root changed while preparing disc shrink: " + destination);
		}

		log.info("Starting disc shrink: input={}, output={}, target={} bytes, engine={}", source, destination,
				targetBytes, engine);
		List<String> diagnostics = new ArrayList<>();
		Inventory inventory;
		DiscShrinkPlanner.Plan plan;
		if (resume) {
			PlanSnapshot saved = readPlan(planPath(destination));
			try {
				plan = validatePlan(saved, source, destination, descriptor, targetBytes, engine);
			} catch (IOException e) {
				throw new IOException(e.getMessage() + "; plan: " + planPath(destination)
						+ "; check the resume options or create a new plan with --dry-run in an empty output directory",
						e);
			}
			validateSourceFiles(source, saved.sourceFiles());
			inventory = restoreInventory(saved.inventory(), source);
			diagnostics.addAll(saved.diagnostics());
			log.info("Loaded saved disc shrink plan from {}", planPath(destination));
		} else {
			log.info("Scanning disc clips and playlists for reducible files");
			inventory = inventory(source, diagnostics);
			DiscShrinkPlanner planner = new DiscShrinkPlanner();
			List<DiscShrinkPlanner.Clip> planningClips = inventory.clips();
			while (true) {
				plan = planner.plan(descriptor, inventory.playlists(), planningClips, inventory.fixedBytes(),
						targetBytes);
				Set<String> unsafe = preflightAudio(inventory, plan, diagnostics);
				if (unsafe.isEmpty()) {
					break;
				}
				planningClips = planningClips.stream()
						.map(clip -> unsafe.contains(clip.id()) ? new DiscShrinkPlanner.Clip(clip.id(),
								clip.sourceBytes(), clip.streams(), clip.hasEmbeddedIgs(), false, clip.interlaced())
								: clip)
						.toList();
			}
		}
		Set<String> reducibleIds = plan.clips().values().stream().filter(DiscShrinkPlanner.ClipPlan::reducible)
				.map(DiscShrinkPlanner.ClipPlan::clipId).collect(Collectors.toSet());
		log.info("Disc shrink plan: {} clips, {} reducible, {} kept unchanged; fixed={} bytes, target={} bytes",
				plan.clips().size(), reducibleIds.size(), plan.clips().size() - reducibleIds.size(), plan.fixedBytes(),
				targetBytes);
		for (var clipPlan : plan.clips().values().stream()
				.sorted(Comparator.comparing(DiscShrinkPlanner.ClipPlan::clipId)).toList()) {
			if (clipPlan.reducible()) {
				log.info(
						"Reducible file {}.m2ts: source={} bytes, target={} bytes, retained audio PIDs={}, subtitle PIDs={}",
						clipPlan.clipId(), clipPlan.sourceBytes(), clipPlan.targetBytes(), clipPlan.retainedAudioPids(),
						clipPlan.retainedSubtitlePids());
				if (clipPlan.note() != null) {
					log.info("Clip {}.m2ts estimation: {}", clipPlan.clipId(), clipPlan.note());
				}
			} else {
				log.info("Keeping {}.m2ts unchanged ({} bytes): {}", clipPlan.clipId(), clipPlan.sourceBytes(),
						clipPlan.note());
			}
		}
		if (!resume) {
			plan.clips().values().stream().filter(p -> p.note() != null)
					.sorted(Comparator.comparing(DiscShrinkPlanner.ClipPlan::clipId)).forEach(p -> diagnostics
							.add("Clip " + p.clipId() + ".m2ts (" + p.sourceBytes() + " bytes): " + p.note()));
		}
		validateFeasibility(plan, inventory.clips(), diagnostics);
		if (dryRun) {
			PlanSnapshot snapshot = createSnapshot(source, destination, descriptor, targetBytes, engine, plan,
					inventory, diagnostics);
			writePlan(planPath(destination), snapshot);
			log.info("Dry-run plan written to {}", planPath(destination));
			return new Result(source, destination, targetBytes, 0, false, List.copyOf(diagnostics), true,
					planPath(destination));
		}
		log.info("Copying unchanged files to {}", destination);
		copyTree(source, destination, reducibleIds);
		log.info("Finished copying unchanged files");

		Set<String> changedClips = new HashSet<>();
		List<String> failedClips = new ArrayList<>();
		Map<String, Set<Integer>> keptPids = new HashMap<>();
		Map<String, Map<Integer, AudioAttributes>> audioUpdates = new HashMap<>();
		int clipIndex = 0;
		for (String clipId : reducibleIds.stream().sorted().toList()) {
			DiscShrinkPlanner.ClipPlan clipPlan = plan.clips().get(clipId);
			Path sourceM2ts = source.resolve("BDMV/STREAM/" + clipId + ".m2ts");
			Path sourceClpi = source.resolve("BDMV/CLIPINF/" + clipId + ".clpi");
			Path outputM2ts = destination.resolve("BDMV/STREAM/" + clipId + ".m2ts");
			Path outputClpi = destination.resolve("BDMV/CLIPINF/" + clipId + ".clpi");
			log.info("Processing reducible file [{}/{}]: {} (source={} bytes, target={} bytes)", ++clipIndex,
					reducibleIds.size(), sourceM2ts, clipPlan.sourceBytes(), clipPlan.targetBytes());
			Set<Integer> keep = retainedPids(inventory.metadata().get(clipId).inventory(), clipPlan);
			boolean pidFilter = hasRemovedAudioOrSubtitle(inventory.metadata().get(clipId).inventory(), keep);
			if (!pidFilter && clipPlan.audioDownconversions().isEmpty()
					&& clipPlan.targetBytes() >= clipPlan.sourceBytes()) {
				log.info("Copying {}.m2ts unchanged: already within budget and no streams to remove", clipId);
				copyPair(sourceM2ts, sourceClpi, outputM2ts, outputClpi);
				continue;
			}
			try {
				M2tsShrinkConfig config = new M2tsShrinkConfig();
				config.setAudioPids(clipPlan.retainedAudioPids());
				config.setSubtitlePids(clipPlan.retainedSubtitlePids());
				config.setAudioDownconversions(clipPlan.audioDownconversions());
				log.info("Analyzing and preparing extraction for {}.m2ts", clipId);
				M2tsShrinkInputResolver resolver = new M2tsShrinkInputResolver();
				M2tsShrinkInventory counts = resolver.resolve(source, clipId);
				M2tsShrinkCache.Prepared prepared = new M2tsShrinkCache(resolver).prepare(source, clipId, config,
						destination, null);
				M2tsShrinkPlan clipShrink = new M2tsShrinkPlanner().plan(counts, clipId, config,
						Math.max(1, clipPlan.targetBytes()), engine);
				if (clipShrink.decision() == M2tsShrinkPlan.Decision.VIDEO_BITRATE_BELOW_MINIMUM) {
					copyPair(sourceM2ts, sourceClpi, outputM2ts, outputClpi);
					String diagnostic = "Clip " + clipId + ".m2ts reduction skipped; original M2TS/CLPI pair kept: "
							+ String.join("; ", clipShrink.warnings());
					log.warn("{}", diagnostic);
					diagnostics.add(diagnostic);
					continue;
				}
				if (clipPlan.audioDownconversions().isEmpty()
						&& clipShrink.decision() == M2tsShrinkPlan.Decision.AUDIO_PID_REMOVAL_FITS_ESTIMATE) {
					log.info("Reducing {}.m2ts by removing unselected streams without video conversion", clipId);
					writeFiltered(prepared, counts, clipPlan, outputM2ts, outputClpi);
				} else {
					log.info("Converting {}.m2ts using {} (decision={})", clipId, engine, clipShrink.decision());
					WholeM2tsConverter converter = new BatchWholeM2tsConverter(engine, batchExecutor);
					converter.convert(new WholeM2tsConverter.M2tsConversionRequest(counts, clipShrink, config,
							destination, null, clipId, false, prepared.cache().reference(), clipPlan.sourceBytes()));
				}
				if (!Files.isRegularFile(outputM2ts) || !Files.isRegularFile(outputClpi)) {
					throw new IOException("Conversion did not produce a complete M2TS/CLPI pair");
				}
				long outputBytes = Files.size(outputM2ts);
				if (outputBytes <= 0 || outputBytes > clipPlan.sourceBytes()) {
					throw new IOException("Converted M2TS is empty or larger than source: output=" + outputBytes
							+ " bytes, source=" + clipPlan.sourceBytes() + " bytes");
				}
				Map<Integer, AudioAttributes> actualAudio = actualAudioAttributes(outputClpi,
						clipPlan.audioDownconversions());
				log.info("Finished {}.m2ts: source={} bytes, output={} bytes, saved={} bytes", clipId,
						clipPlan.sourceBytes(), outputBytes, clipPlan.sourceBytes() - outputBytes);
				if (outputBytes > clipPlan.targetBytes()) {
					log.warn(
							"Retaining {}.m2ts above its planned allocation: output={} bytes, target={} bytes; "
									+ "the completed disc determines budget compliance",
							clipId, outputBytes, clipPlan.targetBytes());
					diagnostics
							.add("Clip " + clipId + ".m2ts completed reduction but exceeded its planned budget: output="
									+ outputBytes + " bytes, target=" + clipPlan.targetBytes() + " bytes, excess="
									+ (outputBytes - clipPlan.targetBytes()) + " bytes");
				}
				changedClips.add(clipId);
				keptPids.put(clipId, keep);
				if (!actualAudio.isEmpty()) {
					audioUpdates.put(clipId, actualAudio);
				}
			} catch (Exception e) {
				log.warn(
						"Could not reduce {}.m2ts; restoring original M2TS/CLPI pair. sourceM2ts={}, sourceClpi={}, outputM2ts={}, outputClpi={}, sourceBytes={}, targetBytes={}, engine={}, retainedPids={}, pidFilter={}",
						clipId, sourceM2ts, sourceClpi, outputM2ts, outputClpi, clipPlan.sourceBytes(),
						clipPlan.targetBytes(), engine, keep, pidFilter, e);
				// A failed writer may have published either or both files. Never retain a mixed pair.
				Files.deleteIfExists(outputM2ts);
				Files.deleteIfExists(outputClpi);
				copyPair(sourceM2ts, sourceClpi, outputM2ts, outputClpi);
				failedClips.add(clipId + ".m2ts");
				diagnostics.add("Clip " + clipId + ".m2ts reduction failed; original M2TS/CLPI pair restored: "
						+ failureReason(e) + "; restored=" + clipPlan.sourceBytes() + " bytes, target="
						+ clipPlan.targetBytes() + " bytes, over planned budget="
						+ Math.max(0, clipPlan.sourceBytes() - clipPlan.targetBytes()) + " bytes");
			}
		}

		if (!changedClips.isEmpty()) {
			try {
				publishMetadata(destination, inventory, changedClips, keptPids, audioUpdates);
			} catch (Exception e) {
				log.warn("Metadata update failed; restoring all changed clips and metadata", e);
				restoreChanged(source, destination, inventory, changedClips, e);
				failedClips.addAll(changedClips.stream().sorted().map(id -> id + ".m2ts").toList());
				diagnostics.add(
						"Playlist or backup metadata update failed; all changed M2TS/CLPI pairs and original metadata restored: "
								+ failureReason(e));
				changedClips.clear();
			}
		}
		log.info("Cleaning temporary workspaces and measuring output disc size");
		cleanupWorkspaces(destination);
		long actualBytes = treeBytes(destination);
		Result result = new Result(source, destination, targetBytes, actualBytes, actualBytes <= targetBytes,
				List.copyOf(diagnostics));
		log.info("Disc shrink result: {} clips changed, actual={} bytes, target={} bytes, within limit={}, output={}",
				changedClips.size(), actualBytes, targetBytes, result.withinLimit(), destination);
		if (!result.withinLimit()) {
			throw new IOException("Disc shrink output exceeds --target-bytes: actual=" + actualBytes + ", limit="
					+ targetBytes + ", excess=" + (actualBytes - targetBytes) + " bytes; output retained at "
					+ destination + "; clips changed=" + changedClips.size() + ", failed reductions="
					+ failedClips.size() + (failedClips.isEmpty() ? "" : " (" + String.join(", ", failedClips) + ")")
					+ ", planned fixed=" + plan.fixedBytes() + " bytes" + (diagnostics.isEmpty() ? ""
							: "\nDisc shrink diagnostics:\n - " + String.join("\n - ", diagnostics)));
		}
		return result;
	}

	private static void validateFeasibility(DiscShrinkPlanner.Plan plan, List<DiscShrinkPlanner.Clip> clips,
			List<String> diagnostics) throws IOException {
		long nonemptyReducibleClips = clips.stream()
				.filter(c -> !c.interlaced() && c.sourceBytes() > 0 && plan.clips().get(c.id()).reducible()).count();
		if (plan.fixedBytes() < plan.targetBytes()
				|| (plan.fixedBytes() == plan.targetBytes() && nonemptyReducibleClips == 0)) {
			return;
		}
		throw new IOException("Disc shrink target is unreachable before copying or reduction: planned fixed="
				+ plan.fixedBytes() + " bytes, limit=" + plan.targetBytes() + " bytes"
				+ (plan.fixedBytes() > plan.targetBytes()
						? ", excess=" + (plan.fixedBytes() - plan.targetBytes()) + " bytes"
						: "; no bytes remain for nonempty reducible clips")
				+ "; nonempty reducible clips=" + nonemptyReducibleClips
				+ "; no files were copied or reduced; output directory remains empty"
				+ (diagnostics.isEmpty() ? "" : "\nDisc shrink diagnostics:\n - " + String.join("\n - ", diagnostics)));
	}

	private static Path planPath(Path destination) {
		return destination.resolve(WORK_DIRECTORY).resolve(PLAN_FILE_NAME);
	}

	private static void validateResumeOutput(Path destination) throws IOException {
		Path work = destination.resolve(WORK_DIRECTORY);
		Path plan = planPath(destination);
		if (!Files.isDirectory(work, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(work)
				|| !Files.isRegularFile(plan, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(plan)) {
			throw new IOException("--resume requires a valid dry-run plan in " + work);
		}
		try (var roots = Files.list(destination); var workFiles = Files.list(work)) {
			if (roots.count() != 1 || workFiles.count() != 1) {
				throw new IOException("--resume output must contain only " + WORK_DIRECTORY + "/" + PLAN_FILE_NAME);
			}
		}
	}

	private static PlanSnapshot createSnapshot(Path source, Path destination, DiscShrinkDescriptor descriptor,
			long targetBytes, Engine engine, DiscShrinkPlanner.Plan plan, Inventory inventory, List<String> diagnostics)
			throws IOException {
		Map<String, MetadataSnapshot> metadata = new LinkedHashMap<>();
		for (var entry : inventory.metadata().entrySet()) {
			var value = entry.getValue();
			var clipInventory = value.inventory();
			metadata.put(entry.getKey(), new MetadataSnapshot(clipInventory.sourceBytes(), clipInventory.duration90k(),
					clipInventory.tracks(), value.info(), value.applicationType(), value.atcDelta()));
		}
		Map<String, byte[]> playlists = new LinkedHashMap<>();
		inventory.playlistBytes().forEach((path, bytes) -> playlists.put(path.toString().replace('\\', '/'), bytes));
		InventorySnapshot savedInventory = new InventorySnapshot(inventory.playlists(), inventory.clips(),
				inventory.fixedBytes(), metadata, playlists);
		JsonNode descriptorJson = JsonMapperFactory.get()
				.valueToTree(descriptor == null ? new DiscShrinkDescriptor() : descriptor);
		return new PlanSnapshot(PLAN_SCHEMA_VERSION, source.toString(), destination.toString(), targetBytes, engine,
				descriptorJson, plan, savedInventory, List.copyOf(diagnostics), sourceFiles(source));
	}

	private static void writePlan(Path path, PlanSnapshot snapshot) throws IOException {
		Files.createDirectories(path.getParent());
		Path temporary = Files.createTempFile(path.getParent(), ".disc-shrink-plan-", ".tmp");
		try {
			JsonMapperFactory.get().writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
					.writeValue(temporary.toFile(), snapshot);
			try {
				Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} catch (java.nio.file.AtomicMoveNotSupportedException e) {
				Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	private static PlanSnapshot readPlan(Path path) throws IOException {
		try {
			PlanSnapshot snapshot = JsonMapperFactory.get().readValue(path.toFile(), PlanSnapshot.class);
			if (snapshot == null) {
				throw new IOException("Disc-shrink plan is empty: " + path
						+ "; create a new plan with --dry-run in an empty output directory");
			}
			if (snapshot.schemaVersion() != PLAN_SCHEMA_VERSION) {
				throw new IOException("Unsupported disc-shrink plan schema version " + snapshot.schemaVersion() + " in "
						+ path + "; create a new plan with --dry-run in an empty output directory");
			}
			return snapshot;
		} catch (com.fasterxml.jackson.core.JsonProcessingException e) {
			throw new IOException("Could not read disc-shrink plan " + path + ": " + e.getOriginalMessage()
					+ "; create a new plan with --dry-run in an empty output directory", e);
		}
	}

	private static DiscShrinkPlanner.Plan validatePlan(PlanSnapshot saved, Path source, Path destination,
			DiscShrinkDescriptor descriptor, long targetBytes, Engine engine) throws IOException {
		if (!Objects.equals(saved.inputRoot(), source.toString())) {
			throw new IOException(
					"Saved disc-shrink input root mismatch: saved=" + saved.inputRoot() + ", current=" + source);
		}
		if (!Objects.equals(saved.outputRoot(), destination.toString())) {
			throw new IOException(
					"Saved disc-shrink output root mismatch: saved=" + saved.outputRoot() + ", current=" + destination);
		}
		if (saved.targetBytes() != targetBytes) {
			throw new IOException("Saved disc-shrink target-bytes mismatch: saved=" + saved.targetBytes() + ", current="
					+ targetBytes);
		}
		if (saved.engine() != engine) {
			throw new IOException("Saved disc-shrink engine mismatch: saved=" + saved.engine() + ", current=" + engine);
		}
		JsonNode currentDescriptor = JsonMapperFactory.get()
				.valueToTree(descriptor == null ? new DiscShrinkDescriptor() : descriptor);
		if (saved.descriptor() == null) {
			throw new IOException("Saved disc-shrink plan is missing descriptor");
		}
		if (!saved.descriptor().equals(currentDescriptor)) {
			throw new IOException("Saved disc-shrink plan does not match the supplied descriptor");
		}
		if (saved.plan() == null) {
			throw new IOException("Saved disc-shrink plan is missing plan");
		}
		if (saved.inventory() == null) {
			throw new IOException("Saved disc-shrink plan is missing inventory");
		}
		if (saved.diagnostics() == null) {
			throw new IOException("Saved disc-shrink plan is missing diagnostics");
		}
		if (saved.sourceFiles() == null) {
			throw new IOException("Saved disc-shrink plan is missing sourceFiles");
		}
		if (saved.plan().targetBytes() != targetBytes) {
			throw new IOException("Saved disc-shrink plan.targetBytes mismatch: plan=" + saved.plan().targetBytes()
					+ ", expected=" + targetBytes);
		}
		if (saved.plan().clips() == null || saved.inventory().clips() == null) {
			throw new IOException("Saved disc-shrink plan is missing plan.clips or inventory.clips");
		}
		if (saved.inventory().fixedBytes() < 0) {
			throw new IOException("Saved inventory.fixedBytes must be non-negative: " + saved.inventory().fixedBytes());
		}
		Map<String, DiscShrinkPlanner.Clip> surveyedClips = new LinkedHashMap<>();
		for (var clip : saved.inventory().clips()) {
			if (clip == null || clip.id() == null || !clip.id().matches("[0-9]{5}") || clip.sourceBytes() < 0) {
				throw new IOException("Saved inventory contains a clip with an invalid ID or source size");
			}
			if (surveyedClips.putIfAbsent(clip.id(), clip) != null) {
				throw new IOException("Saved inventory contains duplicate clip " + clip.id());
			}
		}
		if (!saved.plan().clips().keySet().equals(surveyedClips.keySet())) {
			Set<String> missing = new java.util.TreeSet<>(surveyedClips.keySet());
			missing.removeAll(saved.plan().clips().keySet());
			Set<String> extra = new java.util.TreeSet<>(saved.plan().clips().keySet());
			extra.removeAll(surveyedClips.keySet());
			throw new IOException("Saved disc-shrink clip inventory mismatch: missing from plan=" + missing
					+ ", absent from inventory=" + extra);
		}
		long allocated = 0;
		long expectedFixed = saved.inventory().fixedBytes();
		try {
			for (var entry : saved.plan().clips().entrySet()) {
				var clip = entry.getValue();
				if (clip == null || !Objects.equals(entry.getKey(), clip.clipId())) {
					throw new IOException(
							"Saved disc-shrink plan has a missing or mismatched clip entry for " + entry.getKey());
				}
				DiscShrinkPlanner.Clip surveyed = surveyedClips.get(clip.clipId());
				if (surveyed.sourceBytes() != clip.sourceBytes()) {
					throw new IOException("Saved source size mismatch for clip " + clip.clipId() + ": plan="
							+ clip.sourceBytes() + ", inventory=" + surveyed.sourceBytes());
				}
				if (clip.targetBytes() < 0 || clip.targetBytes() > clip.sourceBytes()) {
					throw new IOException("Invalid target for clip " + clip.clipId() + ": target=" + clip.targetBytes()
							+ ", source=" + clip.sourceBytes() + " bytes");
				}
				if (clip.reducible() && (!surveyed.reducible() || surveyed.hasEmbeddedIgs())) {
					throw new IOException("Saved clip " + clip.clipId()
							+ " is marked reducible but the inventory says it is unsupported or has embedded IGS");
				}
				if (clip.reducible() && !surveyed.interlaced()) {
					allocated = Math.addExact(allocated, clip.targetBytes());
				} else {
					expectedFixed = Math.addExact(expectedFixed, clip.sourceBytes());
				}
			}
			if (expectedFixed != saved.plan().fixedBytes()) {
				throw new IOException("Saved disc-shrink fixed bytes mismatch: plan=" + saved.plan().fixedBytes()
						+ ", inventory plus unchanged/interlaced clips=" + expectedFixed + " bytes");
			}
			long total = Math.addExact(saved.plan().fixedBytes(), allocated);
			if (total > targetBytes) {
				throw new IOException("Saved disc-shrink allocations exceed target: fixed=" + saved.plan().fixedBytes()
						+ ", reducible allocations=" + allocated + ", total=" + total + ", target=" + targetBytes
						+ " bytes");
			}
		} catch (ArithmeticException e) {
			throw new IOException("Saved disc-shrink byte allocations overflow the supported range", e);
		}
		DiscShrinkPlanner.Plan normalized = new DiscShrinkPlanner.Plan(saved.plan().targetBytes(),
				saved.plan().fixedBytes(), allocated, saved.plan().clips());
		validateFeasibility(normalized, saved.inventory().clips(), new ArrayList<>(saved.diagnostics()));
		return normalized;
	}

	private static Inventory restoreInventory(InventorySnapshot saved, Path source) throws IOException {
		if (saved.playlists() == null || saved.clips() == null || saved.metadata() == null
				|| saved.playlistBytes() == null || saved.fixedBytes() < 0) {
			throw new IOException("Saved disc-shrink inventory is incomplete");
		}
		Map<String, M2tsShrinkInputResolver.Metadata> metadata = new LinkedHashMap<>();
		for (var entry : saved.metadata().entrySet()) {
			String id = entry.getKey();
			if (!id.matches("[0-9]{5}") || entry.getValue() == null || entry.getValue().tracks() == null
					|| entry.getValue().info() == null) {
				throw new IOException("Invalid saved metadata for clip " + id);
			}
			MetadataSnapshot value = entry.getValue();
			Path m2ts = source.resolve("BDMV/STREAM/" + id + ".m2ts");
			Path clpi = source.resolve("BDMV/CLIPINF/" + id + ".clpi");
			M2tsShrinkInventory clipInventory = new M2tsShrinkInventory(m2ts, clpi, value.sourceBytes(),
					value.duration90k(), value.tracks());
			metadata.put(id, new M2tsShrinkInputResolver.Metadata(clipInventory, value.info(), value.applicationType(),
					value.atcDelta()));
		}
		Map<Path, byte[]> playlistBytes = new LinkedHashMap<>();
		for (var entry : saved.playlistBytes().entrySet()) {
			Path relative = Path.of(entry.getKey()).normalize();
			if (relative.isAbsolute() || relative.startsWith("..") || entry.getValue() == null) {
				throw new IOException("Invalid saved playlist path " + entry.getKey());
			}
			playlistBytes.put(relative, entry.getValue());
		}
		return new Inventory(saved.playlists(), saved.clips(), saved.fixedBytes(), metadata, playlistBytes);
	}

	private static List<FileIdentity> sourceFiles(Path source) throws IOException {
		List<FileIdentity> identities = new ArrayList<>();
		try (var paths = Files.walk(source)) {
			for (Path path : paths.filter(p -> !p.equals(source)).sorted().toList()) {
				if (Files.isSymbolicLink(path)) {
					throw new IOException("Symbolic links are not supported in disc roots: " + path);
				}
				if (Files.isRegularFile(path)) {
					BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
					identities.add(new FileIdentity(source.relativize(path).toString().replace('\\', '/'),
							attributes.size(), attributes.lastModifiedTime().toString(),
							attributes.fileKey() == null ? null : attributes.fileKey().toString()));
				} else if (!Files.isDirectory(path)) {
					throw new IOException("Unsupported filesystem entry in disc root: " + path);
				}
			}
		}
		return List.copyOf(identities);
	}

	private static void validateSourceFiles(Path source, List<FileIdentity> expected) throws IOException {
		if (expected == null || !sourceFiles(source).equals(expected)) {
			throw new IOException("Source disc files changed since the saved dry-run plan; run --dry-run again");
		}
	}

	private static String failureReason(Throwable failure) {
		List<String> reasons = new ArrayList<>();
		Set<Throwable> seen = new HashSet<>();
		for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
			reasons.add(cause.getClass().getSimpleName()
					+ (cause.getMessage() == null || cause.getMessage().isBlank() ? "" : ": " + cause.getMessage()));
		}
		return String.join(" -> ", reasons);
	}

	private Inventory inventory(Path root, List<String> diagnostics) throws IOException {
		Path streamDir = root.resolve("BDMV/STREAM");
		Path playlistDir = root.resolve("BDMV/PLAYLIST");
		if (!Files.isDirectory(streamDir) || !Files.isDirectory(playlistDir)) {
			throw new IOException("Input BDMV must contain STREAM and PLAYLIST directories");
		}
		Map<String, M2tsShrinkInputResolver.Metadata> metadata = new LinkedHashMap<>();
		Map<String, Long> clipSizes = new LinkedHashMap<>();
		try (var files = Files.list(streamDir)) {
			for (Path file : files.filter(p -> p.getFileName().toString().matches("[0-9]{5}\\.m2ts")).sorted()
					.toList()) {
				String clipId = file.getFileName().toString().substring(0, 5);
				clipSizes.put(clipId, Files.size(file));
				log.info("Inspecting clip {} ({} bytes)", file, clipSizes.get(clipId));
				try {
					metadata.put(clipId, discovery.discover(root, clipId));
				} catch (IOException | RuntimeException e) {
					log.warn("Keeping {} unchanged because discovery failed: {}", file, e.getMessage());
					diagnostics
							.add("Clip " + clipId + " was kept unchanged because discovery failed: " + e.getMessage());
				}
			}
		}
		Map<Path, byte[]> playlistBytes = new LinkedHashMap<>();
		List<DiscShrinkPlanner.Playlist> playlists = new ArrayList<>();
		Set<String> embeddedIgs = new HashSet<>();
		Set<String> subPathIgs = new HashSet<>();
		Set<String> otherSubPathClips = new HashSet<>();
		boolean unreadablePlaylist = false;
		for (Path directory : List.of(playlistDir, root.resolve("BDMV/BACKUP/PLAYLIST"))) {
			if (!Files.isDirectory(directory)) {
				continue;
			}
			try (var files = Files.list(directory)) {
				for (Path file : files.filter(p -> p.getFileName().toString().matches("[0-9]{5}\\.mpls")).sorted()
						.toList()) {
					String id = file.getFileName().toString().substring(0, 5);
					boolean primary = directory.equals(playlistDir);
					log.info("Inspecting playlist {}", file);
					MoviePlaylist playlist;
					try {
						playlistBytes.put(root.relativize(file), Files.readAllBytes(file));
						playlist = new MoviePlaylistParser().parse(file);
					} catch (IOException | RuntimeException e) {
						log.warn("Could not read playlist {}; all clips will be kept unchanged: {}", file,
								e.getMessage());
						// Unknown references/IGS dependencies mean no clip can safely be rewritten.
						unreadablePlaylist = true;
						if (primary) {
							playlists.add(new DiscShrinkPlanner.Playlist(id, List.of()));
						}
						diagnostics.add("Playlist " + id + " could not be read; all clips will be kept unchanged: "
								+ e.getMessage());
						continue;
					}
					playlist.setPlaylistName(id);
					List<String> mainIds = new ArrayList<>();
					for (PlayItem item : playlist.getPlayItems() == null ? List.<PlayItem>of()
							: playlist.getPlayItems()) {
						if (item.getClipName() != null) {
							mainIds.add(item.getClipName());
							// Out-of-mux IGS entries belong to the SubPath clip, not this main clip.
							if (item.getStreams() != null && item.getStreams().stream()
									.anyMatch(s -> s.getCodingType() != null && s.getCodingType().isMenu()
											&& (s.getStreamType() == 0
													|| s.getStreamType() == PlayItemStream.STREAM_TYPE_IN_MUX))) {
								embeddedIgs.add(item.getClipName());
							}
						}
					}
					for (SubPath subPath : playlist.getSubPaths() == null ? List.<SubPath>of()
							: playlist.getSubPaths()) {
						if (subPath.getSubPathType() == 3 && subPath.getSubPlayItems() != null) {
							for (SubPath.SubPlayItem subPlayItem : subPath.getSubPlayItems()) {
								if (subPlayItem.getClipName() != null) {
									subPathIgs.add(subPlayItem.getClipName());
								}
							}
						}
						if (subPath.getSubPathType() != 3 && subPath.getSubPathType() != 10
								&& subPath.getSubPlayItems() != null) {
							for (SubPath.SubPlayItem item : subPath.getSubPlayItems()) {
								if (item.getClipName() != null) {
									otherSubPathClips.add(item.getClipName());
								}
							}
						}
					}
					if (primary) {
						playlists.add(new DiscShrinkPlanner.Playlist(id, mainIds));
					}
				}
			}
		}
		Set<String> unsafeClips = preflightPlaylists(playlistBytes, metadata, diagnostics);
		List<DiscShrinkPlanner.Clip> clips = new ArrayList<>();
		for (var clip : clipSizes.entrySet()) {
			String clipId = clip.getKey();
			var clipMetadata = metadata.get(clipId);
			if (clipMetadata == null) {
				clips.add(new DiscShrinkPlanner.Clip(clip.getKey(), clip.getValue(), List.of(), false, false));
				continue;
			}
			var tracks = clipMetadata.inventory().tracks();
			if (clipMetadata.applicationType() != ClipInfo.APPLICATION_TYPE_MOVIE) {
				diagnostics.add("Clip " + clipId + ": non-movie CLPI application type " + clipMetadata.applicationType()
						+ " unsupported; copied unchanged");
			}
			boolean supported = supportedTopology(clipMetadata);
			if (clipMetadata.atcDelta()) {
				try {
					var sourceClpi = AtcDeltaPreservation.validate(clipMetadata.inventory().clpiPath(),
							clipMetadata.info().getPcrPid());
					if (sourceClpi.getAtcDeltas() != null && !sourceClpi.getAtcDeltas().isEmpty()) {
						log.info(
								"Clip {}: {} ATC-delta record(s) will be retained unchanged; clock continuity is unverified",
								clipId, sourceClpi.getAtcDeltas().size());
						diagnostics.add("Clip " + clipId + ": " + sourceClpi.getAtcDeltas().size()
								+ " ATC-delta record(s) retained unchanged; clock continuity is unverified");
					} else {
						log.info("Clip {}: empty ATC-delta table is eligible; seamless edges are absent", clipId);
						diagnostics.add(
								"Clip " + clipId + ": empty ATC-delta table; no seamless edges require reconstruction");
					}
				} catch (IOException | RuntimeException e) {
					supported = false;
					log.debug("Clip {}.m2ts: ATC-delta validation failed: {}", clipId, failureReason(e));
					diagnostics.add("Clip " + clipId + ": ATC-delta preservation unsupported; copied unchanged: "
							+ failureReason(e));
				}
			}
			if (unsafeClips.contains(clipId)) {
				supported = false;
			}
			if (otherSubPathClips.contains(clipId)) {
				supported = false;
				diagnostics.add("Clip " + clipId + ": non-Dolby-Vision SubPath reference; copied unchanged");
			}
			if (unreadablePlaylist) {
				log.debug("Clip {}: an unreadable playlist prevents reduction", clipId);
				supported = false;
			}
			boolean hasIgs = embeddedIgs.contains(clipId) || subPathIgs.contains(clipId)
					|| tracks.stream().anyMatch(t -> t.codingType() != null && t.codingType().isMenu());
			if (embeddedIgs.contains(clipId)) {
				log.debug("Clip {}: playlist references an embedded menu stream", clipId);
			}
			if (subPathIgs.contains(clipId)) {
				log.debug("Clip {}: playlist references this clip as a menu SubPath", clipId);
			}
			List<DiscShrinkPlanner.Stream> streams = tracks.stream().map(DiscShrinkPlanner.Stream::new).toList();
			boolean interlaced = clipMetadata.info().getStreams() != null
					&& clipMetadata.info().getStreams().stream().anyMatch(stream -> {
						if (stream.getPid() != 0x1011 || stream.getCodingType() == null
								|| !stream.getCodingType().isVideo()) {
							return false;
						}
						Integer format = stream.getVideoFormat();
						// Blu-ray video-format codes: 480i, 576i and 1080i.
						return format != null && (format == 1 || format == 2 || format == 4);
					});
			clips.add(new DiscShrinkPlanner.Clip(clipId, clip.getValue(), streams, hasIgs, supported, interlaced));
		}
		long fixed = 0;
		try (var paths = Files.walk(root)) {
			for (Path path : paths.filter(Files::isRegularFile).toList()) {
				String name = path.getFileName().toString();
				String id = name.length() >= 5 ? name.substring(0, 5) : "";
				boolean isClipMedia = path.getParent().equals(root.resolve("BDMV/STREAM")) && clipSizes.containsKey(id)
						&& name.equals(id + ".m2ts");
				if (!isClipMedia) {
					fixed = Math.addExact(fixed, Files.size(path));
				}
			}
		}
		return new Inventory(playlists, clips, fixed, metadata, playlistBytes);
	}

	static boolean supportedTopology(M2tsShrinkInputResolver.Metadata metadata) {
		var tracks = metadata.inventory().tracks();
		Path clip = metadata.inventory().m2tsPath();
		boolean supported = true;
		if (metadata.applicationType() != ClipInfo.APPLICATION_TYPE_MOVIE) {
			log.debug("Clip {}: unsupported CLPI application type {} (expected movie type {})", clip,
					metadata.applicationType(), ClipInfo.APPLICATION_TYPE_MOVIE);
			supported = false;
		}
		if (metadata.inventory().duration90k() <= 0) {
			log.debug("Clip {}: invalid or unknown duration ({} ticks at 90 kHz)", clip,
					metadata.inventory().duration90k());
			supported = false;
		}
		long videos = retainedVideoTracks(tracks).size();
		boolean primary = tracks.stream().anyMatch(t -> t.pid() == 0x1011
				&& (t.codingType() == StreamCodingType.H264_AVC || t.codingType() == StreamCodingType.H265_HEVC));
		if (!primary) {
			log.debug("Clip {}: missing primary AVC/HEVC video at PID 0x1011", clip);
			supported = false;
		}
		if (videos != 1) {
			log.debug("Clip {}: expected one retained video stream, found {} (Dolby Vision companion excluded)", clip,
					videos);
			supported = false;
		}
		for (var track : tracks) {
			var type = track.codingType();
			if (type != null && type.isMenu()) {
				log.debug("Clip {}: inventory PID 0x{} is a menu stream ({})", clip, Integer.toHexString(track.pid()),
						type);
				supported = false;
			}
			if (type == null
					|| type != StreamCodingType.LPCM && !M2tsStreamSupport.SUPPORTED_SHRINK_TYPES.contains(type)) {
				log.debug("Clip {}: inventory PID 0x{} has unsupported stream type {}", clip,
						Integer.toHexString(track.pid()), type == null ? "unknown" : type);
				supported = false;
			}
		}
		var streams = metadata.info().getStreams();
		if (streams == null) {
			log.debug("Clip {}: PMT stream metadata is missing", clip);
			supported = false;
		} else {
			for (var stream : streams) {
				var type = stream.getCodingType();
				if (type != null && type.isMenu()) {
					log.debug("Clip {}: PMT PID 0x{} is a menu stream ({})", clip, Integer.toHexString(stream.getPid()),
							type);
					supported = false;
				}
				if (type == null
						|| type != StreamCodingType.LPCM && !M2tsStreamSupport.SUPPORTED_SHRINK_TYPES.contains(type)) {
					log.debug("Clip {}: PMT PID 0x{} has unsupported stream type {} (stream_type byte 0x{})", clip,
							Integer.toHexString(stream.getPid()), type == null ? "unknown" : type,
							Integer.toHexString(stream.getStreamTypeByte()));
					supported = false;
				}
			}
		}
		var programs = metadata.info().getProgramPidMap();
		if (programs != null && programs.size() > 1) {
			log.debug("Clip {}: multiple programs are unsupported ({} programs: {})", clip, programs.size(), programs);
			supported = false;
		}
		return supported;
	}

	/**
	 * Video tracks kept by m2ts-shrink: all of them, except the HEVC Dolby Vision companion (PID 0x1015) that
	 * accompanies a primary HEVC stream (PID 0x1011), which is dropped. Same heuristic as m2ts-shrink.
	 */
	private static List<M2tsShrinkInventory.Track> retainedVideoTracks(List<M2tsShrinkInventory.Track> tracks) {
		var videos = tracks.stream().filter(t -> t.codingType() != null && t.codingType().isVideo()).toList();
		boolean dolbyVisionCompanion = videos.size() == 2
				&& videos.stream().anyMatch(t -> t.pid() == 0x1011 && t.codingType() == StreamCodingType.H265_HEVC)
				&& videos.stream().anyMatch(t -> t.pid() == 0x1015 && t.codingType() == StreamCodingType.H265_HEVC);
		return dolbyVisionCompanion ? videos.stream().filter(t -> t.pid() != 0x1015).toList() : videos;
	}

	private static Set<Integer> retainedPids(M2tsShrinkInventory inventory, DiscShrinkPlanner.ClipPlan plan) {
		Set<Integer> result = retainedVideoTracks(inventory.tracks()).stream().map(M2tsShrinkInventory.Track::pid)
				.collect(Collectors.toSet());
		result.addAll(plan.retainedAudioPids());
		result.addAll(plan.retainedSubtitlePids());
		return result;
	}

	private static boolean hasRemovedAudioOrSubtitle(M2tsShrinkInventory inventory, Set<Integer> keep) {
		return inventory.tracks().stream().anyMatch(t -> t.codingType() != null
				&& (t.codingType().isAudio() || t.codingType().isSubtitle()) && !keep.contains(t.pid()));
	}

	private static void writeFiltered(M2tsShrinkCache.Prepared prepared, M2tsShrinkInventory inventory,
			DiscShrinkPlanner.ClipPlan plan, Path outputM2ts, Path outputClpi) throws IOException {
		var cache = prepared.cache();
		var descriptor = new M2tsDescriptor();
		descriptor.setOutputName(plan.clipId());
		descriptor.setSourceM2ts(inventory.m2tsPath().toString());
		descriptor.setSourceClpi(inventory.clpiPath().toString());
		descriptor.setTimingManifest(cache.directory().resolve(M2tsTimingManifest.FILE_NAME).toString());
		descriptor.setExtractionCacheReference(cache.reference());
		// Disc allocations guide planning; a valid remux may borrow from other clips' savings.
		descriptor.setMaximumOutputBytes(plan.sourceBytes());
		Set<Integer> pids = new HashSet<>(plan.retainedAudioPids());
		pids.addAll(plan.retainedSubtitlePids());
		retainedVideoTracks(inventory.tracks()).stream().map(M2tsShrinkInventory.Track::pid).forEach(pids::add);
		Map<Integer, M2tsTimingManifest.StreamTiming> timing = cache.timing().streams().stream()
				.collect(Collectors.toMap(M2tsTimingManifest.StreamTiming::pid, s -> s));
		var info = cache.manifest().info();
		List<M2tsDescriptor.StreamEntry> entries = new ArrayList<>();
		for (int pid : pids.stream().sorted().toList()) {
			var stream = info.getStreams().stream().filter(s -> s.getPid() == pid).findFirst()
					.orElseThrow(() -> new IOException("Missing stream metadata for PID " + pid));
			var trackTiming = timing.get(pid);
			if (trackTiming == null) {
				throw new IOException("Missing extraction timing for retained PID " + pid);
			}
			var entry = new M2tsDescriptor.StreamEntry();
			entry.setFile(cache.directory().resolve(trackTiming.fileName()).toString());
			entry.setPid(pid);
			entry.setStreamTypeByte(stream.getStreamTypeByte());
			entry.setLanguage(stream.getLanguage());
			entry.setFrameRateFps(stream.getFrameRateFps());
			entry.setVideoFormat(stream.getVideoFormat());
			entry.setSampleRateHz(stream.getSampleRateHz());
			entry.setBitrateKbps(stream.getBitrateKbps());
			entry.setChannels(stream.getChannels());
			entries.add(entry);
		}
		descriptor.setStreams(entries);
		new PreservingM2tsClipWriter().write(descriptor, outputM2ts, outputClpi);
	}

	/** The binary filter validates the bounds before we inspect primary and alternate clip IDs. */
	private static Set<String> playlistClipIds(byte[] bytes) {
		MplsShrinkFilter.filter(bytes, Map.of(), false);
		ByteBuffer b = ByteBuffer.wrap(bytes);
		int playlist = b.getInt(8);
		int count = Short.toUnsignedInt(b.getShort(playlist + 6));
		int item = playlist + 10;
		Set<String> ids = new HashSet<>();
		for (int i = 0; i < count; i++) {
			int start = item + 2;
			ids.add(new String(bytes, start, 5, StandardCharsets.US_ASCII));
			if ((bytes[start + 10] & 0x10) != 0) {
				int angle = start + 32;
				int angles = Byte.toUnsignedInt(bytes[angle]);
				for (int j = 1; j < angles; j++) {
					ids.add(new String(bytes, angle + 2 + (j - 1) * 10, 5, StandardCharsets.US_ASCII));
				}
			}
			item += 2 + Short.toUnsignedInt(b.getShort(item));
		}
		return ids;
	}

	private static boolean dropsDolbyVision(M2tsShrinkInputResolver.Metadata metadata) {
		var tracks = metadata.inventory().tracks();
		return retainedVideoTracks(tracks).size() < tracks.stream()
				.filter(t -> t.codingType() != null && t.codingType().isVideo()).count();
	}

	private static Set<String> preflightPlaylists(Map<Path, byte[]> playlists,
			Map<String, M2tsShrinkInputResolver.Metadata> metadata, List<String> diagnostics) {
		Set<String> unsafe = new HashSet<>();
		for (var playlist : playlists.entrySet()) {
			Map<String, Set<Integer>> hypothetical = new LinkedHashMap<>();
			try {
				Set<String> references = playlistClipIds(playlist.getValue());
				for (String id : metadata.keySet()) {
					if (references.contains(id))
						hypothetical.put(id, Set.of(0x1011));
				}
				if (hypothetical.isEmpty())
					continue;
				// Check each possible partial success as well as a simultaneous reduction.
				for (String id : hypothetical.keySet()) {
					MplsShrinkFilter.filter(playlist.getValue(), Map.of(id, Set.of(0x1011)),
							dropsDolbyVision(metadata.get(id)));
				}
				boolean dropDv = hypothetical.keySet().stream().anyMatch(id -> dropsDolbyVision(metadata.get(id)));
				MplsShrinkFilter.filter(playlist.getValue(), hypothetical, dropDv);
			} catch (RuntimeException e) {
				// If even the reference inventory was unreadable, none of the clips is safe.
				unsafe.addAll(hypothetical.isEmpty() ? metadata.keySet() : hypothetical.keySet());
				diagnostics.add("Playlist " + playlist.getKey()
						+ " binary preflight failed; referenced clips kept unchanged: " + failureReason(e));
			}
		}
		return unsafe;
	}

	/** Preflight before copying; unsafe clips are removed from the reducible budget and the plan is rebuilt. */
	private static Set<String> preflightAudio(Inventory inventory, DiscShrinkPlanner.Plan plan,
			List<String> diagnostics) {
		Set<String> unsafe = new HashSet<>();
		Map<String, Map<Integer, AudioAttributes>> prospective = new LinkedHashMap<>();
		Map<String, Set<Integer>> dynamicLayouts = new LinkedHashMap<>();
		for (var clip : plan.clips().values().stream().sorted(Comparator.comparing(DiscShrinkPlanner.ClipPlan::clipId))
				.toList()) {
			if (clip.audioDownconversions().isEmpty()) {
				continue;
			}
			try {
				var metadata = inventory.metadata().get(clip.clipId());
				Map<Integer, AudioAttributes> source = readAudioAttributes(metadata.inventory().clpiPath(),
						clip.audioDownconversions().keySet());
				Map<Integer, AudioAttributes> updates = new LinkedHashMap<>();
				for (var conversion : clip.audioDownconversions().entrySet()) {
					int pid = conversion.getKey();
					AudioAttributes original = source.get(pid);
					var track = metadata.inventory().tracks().stream().filter(t -> t.pid() == pid).toList();
					if (track.size() != 1 || track.getFirst().codingType() == null || track.getFirst().codingType()
							.getCodingTypeByte() != Byte.toUnsignedInt(original.streamType())) {
						throw new IOException("CLPI audio coding type disagrees with inventory for PID " + pid);
					}
					if (conversion.getValue() == AudioDownconversion.TRUEHD_AC3_CORE) {
						if (track.getFirst().codingType() != StreamCodingType.DOLBY_TRUEHD)
							throw new IOException(
									"TrueHD AC-3 core extraction requires a TrueHD source for PID " + pid);
						dynamicLayouts.computeIfAbsent(clip.clipId(), ignored -> new HashSet<>()).add(pid);
					}
					updates.put(pid, switch (conversion.getValue()) {
					case DTS -> new AudioAttributes((byte) 0x82, original.channelLayout(), original.sampleRate());
					case TRUEHD_AC3_CORE -> new AudioAttributes((byte) 0x81, original.channelLayout(), 1);
					case AC3_640_KBPS_5_1 -> new AudioAttributes((byte) 0x81, 6, 1);
					case AC3_192_KBPS_STEREO -> new AudioAttributes((byte) 0x81, 3, 1);
					});
				}
				prospective.put(clip.clipId(), updates);
			} catch (IOException | RuntimeException e) {
				unsafe.add(clip.clipId());
				diagnostics.add("Clip " + clip.clipId() + ": audio CLPI preflight failed; copied unchanged: "
						+ failureReason(e));
			}
		}
		for (var playlist : inventory.playlistBytes().entrySet()) {
			Set<String> references;
			try {
				references = playlistClipIds(playlist.getValue());
			} catch (RuntimeException e) {
				unsafe.addAll(prospective.keySet());
				diagnostics.add("Playlist " + playlist.getKey() + " audio preflight failed: " + failureReason(e));
				continue;
			}
			Map<String, Set<Integer>> retained = new LinkedHashMap<>();
			Map<String, Map<Integer, AudioAttributes>> updates = new LinkedHashMap<>();
			for (var clip : plan.clips().values()) {
				if (clip.reducible() && references.contains(clip.clipId()) && !unsafe.contains(clip.clipId())) {
					retained.put(clip.clipId(),
							retainedPids(inventory.metadata().get(clip.clipId()).inventory(), clip));
					if (prospective.containsKey(clip.clipId())) {
						updates.put(clip.clipId(), prospective.get(clip.clipId()));
					}
				}
			}
			if (updates.isEmpty()) {
				continue;
			}
			for (String id : updates.keySet()) {
				try {
					MplsShrinkFilter.preflightAudioUpdates(playlist.getValue(), Map.of(id, retained.get(id)),
							dropsDolbyVision(inventory.metadata().get(id)), Map.of(id, updates.get(id)),
							dynamicLayouts);
				} catch (RuntimeException e) {
					unsafe.add(id);
					diagnostics.add("Playlist " + playlist.getKey() + ": clip " + id
							+ " audio preflight failed; copied unchanged: " + failureReason(e));
				}
			}
			// Replan after any singleton failure before checking combinations involving that clip.
			if (updates.keySet().stream().anyMatch(unsafe::contains)) {
				continue;
			}
			try {
				boolean dropDv = retained.keySet().stream()
						.anyMatch(id -> dropsDolbyVision(inventory.metadata().get(id)));
				MplsShrinkFilter.preflightAudioUpdates(playlist.getValue(), retained, dropDv, updates, dynamicLayouts);
			} catch (RuntimeException e) {
				unsafe.addAll(updates.keySet());
				diagnostics.add("Playlist " + playlist.getKey()
						+ " combined audio preflight failed; referenced conversion clips copied unchanged: "
						+ failureReason(e));
			}
		}
		return unsafe;
	}

	private static Map<Integer, AudioAttributes> readAudioAttributes(Path clpi, Set<Integer> pids) throws IOException {
		if (pids.isEmpty()) {
			return Map.of();
		}
		var streams = new ClipInfoParser().parse(clpi).getStreams();
		if (streams == null) {
			throw new IOException("Missing CLPI streams: " + clpi);
		}
		Map<Integer, AudioAttributes> result = new LinkedHashMap<>();
		for (int pid : pids) {
			var matches = streams.stream().filter(stream -> stream.getPid() == pid).toList();
			if (matches.size() != 1 || matches.getFirst().getCodingType() == null
					|| matches.getFirst().getAudioChannelLayout() == null
					|| matches.getFirst().getSampleRate() == null) {
				throw new IOException("Missing or ambiguous CLPI audio attributes for PID " + pid + " in " + clpi);
			}
			var stream = matches.getFirst();
			result.put(pid, new AudioAttributes((byte) stream.getCodingType().getCodingTypeByte(),
					stream.getAudioChannelLayout(), stream.getSampleRate()));
		}
		return result;
	}

	private static Map<Integer, AudioAttributes> actualAudioAttributes(Path clpi,
			Map<Integer, AudioDownconversion> conversions) throws IOException {
		Map<Integer, AudioAttributes> actual = readAudioAttributes(clpi, conversions.keySet());
		for (var conversion : conversions.entrySet()) {
			AudioAttributes attributes = actual.get(conversion.getKey());
			boolean valid = switch (conversion.getValue()) {
			case DTS -> Byte.toUnsignedInt(attributes.streamType()) == 0x82;
			case TRUEHD_AC3_CORE -> Byte.toUnsignedInt(attributes.streamType()) == 0x81 && attributes.sampleRate() == 1;
			case AC3_640_KBPS_5_1 -> attributes.equals(new AudioAttributes((byte) 0x81, 6, 1));
			case AC3_192_KBPS_STEREO -> attributes.equals(new AudioAttributes((byte) 0x81, 3, 1));
			};
			if (!valid) {
				throw new IOException("Output CLPI audio attributes do not match " + conversion.getValue() + " for PID "
						+ conversion.getKey() + " in " + clpi);
			}
		}
		return actual;
	}

	private void publishMetadata(Path destination, Inventory inventory, Set<String> changed,
			Map<String, Set<Integer>> keptPids, Map<String, Map<Integer, AudioAttributes>> audioUpdates)
			throws IOException {
		Map<Path, byte[]> updates = new LinkedHashMap<>();
		for (var playlist : inventory.playlistBytes().entrySet()) {
			Map<String, Set<Integer>> relevant = new HashMap<>();
			Set<String> references = playlistClipIds(playlist.getValue());
			for (String id : changed) {
				if (references.contains(id))
					relevant.put(id, keptPids.get(id));
			}
			if (relevant.isEmpty())
				continue;
			boolean dropDv = relevant.keySet().stream().anyMatch(id -> dropsDolbyVision(inventory.metadata().get(id)));
			Map<String, Map<Integer, AudioAttributes>> relevantAudio = new HashMap<>();
			for (String id : relevant.keySet()) {
				if (audioUpdates.containsKey(id)) {
					relevantAudio.put(id, audioUpdates.get(id));
				}
			}
			byte[] filtered = MplsShrinkFilter.filter(playlist.getValue(), relevant, dropDv, relevantAudio);
			if (!Arrays.equals(filtered, playlist.getValue()))
				updates.put(destination.resolve(playlist.getKey()), filtered);
		}
		for (String id : changed.stream().sorted().toList()) {
			Path backup = destination.resolve("BDMV/BACKUP/CLIPINF/" + id + ".clpi");
			if (Files.exists(backup)) {
				updates.put(backup, Files.readAllBytes(destination.resolve("BDMV/CLIPINF/" + id + ".clpi")));
			}
		}
		// All filtering and reads complete before publishing any metadata.
		for (var update : updates.entrySet())
			publisher.write(update.getKey(), update.getValue());
	}

	private static void replaceMetadata(Path path, byte[] bytes) throws IOException {
		Path temporary = Files.createTempFile(path.getParent(), ".brts-metadata-", ".tmp");
		try {
			Files.write(temporary, bytes);
			if (Files.getFileAttributeView(path, PosixFileAttributeView.class) != null) {
				Files.setPosixFilePermissions(temporary, Files.getPosixFilePermissions(path));
			}
			Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	private static void restoreChanged(Path source, Path destination, Inventory inventory, Set<String> changed,
			Exception failure) throws IOException {
		IOException recoveryFailure = null;
		List<Path> originals = new ArrayList<>(inventory.playlistBytes().keySet());
		for (String id : changed) {
			originals.add(Path.of("BDMV/STREAM", id + ".m2ts"));
			originals.add(Path.of("BDMV/CLIPINF", id + ".clpi"));
			Path backup = Path.of("BDMV/BACKUP/CLIPINF", id + ".clpi");
			if (Files.exists(source.resolve(backup)))
				originals.add(backup);
		}
		for (Path relative : originals) {
			try {
				Files.copy(source.resolve(relative), destination.resolve(relative), StandardCopyOption.REPLACE_EXISTING,
						StandardCopyOption.COPY_ATTRIBUTES);
			} catch (IOException | RuntimeException e) {
				if (recoveryFailure == null)
					recoveryFailure = new IOException("Failed to restore disc after metadata failure", failure);
				recoveryFailure.addSuppressed(e);
			}
		}
		if (recoveryFailure != null)
			throw recoveryFailure;
	}

	private static void copyTree(Path source, Path destination, Set<String> skippedIds) throws IOException {
		try (var paths = Files.walk(source)) {
			for (Path path : paths.sorted().toList()) {
				if (path.equals(source)) {
					continue;
				}
				if (Files.isSymbolicLink(path)) {
					throw new IOException("Symbolic links are not supported in disc roots: " + path);
				}
				Path relative = source.relativize(path);
				Path target = destination.resolve(relative);
				if (Files.isDirectory(path)) {
					Files.createDirectories(target);
				} else if (Files.isRegularFile(path)) {
					String file = path.getFileName().toString();
					String id = file.length() >= 5 ? file.substring(0, 5) : "";
					boolean clipStream = relative.getParent() != null
							&& relative.getParent().equals(Path.of("BDMV", "STREAM")) && file.equals(id + ".m2ts");
					boolean clipInfo = relative.getParent() != null
							&& relative.getParent().equals(Path.of("BDMV", "CLIPINF")) && file.equals(id + ".clpi");
					if (skippedIds.contains(id) && (clipStream || clipInfo)) {
						continue;
					}
					Files.createDirectories(target.getParent());
					if (clipStream) {
						log.info("Copying unchanged clip {}", relative);
					}
					Files.copy(path, target, StandardCopyOption.COPY_ATTRIBUTES);
				} else {
					throw new IOException("Unsupported filesystem entry in disc root: " + path);
				}
			}
		}
	}

	private static void copyPair(Path sourceM2ts, Path sourceClpi, Path outputM2ts, Path outputClpi)
			throws IOException {
		Files.createDirectories(outputM2ts.getParent());
		Files.createDirectories(outputClpi.getParent());
		if (!Files.exists(outputM2ts)) {
			Files.copy(sourceM2ts, outputM2ts, StandardCopyOption.COPY_ATTRIBUTES);
		}
		if (!Files.exists(outputClpi)) {
			Files.copy(sourceClpi, outputClpi, StandardCopyOption.COPY_ATTRIBUTES);
		}
	}

	private static long treeBytes(Path root) throws IOException {
		try (var paths = Files.walk(root)) {
			long sum = 0;
			for (Path path : paths.filter(Files::isRegularFile).toList()) {
				sum = Math.addExact(sum, Files.size(path));
			}
			return sum;
		}
	}

	private static void cleanupWorkspaces(Path root) throws IOException {
		deleteTree(root.resolve(".brts-shrink"));
		Path streams = root.resolve("BDMV/STREAM");
		if (Files.isDirectory(streams)) {
			try (var children = Files.list(streams)) {
				for (Path child : children.filter(p -> p.getFileName().toString().startsWith(".brts-preserve-"))
						.toList()) {
					deleteTree(child);
				}
			}
		}
	}

	private static void deleteTree(Path path) throws IOException {
		if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
			return;
		}
		try (var paths = Files.walk(path)) {
			for (Path entry : paths.sorted(Comparator.reverseOrder()).toList()) {
				Files.delete(entry);
			}
		}
	}

	private record Inventory(List<DiscShrinkPlanner.Playlist> playlists, List<DiscShrinkPlanner.Clip> clips,
			long fixedBytes, Map<String, M2tsShrinkInputResolver.Metadata> metadata, Map<Path, byte[]> playlistBytes) {
	}

	private record PlanSnapshot(int schemaVersion, String inputRoot, String outputRoot, long targetBytes, Engine engine,
			JsonNode descriptor, DiscShrinkPlanner.Plan plan, InventorySnapshot inventory, List<String> diagnostics,
			List<FileIdentity> sourceFiles) {
	}

	private record InventorySnapshot(List<DiscShrinkPlanner.Playlist> playlists, List<DiscShrinkPlanner.Clip> clips,
			long fixedBytes, Map<String, MetadataSnapshot> metadata, Map<String, byte[]> playlistBytes) {
	}

	private record MetadataSnapshot(long sourceBytes, long duration90k, List<M2tsShrinkInventory.Track> tracks,
			M2tsInfo info, int applicationType, boolean atcDelta) {
	}

	private record FileIdentity(String relativePath, long size, String modifiedTime, String fileKey) {
	}

	@FunctionalInterface
	interface MetadataPublisher {
		void write(Path path, byte[] bytes) throws IOException;
	}

	public record Result(Path input, Path output, long targetBytes, long actualBytes, boolean withinLimit,
			List<String> diagnostics, boolean dryRun, Path planFile) {
		public Result(Path input, Path output, long targetBytes, long actualBytes, boolean withinLimit,
				List<String> diagnostics) {
			this(input, output, targetBytes, actualBytes, withinLimit, diagnostics, false, null);
		}
	}
}
