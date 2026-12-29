/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-low-level/src/main/java/org/brts/lowlevel/m2ts/PreservingM2tsClipWriter.java' is part of BRTS.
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

package org.brts.lowlevel.m2ts;

import static org.brts.lowlevel.m2ts.PreservationTransportNormalizer.require;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.brts.common.m2ts.ExtractionCache;
import org.brts.common.m2ts.BlurayLpcmInspector;
import org.brts.common.json.JsonMapperFactory;
import org.brts.common.m2ts.M2tsExtractor;
import org.brts.common.m2ts.M2tsParser;
import org.brts.common.m2ts.M2tsTiming;
import org.brts.common.m2ts.SourceFingerprint;
import org.brts.common.m2ts.TargetRootWorkspace;
import org.brts.common.m2ts.model.M2tsDescriptor;
import org.brts.common.m2ts.model.M2tsInfo;
import org.brts.common.m2ts.model.M2tsTimingManifest;
import org.brts.common.m2ts.model.M2tsTimingManifest.StreamTiming;
import org.brts.common.model.StreamCodingType;
import org.brts.common.model.Timestamp;
import org.brts.common.m2ts.AudioChannelLayoutConverter;
import org.brts.common.utils.AudioUtils;
import org.brts.common.utils.AudioUtils.AudioInfo;
import org.brts.common.utils.TsMuxerUtils;
import org.brts.lowlevel.clpi.ClpiRegenOptions;
import org.brts.lowlevel.clpi.M2tsClpiRegenBuilder;
import org.brts.lowlevel.model.clpi.ClipInfo;
import org.brts.lowlevel.model.clpi.ClipStream;
import org.brts.lowlevel.parser.ClipInfoParser;
import org.brts.lowlevel.shrink.M2tsShrinkConfig.AudioDownconversion;
import org.brts.common.video.FrameRate;
import org.brts.lowlevel.utils.video.VideoStreamProbe;
import org.brts.lowlevel.writer.ClipInfoWriter;

import lombok.extern.slf4j.Slf4j;

/**
 * Opt-in, fail-closed tsMuxeR preservation path. Source ES is re-extracted for legacy descriptors, or reused from a
 * validated pinned extraction cache, to validate the manifest and copied tracks. Cached LPCM is independently
 * re-extracted from the digest-pinned source into the private attempt. Every attempt is retained; only a validated
 * normalized M2TS and regenerated CLPI are published. Supports one AVC/HEVC video, AC3/EAC3, Dolby TrueHD, DTS-family
 * audio, LPCM and PGS. LPCM retention requires inspected 5 ms PES payloads and byte-identical mux output; LPCM-to-AC3
 * validates the source format, exact PID identity, output AC3 syncframes and source-relative PTS spans, accepting
 * native encoder priming and small frame-boundary tail loss. AC3 uses syncframe/sample clocks independently of PES
 * boundaries. Other retained audio codecs require strict PES-grid checks (repacketization is unsupported). Video
 * requires one AUD-delimited single-slice picture per timestamped PES; unproven layouts fail closed. This writer checks
 * source video before mux, not before encoding in an upstream batch. Clock discontinuities, changed presentation grids
 * and copied-track timing changes are rejected.
 */
@Slf4j
public final class PreservingM2tsClipWriter implements M2tsClipWriter {
	@Override
	public void write(M2tsDescriptor descriptor, Path m2tsPath, Path clipPath) throws IOException {
		validateFields(descriptor);
		resolveAudioTransformationMetadata(descriptor);
		Path source = absoluteFile(descriptor.getSourceM2ts());
		Path sourceClpi = absoluteFile(descriptor.getSourceClpi());
		Path manifestPath = absoluteFile(descriptor.getTimingManifest());
		Path target = m2tsPath.toAbsolutePath().normalize();
		Path targetClpi = clipPath.toAbsolutePath().normalize();
		require(!target.equals(targetClpi), "M2TS and CLPI destinations must differ");
		require(!target.equals(source) && !targetClpi.equals(sourceClpi), "Cannot replace source files");
		require(source.getFileName().toString().equals(descriptor.getOutputName() + ".m2ts")
				&& sourceClpi.getFileName().toString().equals(descriptor.getOutputName() + ".clpi"),
				"Output clip ID must match the source pair");
		Path root = target.getParent().resolve(".brts-preserve-" + descriptor.getOutputName());
		ExtractionCache.Validated cache = descriptor.getExtractionCacheReference() == null ? null
				: validateCache(descriptor, source, sourceClpi, manifestPath, target, targetClpi, root, null);
		if (cache == null) {
			Files.createDirectories(target.getParent());
			Files.createDirectories(root);
		} else {
			Path targetRoot = Path.of(cache.manifest().targetRoot());
			TargetRootWorkspace.directory(targetRoot, target.getParent());
			TargetRootWorkspace.directory(targetRoot, root);
		}
		try (FileChannel channel = FileChannel.open(root.resolve("writer.lock"), StandardOpenOption.CREATE,
				StandardOpenOption.WRITE); FileLock lock = channel.tryLock()) {
			require(lock != null, "Another preservation writer owns " + root);
			PreservationPublication.recover(root, target, targetClpi);
			PreservationPublication.absent(target);
			PreservationPublication.absent(targetClpi);
			Path stage = Files.createTempDirectory(root, "attempt-");
			try {
				if (cache != null)
					TargetRootWorkspace.requireInside(Path.of(cache.manifest().targetRoot()), stage);
				preserve(descriptor, source, sourceClpi, manifestPath, target, targetClpi, root, stage, cache);
			} catch (IOException | RuntimeException e) {
				throw new IOException(
						"M2TS preservation failed; artifacts retained at " + stage + ": " + e.getMessage(), e);
			}
		}
	}

