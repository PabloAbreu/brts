/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/main/java/org/brts/common/utils/TsMuxerUtils.java' is part of BRTS.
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

package org.brts.common.utils;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.brts.common.mkv.SourceMediaInfo;
import org.brts.common.model.StreamCodingType;

import lombok.extern.slf4j.Slf4j;

@Slf4j
public class TsMuxerUtils {
	public static final String TSMUXER_BINARY = "tsmuxer.binary";
	private static final Pattern VERSION_BANNER = Pattern
			.compile("(?im)^tsMuxeR\\s+version\\s+(\\d+)\\.(\\d+)\\.(\\d+)(?=\\s|[-+.(]|$)");
	private static final long VERSION_TIMEOUT_MS = 5_000L;
	private static final Set<Path> VERIFIED_DEMUX_BINARIES = new HashSet<>();

	/** Verify the configured executable supports text-preserving MKV demux. */
	public static synchronized void requireVersion4OrLater(String binary) throws IOException {
		Path path = Path.of(binary).toAbsolutePath().normalize();
		if (VERIFIED_DEMUX_BINARIES.contains(path)) {
			return;
		}
		String requirement = "tsMuxeR 4.0.0 or later is required for MKV demux; check tsmuxer.binary (" + path + ")";
		Process process;
		try {
			process = new ProcessBuilder(path.toString(), "--help").start();
		} catch (IOException e) {
			throw new IOException(requirement + ": cannot start version check", e);
		}
		ProcessUtils.StringStreamGobbler stdout = new ProcessUtils.StringStreamGobbler(process.getInputStream());
		ProcessUtils.StringStreamGobbler stderr = new ProcessUtils.StringStreamGobbler(process.getErrorStream());
		stdout.setDaemon(true);
		stderr.setDaemon(true);
		stdout.start();
		stderr.start();
		try {
			if (!process.waitFor(VERSION_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
				process.destroyForcibly();
				throw new IOException(requirement + ": version check timed out");
			}
			stdout.join(VERSION_TIMEOUT_MS);
			stderr.join(VERSION_TIMEOUT_MS);
			if (stdout.isAlive() || stderr.isAlive()) {
				throw new IOException(requirement + ": version output could not be read");
			}
			if (process.exitValue() != 0) {
				throw new IOException(requirement + ": version check exited " + process.exitValue() + "; stderr: "
						+ stderr.getOutput());
			}
			Matcher matcher = VERSION_BANNER.matcher(stdout.getOutput());
			if (!matcher.find()) {
				throw new IOException(requirement + ": no valid version banner in stdout");
			}
			String major = matcher.group(1).replaceFirst("^0+(?!$)", "");
			if (major.length() == 1 && major.charAt(0) < '4') {
				throw new IOException(requirement + ": detected version " + matcher.group(1) + "." + matcher.group(2)
						+ "." + matcher.group(3));
			}
			VERIFIED_DEMUX_BINARIES.add(path);
		} catch (InterruptedException e) {
			process.destroyForcibly();
			Thread.currentThread().interrupt();
			throw new IOException(requirement + ": version check interrupted", e);
		}
	}

	public static String resolveTsMuxeRBinary() {
		String error = "";
		String tsmuxer = BrtsFileConfig.getInstance().getProperty(TSMUXER_BINARY);
		if (tsmuxer == null) {
			error += "Property 'tsmuxer.binary' is not set. Please set it to the path of the tsMuxeR CLI binary.";
			tsmuxer = ProcessUtils.findFullPath("tsMuxeR");
		}
		if (tsmuxer == null) {
			error += " tsMuxeR binary not found in system PATH either.";
			throw new IllegalStateException(error);
		}
		File tsmuxerFile = new File(tsmuxer);
		if (!tsmuxerFile.exists() || !tsmuxerFile.isFile() || !tsmuxerFile.canExecute()) {
			throw new IllegalStateException(
					"Invalid tsMuxeR binary path: " + tsmuxer + ". Please ensure the file exists and is executable.");
		}
		return tsmuxer;
	}

	public static boolean isTsMuxeRAvailable() {
		try {
			resolveTsMuxeRBinary();
			return true;
		} catch (IllegalStateException e) {
			log.warn("tsMuxeR binary not available: {}", e.getMessage());
			return false;
		}
	}

	public static String translateCodecToTsMuxer(int streamTypeByte) {
		StreamCodingType type = StreamCodingType.fromByte(streamTypeByte, false);
		if (type != null) {
			switch (type) {
			case H264_AVC:
				return "V_MPEG4/ISO/AVC";
			case H265_HEVC:
				return "V_MPEG4/ISO/HEVC";
			case DOLBY_AC3, DOLBY_AC3_PLUS:
				return "A_AC3";
			case PRESENTATION_GRAPHICS:
				return "S_HDMV/PGS";
			default:
				break;
			}
		}
		if (streamTypeByte == 0x06) { // AC-3 in plain MPEG-TS
			return "A_AC3";
		}
		throw new IllegalArgumentException(String.format("Unsupported stream type byte: 0x%02X", streamTypeByte));
	}

	public static String tsmuxerCodecFor(SourceMediaInfo.SourceTrack track) {
		StreamCodingType codingType = track.getCodingType();
		if (codingType == null) {
			return "A_LPCM";
		}
		return switch (codingType) {
		case H264_AVC -> "V_MPEG4/ISO/AVC";
		case H265_HEVC -> "V_MPEGH/ISO/HEVC";
		case MPEG2_VIDEO -> "V_MPEG-2";
		case VC1 -> "V_MS/VFW/WVC1";
		case DOLBY_AC3 -> "A_AC3";
		case DOLBY_AC3_PLUS -> "A_AC3";
		case DOLBY_TRUEHD -> "A_AC3";
		case DTS, DTS_HD, DTS_HD_MASTER_AUDIO, DTS_EXPRESS -> "A_DTS";
		case LPCM -> "A_LPCM";
		case PRESENTATION_GRAPHICS -> "S_HDMV/PGS";
		case TEXT_SUBTITLE -> tsmuxerTextCodec(track.getSubtitleFormat());
		case INTERACTIVE_GRAPHICS -> "S_HDMV/IGS";
		};
	}

	public static String tsmuxerTextCodec(String subtitleFormat) {
		if (subtitleFormat == null) {
			return "S_TEXT/UTF8";
		}
		return switch (subtitleFormat.toUpperCase()) {
		case "ASS" -> "S_TEXT/ASS";
		case "SSA" -> "S_TEXT/SSA";
		default -> "S_TEXT/UTF8";
		};
	}

}