	private void preserve(M2tsDescriptor descriptor, Path source, Path sourceClpi, Path manifestPath, Path target,
			Path targetClpi, Path root, Path stage, ExtractionCache.Validated cache) throws IOException {
		// Resolve the required backend before expensive validation. Never invoke the fallback factory.
		String binary = TsMuxerUtils.resolveTsMuxeRBinary();
		M2tsInfo sourceInfo = cache == null ? new M2tsParser().parse(source) : cache.manifest().info();
		ClipInfo originalClpi = AtcDeltaPreservation.validate(sourceClpi, sourceInfo.getPcrPid());
		if (originalClpi.isAtcDelta())
			log.warn("ATC-delta clip {}: seamless playback is experimental; inter-clip arrival-clock relationships "
					+ "are not validated or reconstructed", sourceClpi);
		M2tsTimingManifest manifest = cache == null ? M2tsTiming.read(manifestPath) : cache.timing();
		SourceFingerprint.verify(source, descriptor.getSourceM2tsSha256());
		SourceFingerprint.verify(sourceClpi, descriptor.getSourceClpiSha256());
		// Cache-backed extraction is attribute-pinned; optional source hashes are verified above.
		// A cache created without hashing intentionally has no digest in its timing manifest.
		if (descriptor.getSourceM2tsSha256() != null && (cache == null || manifest.sourceSha256() != null))
			require(descriptor.getSourceM2tsSha256().equalsIgnoreCase(manifest.sourceSha256()),
					"Timing manifest does not match the prepared source fingerprint");
		require(Path.of(manifest.sourcePath()).toRealPath().equals(source)
				&& manifest.sourceSize() == Files.size(source), "Timing manifest does not identify source M2TS");
		Map<Integer, StreamTiming> timings = index(manifest);
		Set<Integer> retained = new HashSet<>();
		Set<Integer> lpcmPids = new HashSet<>();
		M2tsDescriptor.StreamEntry video = null;
		for (var stream : descriptor.getStreams()) {
			require(retained.add(stream.getPid()), "Duplicate descriptor PID " + stream.getPid());
			StreamCodingType type = StreamCodingType.fromByte(stream.getStreamTypeByte(), false);
			require(type != null && isSupportedPreservationCodec(type), "Unsupported retained stream codec " + type);
			var original = sourceInfo.getStreams().stream().filter(s -> s.getPid() == stream.getPid()).findFirst()
					.orElseThrow(() -> new IOException("Requested PID absent from source: " + stream.getPid()));
			int sourceType = stream.getSourceStreamTypeByte() == null ? stream.getStreamTypeByte()
					: stream.getSourceStreamTypeByte();
			StreamCodingType sourceCodingType = StreamCodingType.fromByte(sourceType, false);
			require(sourceCodingType != null && isSupportedPreservationCodec(sourceCodingType),
					"Unsupported descriptor source stream type " + sourceType);
			if (sourceCodingType == StreamCodingType.LPCM)
				lpcmPids.add(stream.getPid());
			require(original.getStreamTypeByte() == sourceType, "Descriptor source codec does not match original");
			if (stream.getSourceStreamTypeByte() != null) {
				StreamCodingType outputType = StreamCodingType.fromByte(stream.getStreamTypeByte(), false);
				require(outputType != null && outputType.isAudio() && type.isAudio(),
						"Only explicit audio-to-audio transformations are supported");
				require(stream.getAudioMetadataFile() != null,
						"Transformed audio requires a probed output metadata sidecar");
			} else {
				require(original.getStreamTypeByte() == stream.getStreamTypeByte(), "Source codec must not change");
			}
			ClipStream clpiStream = originalClpi.getStreams().stream().filter(s -> s.getPid() == stream.getPid())
					.findFirst().orElseThrow(() -> new IOException("Requested PID absent from source CLPI"));
			require(clpiStream.getCodingType() == StreamCodingType.fromByte(sourceType, false),
					"Source CLPI codec disagrees with M2TS");
			StreamTiming timing = timings.get(stream.getPid());
			require(timing != null && timing.codingType() == StreamCodingType.fromByte(sourceType, false),
					"Missing/mismatched original stream timing");
			validateTiming(timing);
			absoluteFile(stream.getFile());
			if (type.isVideo()) {
				require(video == null, "Exactly one video is supported");
				video = stream;
				require(stream.getFrameRateFps() != null && stream.getFrameRateFps() > 0
						&& stream.getVideoFormat() != null, "Video frame rate and format are required");
			}
		}
		require(video != null, "One AVC/HEVC video is required");
		validateSourceVideo(sourceInfo, video);
		Path originalExtraction = cache == null ? stage.resolve("source-check") : cache.directory();
		String lpcmSourceHash = lpcmPids.isEmpty() ? null
				: cache != null ? cache.manifest().sourceSha256()
						: manifest.sourceSha256() != null ? manifest.sourceSha256() : SourceFingerprint.sha256(source);
		if (!lpcmPids.isEmpty())
			SourceFingerprint.verify(source, lpcmSourceHash);
		M2tsTimingManifest actualSource = cache == null ? extract(source, sourceInfo, originalExtraction, retained)
				: cache.timing();
		Map<Integer, StreamTiming> actualTimings = index(actualSource);
		for (int pid : retained)
			if (cache == null || !lpcmPids.contains(pid))
				require(timings.get(pid).equals(actualTimings.get(pid)),
						"Source timing manifest is stale or differs from re-extraction for PID " + pid);
		Path lpcmExtraction = originalExtraction;
		if (!lpcmPids.isEmpty()) {
			if (cache != null) {
				lpcmExtraction = stage.resolve("source-lpcm-check");
				actualTimings = index(extract(source, sourceInfo, lpcmExtraction, lpcmPids));
			}
			SourceFingerprint.verify(source, lpcmSourceHash);
			for (int pid : lpcmPids) {
				StreamTiming original = actualTimings.get(pid);
				require(original != null && original.codingType() == StreamCodingType.LPCM,
						"Missing LPCM in source re-extraction for PID " + pid);
				validateTiming(original);
				timings.put(pid, original);
			}
		}
		Map<Integer, Path> originalFiles = new HashMap<>();
		for (int pid : retained)
			originalFiles.put(pid, (lpcmPids.contains(pid) ? lpcmExtraction : originalExtraction)
					.resolve(timings.get(pid).fileName()));
		long origin = timings.get(video.getPid()).firstPts90k();
		require(origin >= 0, "Negative source video origin is unsupported");
		var sourceGeometry = PreservationVideoGeometry.read(source, video.getPid(), video.getStreamTypeByte());
		PreservationVideoGeometry.validateStableSequence(
				originalExtraction.resolve(timings.get(video.getPid()).fileName()), video.getStreamTypeByte());
		PreservationVideoTimeline.validate(originalExtraction.resolve(timings.get(video.getPid()).fileName()),
				timings.get(video.getPid()));
		PreservationVideoGeometry.validateStableSequence(absoluteFile(video.getFile()), video.getStreamTypeByte());
		boolean aliasRate = usesAliasFrameRate(originalExtraction.resolve(timings.get(video.getPid()).fileName()),
				video);
		List<Path> muxInputs = new ArrayList<>();
		for (var stream : descriptor.getStreams()) {
			StreamTiming timing = timings.get(stream.getPid());
			Path originalEs = originalFiles.get(stream.getPid());
			Path input = timing.codingType() == StreamCodingType.LPCM && stream.getSourceStreamTypeByte() == null
					? originalEs
					: absoluteFile(stream.getFile());
			if (timing.codingType() == StreamCodingType.DOLBY_AC3)
				PreservationAc3Timeline.validate(originalEs, timing);
			if (timing.codingType() == StreamCodingType.LPCM) {
				var inspected = BlurayLpcmInspector.inspect(originalEs, timing);
				var clpiAudio = originalClpi.getStreams().stream().filter(s -> s.getPid() == stream.getPid())
						.findFirst().orElseThrow(() -> new IOException("Missing LPCM CLPI metadata"));
				validateLpcmClpi(inspected, clpiAudio);
				if (stream.getSourceStreamTypeByte() == null)
					validateLpcmMuxFrames(originalEs, timing, inspected);
				else
					validateLpcmConversionIdentity(stream, source, inspected);
			}
			if (!timing.codingType().isVideo() && stream.getSourceStreamTypeByte() == null)
				require(Files.mismatch(input, originalEs) == -1,
						"Copied stream bytes differ from source extraction for PID " + stream.getPid());
			if (timing.codingType() == StreamCodingType.PRESENTATION_GRAPHICS) {
				Path sup = stage.resolve("pid_" + stream.getPid() + ".sup");
				normalizeSup(input, sup, timing, origin);
				muxInputs.add(sup);
			} else
				muxInputs.add(input);
		}
		Path muxDirectory = stage.resolve("mux");
		Files.createDirectories(muxDirectory);
		Path meta = stage.resolve("preservation.meta");
		Files.writeString(meta, meta(descriptor, muxInputs, timings, origin, sourceInfo.getPcrPid() == video.getPid()));
		run(binary, meta, muxDirectory, stage.resolve("tsmuxer.log"));
		Path generated = muxDirectory.resolve("BDMV/STREAM/00000.m2ts");
		require(Files.isRegularFile(generated) && Files.size(generated) > 0, "tsMuxeR did not produce M2TS");
		M2tsInfo generatedInfo = new M2tsParser().parse(generated);
		log.info("Generated M2TS info: {}", generatedInfo);
		Map<Integer, Integer> mapping = PreservationTransportNormalizer.mapping(generatedInfo, sourceInfo,
				descriptor.getStreams());
		log.info("PID mapping: {}", mapping);
		M2tsTimingManifest generatedTiming = extract(generated, generatedInfo, stage.resolve("mux-check"), null);
		Map<Integer, StreamTiming> generatedTimings = index(generatedTiming);
		Map<Integer, Long> shifts = new HashMap<>();
		long videoShift = 0;
		Set<Integer> generatedPids = new HashSet<>();
		for (int i = 0; i < descriptor.getStreams().size(); i++) {
			var entry = descriptor.getStreams().get(i);
			log.debug("Processing stream entry for PID {}", entry.getPid());
			int generatedPid = generatedInfo.getStreams().get(i).getPid();
			generatedPids.add(generatedPid);
			StreamTiming original = timings.get(entry.getPid());
			StreamTiming muxed = generatedTimings.get(generatedPid);
			validateTiming(muxed);
			long shift = Math.subtractExact(original.firstPts90k(), muxed.firstPts90k());
			shifts.put(generatedPid, shift);
			if (entry == video)
				videoShift = shift;
			// A constant shift cannot repair dropped samples, changed gaps or presentation cadence.
			if (entry.getSourceStreamTypeByte() != null) {
				if (original.codingType() == StreamCodingType.LPCM)
					validateLpcmConvertedPresentation(originalFiles.get(entry.getPid()), original,
							stage.resolve("mux-check").resolve(muxed.fileName()), muxed, shift, entry);
				else
					validateConvertedAudioPresentation(original, muxed, shift, entry);
			} else {
				validatePresentation(original, muxed, shift, originalFiles.get(entry.getPid()),
						stage.resolve("mux-check").resolve(muxed.fileName()), aliasRate);
			}
		}
		for (long shift : shifts.values())
			require(Math.abs(Math.subtractExact(shift, videoShift)) <= 90,
					"Mux did not honor source-relative scheduling; more than 1 ms of per-track repair is unsafe");
		Path normalized = stage.resolve("normalized.m2ts");
		new PreservationTransportNormalizer(mapping, shifts, videoShift, generatedInfo.getPmtPid(),
				generatedInfo.getPcrPid(), generatedPids).normalize(generated, normalized);
		validateSize(normalized, descriptor.getMaximumOutputBytes());
		M2tsInfo finalInfo = new M2tsParser().parse(normalized);
		if (originalClpi.isAtcDelta())
			require(finalInfo.getPcrPid() == sourceInfo.getPcrPid(), "Final ATC-delta M2TS PCR PID changed");
		// trace geometries
		log.debug("Source geometry: {}", sourceGeometry);
		var finalGeometry = PreservationVideoGeometry.read(normalized, video.getPid(), video.getStreamTypeByte());
		log.debug("Final geometry: {}", finalGeometry);
		require(sourceGeometry.equals(finalGeometry),
				"Video dimensions, pixel aspect, scan signaling or color signaling changed");
		require(finalInfo.getStreams().stream().map(s -> s.getPid()).collect(Collectors.toSet()).equals(retained),
				"Final retained PID set differs");
		M2tsTimingManifest finalTiming = extract(normalized, finalInfo, stage.resolve("final-check"), retained);
		Map<Integer, StreamTiming> finalTimings = index(finalTiming);
		PreservationVideoGeometry.validateStableSequence(
				stage.resolve("final-check").resolve(finalTimings.get(video.getPid()).fileName()),
				video.getStreamTypeByte());
		for (var entry : descriptor.getStreams()) {
			StreamTiming original = timings.get(entry.getPid());
			StreamTiming result = finalTimings.get(entry.getPid());
			validateTiming(result);
			require(Objects.equals(original.firstPts90k(), result.firstPts90k()), "Final presentation origin changed");
			if (entry.getSourceStreamTypeByte() != null) {
				if (original.codingType() == StreamCodingType.LPCM)
					validateLpcmConvertedPresentation(originalFiles.get(entry.getPid()), original,
							stage.resolve("final-check").resolve(result.fileName()), result, 0, entry);
				else
					validateConvertedAudioPresentation(original, result, 0, entry);
			} else {
				validatePresentation(original, result, 0, originalFiles.get(entry.getPid()),
						stage.resolve("final-check").resolve(result.fileName()), aliasRate);
			}
			if (!original.codingType().isVideo() && entry.getSourceStreamTypeByte() == null)
				require(Files.mismatch(originalFiles.get(entry.getPid()),
						stage.resolve("final-check").resolve(result.fileName())) == -1,
						"Final copied ES/SUP bytes or PGS timestamps changed for PID " + entry.getPid());
		}
		// PMT registration need not repeat display aspect. Geometry and frame-grid checks above
		// establish that these original CLPI values still describe the normalized video.
		var regenOptions = new ClpiRegenOptions();
		int videoPid = video.getPid();
		var originalVideo = originalClpi.getStreams().stream().filter(s -> s.getPid() == videoPid).findFirst()
				.orElseThrow(() -> new IOException("Source CLPI has no video metadata"));
		var videoMetadata = new ClpiRegenOptions.VideoOverrides();
		videoMetadata.setVideoFormat(originalVideo.getVideoFormat());
		videoMetadata.setFrameRate(originalVideo.getFrameRate());
		videoMetadata.setAspectRatio(originalVideo.getAspectRatio());
		regenOptions.getVideoStreams().put(video.getPid(), videoMetadata);
		// Copied elementary bytes have already been proved identical. CLPI language/layout
		// are authoritative when the transport omits their optional PMT descriptors.
		for (var stream : originalClpi.getStreams()) {
			if (!retained.contains(stream.getPid()))
				continue;
			if (stream.getCodingType().isAudio()) {
				var metadata = new ClpiRegenOptions.AudioOverrides();
				metadata.setLanguage(stream.getLanguage());
				var descriptorStream = descriptor.getStreams().stream().filter(s -> s.getPid() == stream.getPid())
						.findFirst().orElseThrow();
				if (descriptorStream.getSourceStreamTypeByte() != null) {
					metadata.setAudioChannelLayout(
							AudioChannelLayoutConverter.channelsToLayout(descriptorStream.getChannels()));
					metadata.setSampleRate(
							AudioUtils.sampleRateHzToBlurayAudioSampleRateCode(descriptorStream.getSampleRateHz()));
				} else {
					metadata.setAudioChannelLayout(stream.getAudioChannelLayout());
					metadata.setSampleRate(stream.getSampleRate());
				}
				regenOptions.getAudioStreams().put(stream.getPid(), metadata);
			} else if (stream.getCodingType() == StreamCodingType.PRESENTATION_GRAPHICS) {
				var metadata = new ClpiRegenOptions.SubtitleOverrides();
				metadata.setLanguage(stream.getLanguage());
				regenOptions.getSubtitleStreams().put(stream.getPid(), metadata);
			}
		}
		// Independently regenerate the SOURCE too: comparing a native CLPI directly with
		// BRTS's last-picture-PTS convention incorrectly rejects an exclusive native end.
		// Never copy source packet counts or entry points into the new transport.
		ClipInfo sourceScan = new M2tsClpiRegenBuilder().build(source, descriptor.getOutputName(),
				sourceRegenOptions(sourceInfo, video, regenOptions), actualSource);
		validateSourceBounds(originalClpi, sourceScan, timings.get(video.getPid()));
		ClipInfo clip = new M2tsClpiRegenBuilder().build(normalized, descriptor.getOutputName(), regenOptions,
				finalTiming);
		long endTolerance = aliasRate
				? 2 + (long) Math.ceil(timings.get(video.getPid()).pesTimings().size() * ALIAS_DRIFT_TICKS_PER_FRAME)
				: 0;
		require(Objects.equals(sourceScan.getTsRecordingStartPts(), clip.getTsRecordingStartPts())
				&& sourceScan.getTsRecordingEndPts() != null && clip.getTsRecordingEndPts() != null
				&& Math.abs(sourceScan.getTsRecordingEndPts().getTicks()
						- clip.getTsRecordingEndPts().getTicks()) <= endTolerance,
				"Regenerated output/source media presentation bounds differ: source=" + clipBoundsDiagnostic(sourceScan)
						+ ", output=" + clipBoundsDiagnostic(clip));
		// All output access-unit PTS were independently proved identical above. Preserve
		// the validated playlist contract, not the regenerator's duration convention.
		// For ATC-delta clips the authoritative native SequenceInfo is copied below.
		clip.setTsRecordingStartPts(originalClpi.getTsRecordingStartPts());
		clip.setTsRecordingEndPts(originalClpi.getTsRecordingEndPts());
		clip.setDuration(originalClpi.getDuration());
		AtcDeltaPreservation.copy(originalClpi, clip);
		validateClip(originalClpi, clip, retained, descriptor.getStreams());
		Path normalizedClpi = stage.resolve("normalized.clpi");
		try (OutputStream out = Files.newOutputStream(normalizedClpi)) {
			new ClipInfoWriter().write(clip, out);
		}
		ClipInfo reread = new ClipInfoParser().parse(normalizedClpi);
		validateClip(originalClpi, reread, retained, descriptor.getStreams());
		if (originalClpi.isAtcDelta()) {
			AtcDeltaPreservation.validateTableBytes(sourceClpi, normalizedClpi);
			var sourceArrival = AtcDeltaPreservation.arrivalBounds(source);
			var outputArrival = AtcDeltaPreservation.arrivalBounds(normalized);
			log.warn("Experimental ATC clip {}: first/last packet ATS at 27 MHz (mod 2^30): source={}/{}, output={}/{}",
					descriptor.getOutputName(), sourceArrival.first27MHz(), sourceArrival.last27MHz(),
					outputArrival.first27MHz(), outputArrival.last27MHz());
			for (var delta : originalClpi.getAtcDeltas())
				log.warn(
						"Experimental ATC edge {} -> {}.{}: original delta={} retained unchanged; boundary continuity is unverified",
						descriptor.getOutputName(), delta.getFileId(), delta.getFileCode(), delta.getDelta());
		}
		// Stage data must reach storage before any public directory entries are created.
		force(normalized);
		force(normalizedClpi);
		SourceFingerprint.verify(source, descriptor.getSourceM2tsSha256());
		SourceFingerprint.verify(source, lpcmSourceHash);
		SourceFingerprint.verify(sourceClpi, descriptor.getSourceClpiSha256());
		for (var entry : descriptor.getStreams()) {
			StreamTiming original = timings.get(entry.getPid());
			if (original.codingType() == StreamCodingType.LPCM && entry.getSourceStreamTypeByte() != null)
				validateLpcmConversionIdentity(entry, source,
						BlurayLpcmInspector.inspect(originalFiles.get(entry.getPid()), original));
		}
		if (cache != null)
			validateCache(descriptor, source, sourceClpi, manifestPath, target, targetClpi, root, stage);
		PreservationPublication.publish(root, normalized, normalizedClpi, target, targetClpi);
	}

	/** Validates cache identity, exact retained coverage and target placement before any costly media work. */
	static ExtractionCache.Validated validateCache(M2tsDescriptor descriptor, Path source, Path sourceClpi,
			Path manifestPath, Path target, Path targetClpi, Path root, Path stage) throws IOException {
		var cache = ExtractionCache.validate(descriptor.getExtractionCacheReference());
		require(source.equals(Path.of(cache.manifest().source().path()))
				&& sourceClpi.equals(Path.of(cache.manifest().clpi().path())),
				"Descriptor source M2TS/CLPI does not match extraction cache");
		Path cachedTiming = cache.directory().resolve(M2tsTimingManifest.FILE_NAME);
		require(Path.of(descriptor.getTimingManifest()).equals(cachedTiming) && manifestPath.equals(cachedTiming),
				"Descriptor timing manifest must be the extraction cache directory/timing.json");
		require(M2tsTiming.read(manifestPath).equals(cache.timing()),
				"Descriptor timing differs from extraction cache");
		Set<Integer> selected = new HashSet<>();
		for (var stream : descriptor.getStreams())
			require(selected.add(stream.getPid()), "Duplicate descriptor PID " + stream.getPid());
		require(selected.equals(new HashSet<>(cache.manifest().pids())),
				"Descriptor retained PIDs must match the complete extraction cache selection");
		require(index(cache.timing()).keySet().equals(selected), "Timing stream coverage must equal retained PIDs");
		Path targetRoot = Path.of(cache.manifest().targetRoot());
		TargetRootWorkspace.requireInside(targetRoot, target);
		TargetRootWorkspace.requireInside(targetRoot, targetClpi);
		TargetRootWorkspace.requireInside(targetRoot, root);
		if (stage != null)
			TargetRootWorkspace.requireInside(targetRoot, stage);
		return cache;
	}

	/** Source-only comparison options; the accepted companion is not retained or published. */
	static ClpiRegenOptions sourceRegenOptions(M2tsInfo sourceInfo, M2tsDescriptor.StreamEntry video,
			ClpiRegenOptions outputOptions) throws IOException {
		validateSourceVideo(sourceInfo, video);
		var options = new ClpiRegenOptions();
		options.setProbeMode(outputOptions.getProbeMode());
		options.setVideoStreams(new HashMap<>(outputOptions.getVideoStreams()));
		options.setAudioStreams(new HashMap<>(outputOptions.getAudioStreams()));
		options.setSubtitleStreams(new HashMap<>(outputOptions.getSubtitleStreams()));
		for (var stream : sourceInfo.getStreams()) {
			if (stream.getCodingType() != null && stream.getCodingType().isVideo() && stream.getPid() != video.getPid())
				options.getExcludedStreamPids().add(stream.getPid());
		}
		return options;
	}

	static void validateSourceVideo(M2tsInfo sourceInfo, M2tsDescriptor.StreamEntry video) throws IOException {
		var videos = sourceInfo.getStreams().stream()
				.filter(s -> s.getCodingType() != null && s.getCodingType().isVideo()).toList();
		// Match batch preparation's PID/codec heuristic; actual Dolby Vision metadata is not checked.
		// Only retain the primary video, never the companion.
		boolean ignoredDolbyVisionCompanion = videos.size() == 2 && video.getPid() == 0x1011
				&& video.getStreamTypeByte() == StreamCodingType.H265_HEVC.getCodingTypeByte()
				&& videos.stream()
						.anyMatch(s -> s.getPid() == 0x1011 && s.getCodingType() == StreamCodingType.H265_HEVC)
				&& videos.stream()
						.anyMatch(s -> s.getPid() == 0x1015 && s.getCodingType() == StreamCodingType.H265_HEVC);
		require(videos.size() == 1 || ignoredDolbyVisionCompanion, "Secondary/multiview video is unsupported");
	}

	private static void validateFields(M2tsDescriptor descriptor) throws IOException {
		require(descriptor != null && descriptor.getOutputName() != null
				&& descriptor.getOutputName().matches("[0-9]{5}"), "Preservation requires a five-digit outputName");
		require(descriptor.getSourceM2ts() != null && descriptor.getSourceClpi() != null
				&& descriptor.getTimingManifest() != null && descriptor.getMaximumOutputBytes() != null
				&& descriptor.getMaximumOutputBytes() > 0,
				"sourceM2ts, sourceClpi, timingManifest and positive maximumOutputBytes are required together");
		require(descriptor.getStreams() != null && !descriptor.getStreams().isEmpty(), "Streams are required");
		require(descriptor.getInitialPtsOffsetTicks() == null && descriptor.getMinEndPtsTicks() == null
				&& descriptor.getTargetBitrateKbps() == null
				&& (descriptor.getChapters() == null || descriptor.getChapters().isEmpty()),
				"Preservation does not permit timeline, bitrate-stuffing or chapter overrides");
	}

	private static Path absoluteFile(String value) throws IOException {
		require(value != null && Path.of(value).isAbsolute(), "Preservation paths must be absolute: " + value);
		Path path = Path.of(value).toRealPath();
		require(Files.isRegularFile(path) && Files.size(path) > 0, "Missing/empty preservation input: " + value);
		return path;
	}

	private static Map<Integer, StreamTiming> index(M2tsTimingManifest manifest) throws IOException {
		Map<Integer, StreamTiming> result = new HashMap<>();
		for (var timing : manifest.streams()) {
			require(timing != null && result.putIfAbsent(timing.pid(), timing) == null, "Duplicate timing PID");
		}
		return result;
	}

	private static M2tsTimingManifest extract(Path input, M2tsInfo info, Path dir, Set<Integer> pids)
			throws IOException {
		log.info("Extracting M2TS timing from input: {}", input);
		new M2tsExtractor().extract(input, info, dir, pids, true);
		return M2tsTiming.read(dir.resolve(M2tsTimingManifest.FILE_NAME));
	}

	static void validateTiming(StreamTiming timing) throws IOException {
		require(timing != null && timing.firstPts90k() != null && timing.pesTimings() != null
				&& !timing.pesTimings().isEmpty() && timing.segments() != null,
				"Incomplete original/generated stream timing");
		log.debug("Validating timing for PID: {}", timing.pid());
		Long previous = null;
		for (var pes : timing.pesTimings()) {
			require(pes.pts90k() != null, "Timestamp-less PES cannot establish preservation");
			Long decode = pes.dts90k() != null ? pes.dts90k() : pes.pts90k();
			require(pes.dts90k() == null || pes.dts90k() <= pes.pts90k(), "DTS exceeds PTS");
			// PTS reorder without DTS is not safe for re-encoding; nonvideo clocks must also be monotonic.
			long maximumGap = timing.codingType() == StreamCodingType.PRESENTATION_GRAPHICS ? (1L << 32) - 1 : 900_000;
			if (previous != null)
				require(decode >= previous && decode - previous <= maximumGap,
						"Discontinuous/ambiguous decode timeline; preservation unsupported");
			previous = decode;
		}
	}

	static void resolveAudioTransformationMetadata(M2tsDescriptor descriptor) throws IOException {
		for (var stream : descriptor.getStreams()) {
			if (stream.getSourceStreamTypeByte() == null)
				continue;
			require(stream.getAudioMetadataFile() != null,
					"Transformed audio requires a probed output metadata sidecar");
			require(stream.getAudioConversionMode() != null, "Transformed audio requires an explicit conversion mode");
			Path metadataPath = absoluteFile(stream.getAudioMetadataFile());
			Path audioPath = absoluteFile(stream.getFile());
			require(metadataPath.getParent().equals(audioPath.getParent()),
					"Converted audio metadata sidecar must be colocated with its elementary stream");
			var metadata = JsonMapperFactory.get().readTree(metadataPath.toFile());
			require(stream.getAudioConversionMode().equals(metadata.path("conversionMode").asText()),
					"Converted audio metadata mode does not match descriptor for PID " + stream.getPid());
			AudioInfo info = JsonMapperFactory.get().treeToValue(metadata, AudioInfo.class);
			AudioDownconversion mode;
			try {
				mode = AudioDownconversion.valueOf(stream.getAudioConversionMode());
			} catch (IllegalArgumentException e) {
				throw new IOException("Unsupported transformed-audio mode " + stream.getAudioConversionMode(), e);
			}
			require(info.streamTypeByte() == mode.getStreamTypeByte()
					&& info.streamTypeByte() == stream.getStreamTypeByte() && info.channels() > 0
					&& info.sampleRateHz() > 0,
					"Converted audio metadata does not match descriptor output PID " + stream.getPid());
			if (mode == AudioDownconversion.TRUEHD_AC3_CORE) {
				require(stream.getSourceStreamTypeByte() == StreamCodingType.DOLBY_TRUEHD.getCodingTypeByte(),
						"TrueHD AC-3 core extraction requires a TrueHD source for PID " + stream.getPid());
				require(info.sampleRateHz() == 48_000 && info.bitrateKbps() > 0,
						"Extracted AC-3 core has invalid sample rate or bitrate for PID " + stream.getPid());
			} else if (mode.getChannels() != null)
				require(info.channels() == mode.getChannels() && info.sampleRateHz() == 48_000
						&& info.bitrateKbps() == mode.getBitrateKbps(),
						"Converted AC-3 output does not match the requested profile for PID " + stream.getPid());
			stream.setChannels(info.channels());
			stream.setSampleRateHz(info.sampleRateHz());
			stream.setBitrateKbps(info.bitrateKbps() > 0 ? info.bitrateKbps() : stream.getBitrateKbps());
		}
	}

	static void validateConvertedAudioPresentation(StreamTiming source, StreamTiming output, long shift,
			M2tsDescriptor.StreamEntry descriptor) throws IOException {
		require(output.codingType() == StreamCodingType.fromByte(descriptor.getStreamTypeByte(), false),
				"Converted audio output codec differs from descriptor");
		List<Long> sourcePts = source.pesTimings().stream().map(p -> p.pts90k()).sorted().toList();
		List<Long> outputPts = output.pesTimings().stream().map(p -> Math.addExact(p.pts90k(), shift)).sorted()
				.toList();
		require(!sourcePts.isEmpty() && !outputPts.isEmpty(), "Converted audio first PTS differs from source");
		long sourceSpan = sourcePts.getLast() - sourcePts.getFirst();
		long outputSpan = outputPts.getLast() - outputPts.getFirst();
		long samplesPerFrame = descriptor.getStreamTypeByte() == StreamCodingType.DOLBY_AC3.getCodingTypeByte() ? 1536
				: 2048;
		long frameTolerance = (samplesPerFrame * 90_000L + descriptor.getSampleRateHz() - 1)
				/ descriptor.getSampleRateHz();
		long delta = outputSpan - sourceSpan;
		double discrepancyFrames = Math.abs(delta) * (double) descriptor.getSampleRateHz()
				/ (samplesPerFrame * 90_000L);
		// These are timestamped PES spans, excluding the final frame duration, not decoded sample durations.
		String durations = String.format(Locale.ROOT,
				"PID=%d, codec=%s->%s, sampleRate=%d Hz, PES PTS spans: source=%d ticks (%.3f ms), "
						+ "output=%d ticks (%.3f ms), delta(output-source)=%+d ticks (%+.3f ms), "
						+ "discrepancy=%.3f output codec frames, tolerance=%d ticks (%.3f ms, one codec frame)",
				descriptor.getPid(), source.codingType(), output.codingType(), descriptor.getSampleRateHz(), sourceSpan,
				sourceSpan / 90.0, outputSpan, outputSpan / 90.0, delta, delta / 90.0, discrepancyFrames,
				frameTolerance, frameTolerance / 90.0);
		log.debug("Converted audio duration validation: {}", durations);
		log.debug(
				"Converted audio PTS endpoints: PID={}, sourceFirst={}, sourceLast={}, outputFirst={}, "
						+ "outputLast={}, shift={} ticks, sourcePesCount={}, outputPesCount={} (output PTS aligned)",
				descriptor.getPid(), sourcePts.getFirst(), sourcePts.getLast(), outputPts.getFirst(),
				outputPts.getLast(), shift, sourcePts.size(), outputPts.size());
		require(sourcePts.getFirst().equals(outputPts.getFirst()),
				"Converted audio first PTS differs from source: PID=" + descriptor.getPid() + ", sourceFirst="
						+ sourcePts.getFirst() + ", alignedOutputFirst=" + outputPts.getFirst() + ", shift=" + shift
						+ " ticks; " + durations);
		require(Math.abs(delta) <= frameTolerance,
				"Converted audio duration differs from source by more than one codec frame: " + durations);
	}

	static boolean isSupportedPreservationCodec(StreamCodingType type) {
		return type != null
				&& (type == StreamCodingType.LPCM || M2tsStreamSupport.SUPPORTED_SHRINK_TYPES.contains(type));
	}

	static void validateLpcmClpi(BlurayLpcmInspector.Inspection inspection, ClipStream clpi) throws IOException {
		int channels = inspection.format().channels();
		int rate = inspection.format().sampleRateHz();
		Integer layout = clpi.getAudioChannelLayout();
		Integer frequency = clpi.getSampleRate();
		require(layout == null || layout == 0 || layout == 1 && channels == 1 || layout == 3 && channels == 2
				|| (layout == 6 || layout == 12) && channels >= 3,
				"LPCM payload conflicts with CLPI channel layout for PID " + inspection.pid());
		require(frequency == null || frequency == 0 || frequency == 1 && rate == 48_000
				|| frequency == 4 && rate == 96_000 || frequency == 5 && rate == 192_000
				|| frequency == 12 && (rate == 48_000 || rate == 192_000)
				|| frequency == 14 && (rate == 48_000 || rate == 96_000),
				"LPCM payload conflicts with CLPI sample rate for PID " + inspection.pid());
	}

	/** tsMuxeR assigns 5 ms to each raw M2TS LPCM frame, regardless of its declared size. */
	static void validateLpcmMuxFrames(Path es, StreamTiming timing, BlurayLpcmInspector.Inspection inspection)
			throws IOException {
		long expected = (long) inspection.format().sampleRateHz() / 200 * inspection.format().bytesPerSampleFrame();
		require(Set.of(960L, 1440L, 1920L, 2880L, 3840L, 4320L, 5760L, 7680L, 8640L, 11520L, 17280L).contains(expected),
				"LPCM PID " + timing.pid() + " has a packet size unsupported by tsMuxeR");
		var pes = timing.pesTimings();
		long size = Files.size(es);
		for (int i = 0; i < pes.size(); i++) {
			long end = i + 1 == pes.size() ? size : pes.get(i + 1).outputOffset();
			require(end - pes.get(i).outputOffset() == expected + 4,
					"LPCM PID " + timing.pid() + " is not framed in tsMuxeR-compatible 5 ms packets");
		}
	}

	static void validateLpcmConversionIdentity(M2tsDescriptor.StreamEntry entry, Path source,
			BlurayLpcmInspector.Inspection inspection) throws IOException {
		var metadata = JsonMapperFactory.get().readTree(absoluteFile(entry.getAudioMetadataFile()).toFile());
		var audio = metadata.path("sourceAudio");
		require(metadata.path("identityVersion").asInt() == 1
				&& AudioUtils.M2TS_PID_CONVERSION_ROUTE.equals(metadata.path("inputRoute").asText())
				&& metadata.path("inputPid").isIntegralNumber() && metadata.path("inputPid").asInt() == entry.getPid()
				&& source.toRealPath().toString().equals(metadata.path("sourcePath").asText())
				&& SourceFingerprint.sha256(source).equals(metadata.path("sourceSha256").asText())
				&& SourceFingerprint.sha256(absoluteFile(entry.getFile()))
						.equals(metadata.path("outputSha256").asText())
				&& audio.path("streamTypeByte").asInt() == StreamCodingType.LPCM.getCodingTypeByte()
				&& audio.path("channels").asInt() == inspection.format().channels()
				&& audio.path("sampleRateHz").asInt() == inspection.format().sampleRateHz()
				&& inspection.format().bitsPerSample() != 20,
				"LPCM conversion source/output identity or format mismatch for PID " + entry.getPid());
	}

	static void validateLpcmConvertedPresentation(Path sourceEs, StreamTiming source, Path outputEs,
			StreamTiming output, long shift, M2tsDescriptor.StreamEntry entry) throws IOException {
		// This intentionally validates only transport-level AC-3 framing and the existing one-frame PTS-span
		// tolerance. Encoder priming and small tail loss are accepted for LPCM downconversion.
		PreservationAc3Timeline.validate(outputEs, output);
		validateConvertedAudioPresentation(source, output, shift, entry);
	}

	private static final double ALIAS_DRIFT_TICKS_PER_FRAME = 0.005;

	/** True when the source ES declares an exact rate (e.g. 2997/125) that only aliases the nominal CLPI rate. */
	private static boolean usesAliasFrameRate(Path sourceEs, M2tsDescriptor.StreamEntry video) {
		try {
			FrameRate nominal = FrameRate.parse(video.getFrameRateFps().toString());
			FrameRate detected = VideoStreamProbe.probe(sourceEs).frameRate();
			boolean alias = detected != null && !detected.equals(nominal) && detected.equivalentTo(nominal);
			if (alias)
				log.info("Source video rate {} aliases {}; tolerating sub-tick PES grid drift", detected, nominal);
			return alias;
		} catch (IOException | RuntimeException e) {
			log.debug("Could not probe source video frame rate: {}", e.getMessage());
			return false;
		}
	}

	/** Both stream timings must have passed {@link #validateTiming(StreamTiming)} before comparison. */
	static void validatePresentation(StreamTiming source, StreamTiming generated, long shift, Path sourceEs,
			Path generatedEs) throws IOException {
		validatePresentation(source, generated, shift, sourceEs, generatedEs, false);
	}

	static void validatePresentation(StreamTiming source, StreamTiming generated, long shift, Path sourceEs,
			Path generatedEs, boolean tolerateAliasDrift) throws IOException {
		log.debug("Validating presentation for PID: {}", source.pid());
		require(source.codingType() == generated.codingType(), "Presentation codec changed");
		if (source.codingType() == StreamCodingType.DOLBY_AC3) {
			PreservationAc3Timeline.compare(sourceEs, source, generatedEs, generated, shift);
			return;
		}
		if (source.codingType() == StreamCodingType.LPCM) {
			var original = BlurayLpcmInspector.inspect(sourceEs, source);
			var muxed = BlurayLpcmInspector.inspect(generatedEs, generated);
			validateLpcmMuxFrames(sourceEs, source, original);
			validateLpcmMuxFrames(generatedEs, generated, muxed);
			require(original.format().equals(muxed.format()) && original.sampleCount() == muxed.sampleCount()
					&& original.firstPts90k() == Math.addExact(muxed.firstPts90k(), shift)
					&& Files.mismatch(sourceEs, generatedEs) == -1,
					"Copied LPCM bytes, format or sample clock changed for PID " + source.pid());
			return;
		}
		if (source.codingType().isVideo()) {
			PreservationVideoTimeline.validate(sourceEs, source);
			PreservationVideoTimeline.validate(generatedEs, generated);
		}
		validatePresentation(source, generated, shift, source.codingType().isVideo(),
				tolerateAliasDrift && source.codingType().isVideo());
	}

	static void validatePresentation(StreamTiming source, StreamTiming generated, long shift, boolean video)
			throws IOException {
		validatePresentation(source, generated, shift, video, false);
	}

	/** Alias rates such as 2997/125 vs 24000/1001 differ by ~0.004 tick/frame, so grids may drift slightly. */
	static void validatePresentation(StreamTiming source, StreamTiming generated, long shift, boolean video,
			boolean tolerateAliasDrift) throws IOException {
		List<Long> originalPts = source.pesTimings().stream().map(p -> p.pts90k()).sorted().toList();
		List<Long> generatedPts = generated.pesTimings().stream().map(p -> Math.addExact(p.pts90k(), shift)).sorted()
				.toList();
		boolean sameGrid = originalPts.equals(generatedPts);
		if (!sameGrid && tolerateAliasDrift && originalPts.size() == generatedPts.size()) {
			sameGrid = true;
			for (int i = 0; i < originalPts.size() && sameGrid; i++)
				sameGrid = Math.abs(originalPts.get(i) - generatedPts.get(i)) <= 2 + i * ALIAS_DRIFT_TICKS_PER_FRAME;
		}
		require(sameGrid, "PES presentation grid changed for PID " + source.pid()
				+ "; constant-shift preservation cannot be proved");
		if (!video) {
			List<Long> originalDts = source.pesTimings().stream().map(p -> p.dts90k()).toList();
			List<Long> generatedDts = generated.pesTimings().stream()
					.map(p -> p.dts90k() == null ? null : Math.addExact(p.dts90k(), shift)).toList();
			require(originalDts.equals(generatedDts), "Copied PES DTS timeline changed");
			require(Objects.equals(source.firstDts90k(),
					generated.firstDts90k() == null ? null : Math.addExact(generated.firstDts90k(), shift)),
					"Copied stream DTS offset changed");
			require(source.segments().size() == generated.segments().size(), "PGS segment count changed");
			for (int i = 0; i < source.segments().size(); i++) {
				var a = source.segments().get(i);
				var b = generated.segments().get(i);
				require(a.type() == b.type() && a.size() == b.size() && a.pts90k() == Math.addExact(b.pts90k(), shift)
						&& Objects.equals(a.dts90k(), b.dts90k() == null ? null : Math.addExact(b.dts90k(), shift)),
						"PGS segment timestamp/shape changed");
			}
		}
	}

	/** SUP input carries absolute source clocks. tsMuxeR input must instead be relative to video origin. */
	static void normalizeSup(Path input, Path output, StreamTiming timing, long videoOrigin) throws IOException {
		require(!timing.segments().isEmpty(), "PGS lacks timed SUP segments");
		try (DataInputStream in = new DataInputStream(Files.newInputStream(input));
				OutputStream out = Files.newOutputStream(output, StandardOpenOption.CREATE_NEW)) {
			long offset = 0;
			for (var segment : timing.segments()) {
				require(segment.outputOffset() == offset && in.readUnsignedShort() == 0x5047,
						"Invalid SUP record offset/header");
				long pts = Integer.toUnsignedLong(in.readInt());
				long dts = Integer.toUnsignedLong(in.readInt());
				int type = in.readUnsignedByte();
				int size = in.readUnsignedShort();
				require(pts == (segment.pts90k() & 0xffffffffL)
						&& dts == (segment.dts90k() == null ? 0 : segment.dts90k() & 0xffffffffL)
						&& type == segment.type() && size == segment.size(),
						"SUP differs from original timing manifest");
				long relativePts = Math.subtractExact(segment.pts90k(), videoOrigin);
				Long relativeDts = segment.dts90k() == null ? null : Math.subtractExact(segment.dts90k(), videoOrigin);
				require(relativePts >= 0 && relativePts < (1L << 32)
						&& (relativeDts == null || relativeDts >= 0 && relativeDts < (1L << 32)),
						"PGS before video origin or beyond SUP timebase cannot be muxed safely");
				byte[] data = in.readNBytes(size);
				require(data.length == size, "Truncated SUP segment");
				M2tsTiming.writeSupSegment(out, relativePts, relativeDts, type, data, 0, size);
				offset += 13L + size;
			}
			require(in.read() == -1, "SUP contains unmanifested records");
		}
	}

	static String meta(M2tsDescriptor descriptor, List<Path> inputs, Map<Integer, StreamTiming> timings,
			long videoOrigin, boolean pcrOnVideo) throws IOException {
		boolean hevc = descriptor.getStreams().stream()
				.anyMatch(s -> StreamCodingType.H265_HEVC.matches(s.getStreamTypeByte()));
		StringBuilder result = new StringBuilder("MUXOPT ");
		result.append(pcrOnVideo ? "--pcr-on-video-pid " : "--no-pcr-on-video-pid ");
		result.append(hevc ? "--blu-ray-v3 " : "--blu-ray ");
		result.append("--new-audio-pes --vbr --vbv-len=500 --start-time=")
				.append(Math.floorMod(videoOrigin, 1L << 33) / 2).append('\n');
		for (int i = 0; i < inputs.size(); i++) {
			var stream = descriptor.getStreams().get(i);
			String path = inputs.get(i).toString();
			require(!path.contains("\"") && !path.contains("\n") && !path.contains("\r"), "Unsafe tsMuxeR meta path");
			StreamCodingType codingType = StreamCodingType.fromByte(stream.getStreamTypeByte(), false);
			if (codingType == null)
				throw new IOException("Unsupported preservation codec");
			String codec = switch (codingType) {
			case H264_AVC -> "V_MPEG4/ISO/AVC";
			case H265_HEVC -> "V_MPEGH/ISO/HEVC";
			case DOLBY_AC3, DOLBY_AC3_PLUS, DOLBY_TRUEHD -> "A_AC3";
			case DTS, DTS_HD, DTS_HD_MASTER_AUDIO, DTS_EXPRESS -> "A_DTS";
			case LPCM -> "A_LPCM";
			case PRESENTATION_GRAPHICS -> "S_HDMV/PGS";
			default -> throw new IOException("Unsupported preservation codec");
			};
			String language = stream.getLanguage() == null ? "und" : stream.getLanguage();
			require(language.matches("[a-zA-Z]{3}"), "Invalid stream language");
			result.append(codec).append(", \"").append(path).append("\", lang=").append(language);
			if (StreamCodingType.H264_AVC.matches(stream.getStreamTypeByte())
					|| StreamCodingType.H265_HEVC.matches(stream.getStreamTypeByte()))
				result.append(", fps=").append(stream.getFrameRateFps());
			else if (!StreamCodingType.PRESENTATION_GRAPHICS.matches(stream.getStreamTypeByte())) {
				// tsMuxeR docs/USAGE.md specifies signed millisecond audio timeshift. Restore only
				// the <1 ms remainder after mux, and reject versions that ignore/reinterpret this option.
				long delay = Math.subtractExact(timings.get(stream.getPid()).firstPts90k(), videoOrigin);
				result.append(", timeshift=").append(delay / 90).append("ms");
			}
			result.append('\n');
		}
		return result.toString();
	}

	static void run(String binary, Path meta, Path output, Path log) throws IOException {
		Process process = new ProcessBuilder(binary, meta.toString(), output.toString()).redirectErrorStream(true)
				.redirectOutput(log.toFile()).start();
		try {
			int exit = process.waitFor();
			require(exit == 0, "tsMuxeR exited " + exit + "; see " + log);
		} catch (InterruptedException e) {
			process.destroyForcibly();
			Thread.currentThread().interrupt();
			throw new IOException("tsMuxeR interrupted; stage retained at " + output, e);
		}
	}

	private static void validateSourceBounds(ClipInfo original, ClipInfo scan, StreamTiming video) throws IOException {
		require(original.getTsRecordingStartPts() != null && original.getTsRecordingEndPts() != null,
				"Source CLPI lacks presentation bounds");
		List<Long> pts = video.pesTimings().stream().map(p -> p.pts90k()).sorted().toList();
		long first = pts.getFirst();
		long last = pts.getLast();
		require(scan.getTsRecordingStartPts() != null && scan.getTsRecordingEndPts() != null
				&& scan.getTsRecordingStartPts().getTicks() == first && scan.getTsRecordingEndPts().getTicks() == last,
				"Source CLPI regeneration disagrees with validated video access-unit grid");
		long start = original.getTsRecordingStartPts().getTicks();
		long end = original.getTsRecordingEndPts().getTicks();
		// CLPI SequenceInfo is 45 kHz, so round trips discard the low 90 kHz bit.
		require(start == first / 2 * 2 && end >= start && (end & 1) == 0,
				"Source CLPI presentation start/range is incompatible with source media");
		if (end == last / 2 * 2)
			return; // BRTS-authored inclusive last-picture convention
		var metadata = original.getStreams().stream().filter(s -> s.getPid() == video.pid()).findFirst()
				.orElseThrow(() -> new IOException("Source CLPI lacks video frame rate"));
		require(metadata.getFrameRate() != null, "Source CLPI lacks video frame rate");
		FrameRate rate = FrameRate.fromCode(metadata.getFrameRate());
		// case block removed as FrameRate.fromCode handles it
		long periodNumerator = 90_000L * rate.denominator();
		long floorFrame = periodNumerator / rate.numerator();
		long ceilFrame = (periodNumerator + rate.numerator() - 1) / rate.numerator();
		// Prove the stated sample duration against every observed presentation interval,
		// rather than treating one frame as an arbitrary widened bounds tolerance.
		for (int i = 1; i < pts.size(); i++) {
			long interval = pts.get(i) - pts.get(i - 1);
			require(interval == floorFrame || interval == ceilFrame,
					"Source presentation cadence does not prove CLPI exclusive-end sample duration");
		}
		require(pts.size() > 1
				&& (end == Math.addExact(last, floorFrame) / 2 * 2 || end == Math.addExact(last, ceilFrame) / 2 * 2),
				"Source CLPI end is not the last picture or its proven exclusive sample end; "
						+ "unproven presentation padding is unsupported (end=" + end + ", last PTS=" + last + ")");
	}

	static void validateClip(ClipInfo original, ClipInfo output, Set<Integer> retained) throws IOException {
		validateClip(original, output, retained, List.of());
	}

	static void validateClip(ClipInfo original, ClipInfo output, Set<Integer> retained,
			List<M2tsDescriptor.StreamEntry> descriptorStreams) throws IOException {
		AtcDeltaPreservation.validateOutput(original, output);
		Map<Integer, M2tsDescriptor.StreamEntry> requestedStreams = descriptorStreams.stream()
				.collect(Collectors.toMap(M2tsDescriptor.StreamEntry::getPid, stream -> stream));
		require(output.getStreams() != null && output.getStreams().size() == retained.size(),
				"CLPI stream count differs: expected=" + retained.size() + ", output="
						+ (output.getStreams() == null ? "null" : output.getStreams().size()) + ", retainedPids="
						+ retained + ", sourceStreams=" + clipStreamsDiagnostic(original) + ", outputStreams="
						+ clipStreamsDiagnostic(output));
		for (ClipStream stream : output.getStreams()) {
			ClipStream source = original.getStreams().stream().filter(s -> s.getPid() == stream.getPid()).findFirst()
					.orElseThrow(() -> new IOException("M2TS preservation: Regenerated CLPI has unknown PID "
							+ stream.getPid() + ": outputStream=" + clipStreamDiagnostic(stream) + ", sourceStreams="
							+ clipStreamsDiagnostic(original) + ", retainedPids=" + retained));
			M2tsDescriptor.StreamEntry requested = requestedStreams.get(stream.getPid());
			boolean transformed = requested != null && requested.getSourceStreamTypeByte() != null;
			StreamCodingType expectedType = transformed
					? StreamCodingType.fromByte(requested.getStreamTypeByte(), false)
					: source.getCodingType();
			require(retained.contains(stream.getPid()) && expectedType == stream.getCodingType()
					&& (transformed || source.getCodingType() == stream.getCodingType()),
					"CLPI codec/PID changed: retained=" + retained.contains(stream.getPid()) + ", retainedPids="
							+ retained + ", sourceStream=" + clipStreamDiagnostic(source) + ", outputStream="
							+ clipStreamDiagnostic(stream));
			List<String> differences = new ArrayList<>();
			if (stream.getCodingType().isVideo()) {
				clipFieldDifference(differences, "videoFormat", source.getVideoFormat(), stream.getVideoFormat(), true);
				clipFieldDifference(differences, "frameRate", source.getFrameRate(), stream.getFrameRate(), true);
				clipFieldDifference(differences, "aspectRatio", source.getAspectRatio(), stream.getAspectRatio(),
						false);
				if (stream.getCodingType() == StreamCodingType.H265_HEVC) {
					clipFieldDifference(differences, "dynamicRangeType", source.getDynamicRangeType(),
							stream.getDynamicRangeType(), false);
					clipFieldDifference(differences, "colorSpace", source.getColorSpace(), stream.getColorSpace(),
							false);
					// The probe leaves unproven HDR10+ absence null, which ClipInfoWriter encodes as false.
					if (Boolean.TRUE.equals(source.getHdrPlusFlag()) != Boolean.TRUE.equals(stream.getHdrPlusFlag()))
						differences.add("hdrPlusFlag: source=" + source.getHdrPlusFlag() + ", output="
								+ stream.getHdrPlusFlag() + " (changed)");
				}
				if (Boolean.TRUE.equals(source.getOcFlag()))
					differences
							.add("ocFlag: source=true is unsupported by this pipeline; output=" + stream.getOcFlag());
				if (Boolean.TRUE.equals(source.getCrFlag()))
					differences
							.add("crFlag: source=true is unsupported by this pipeline; output=" + stream.getCrFlag());
			} else {
				clipFieldDifference(differences, "language", source.getLanguage(), stream.getLanguage(), false);
				if (stream.getCodingType().isAudio()) {
					Integer expectedLayout = transformed
							? Integer.valueOf(AudioChannelLayoutConverter.channelsToLayout(requested.getChannels()))
							: source.getAudioChannelLayout();
					Integer expectedSampleRate = transformed
							? Integer.valueOf(
									AudioUtils.sampleRateHzToBlurayAudioSampleRateCode(requested.getSampleRateHz()))
							: source.getSampleRate();
					clipFieldDifference(differences, "audioChannelLayout", expectedLayout,
							stream.getAudioChannelLayout(), false);
					clipFieldDifference(differences, "sampleRate", expectedSampleRate, stream.getSampleRate(), false);
				}
			}
			require(differences.isEmpty(),
					"CLPI stream metadata validation failed: " + String.join("; ", differences) + "; sourceStream="
							+ clipStreamDiagnostic(source) + "; outputStream=" + clipStreamDiagnostic(stream));
		}
		require(output.getEpMap() != null && output.getEpMap().getStreams() != null
				&& output.getEpMap().getStreams().stream()
						.anyMatch(s -> s.getEntries() != null && !s.getEntries().isEmpty()),
				"Regenerated CLPI lacks random-access entry points: output.epMap="
						+ (output.getEpMap() == null ? "null" : "present") + ", output.epMap.streamEntryCounts="
						+ (output.getEpMap() == null || output.getEpMap().getStreams() == null ? "null"
								: output.getEpMap().getStreams().stream().map(
										s -> s.getEntries() == null ? "null" : String.valueOf(s.getEntries().size()))
										.toList()));
		List<String> differences = new ArrayList<>();
		clipFieldDifference(differences, "tsRecordingStartPts (90 kHz ticks)", ticks(original.getTsRecordingStartPts()),
				ticks(output.getTsRecordingStartPts()), true);
		clipFieldDifference(differences, "tsRecordingEndPts (90 kHz ticks)", ticks(original.getTsRecordingEndPts()),
				ticks(output.getTsRecordingEndPts()), true);
		Long expectedDuration = original.getTsRecordingStartPts() == null || original.getTsRecordingEndPts() == null
				? null
				: original.getTsRecordingEndPts().getTicks() - original.getTsRecordingStartPts().getTicks();
		clipFieldDifference(differences, "duration (90 kHz ticks, expected from source end-start)", expectedDuration,
				ticks(output.getDuration()), true);
		require(differences.isEmpty(),
				"Regenerated CLPI presentation bounds differ from source: " + String.join("; ", differences)
						+ "; source=" + clipBoundsDiagnostic(original) + "; output=" + clipBoundsDiagnostic(output));
	}

	private static void clipFieldDifference(List<String> differences, String field, Object source, Object output,
			boolean required) {
		if (required && source == null || !Objects.equals(source, output))
			differences.add(field + ": source=" + source + ", output=" + output
					+ (required && source == null ? " (required source value is missing)" : " (changed)"));
	}

	private static String clipStreamsDiagnostic(ClipInfo clip) {
		return clip.getStreams() == null ? "null"
				: clip.getStreams().stream().map(PreservingM2tsClipWriter::clipStreamDiagnostic).toList().toString();
	}

	private static String clipStreamDiagnostic(ClipStream stream) {
		return "{pid=" + stream.getPid() + " (0x" + Integer.toHexString(stream.getPid()) + "), codingType="
				+ stream.getCodingType() + ", videoFormat=" + stream.getVideoFormat() + ", frameRate="
				+ stream.getFrameRate() + ", aspectRatio=" + stream.getAspectRatio() + ", dynamicRangeType="
				+ stream.getDynamicRangeType() + ", colorSpace=" + stream.getColorSpace() + ", hdrPlusFlag="
				+ stream.getHdrPlusFlag() + ", ocFlag=" + stream.getOcFlag() + ", crFlag=" + stream.getCrFlag()
				+ ", language=" + stream.getLanguage() + ", audioChannelLayout=" + stream.getAudioChannelLayout()
				+ ", sampleRate=" + stream.getSampleRate() + "}";
	}

	private static Long ticks(Timestamp timestamp) {
		return timestamp == null ? null : timestamp.getTicks();
	}

	private static String clipBoundsDiagnostic(ClipInfo clip) {
		return "{tsRecordingStartPts=" + ticks(clip.getTsRecordingStartPts()) + ", tsRecordingEndPts="
				+ ticks(clip.getTsRecordingEndPts()) + ", duration=" + ticks(clip.getDuration()) + "} (90 kHz ticks)";
	}

	private static void force(Path path) throws IOException {
		try (FileChannel file = FileChannel.open(path, StandardOpenOption.WRITE)) {
			file.force(true);
		}
	}

	static void validateSize(Path stage, long maximumOutputBytes) throws IOException {
		long bytes = Files.size(stage);
		require(maximumOutputBytes > 0 && bytes > 0 && bytes <= maximumOutputBytes,
				"Final M2TS exceeds maximumOutputBytes or is empty: " + bytes + " > " + maximumOutputBytes);
	}
}
