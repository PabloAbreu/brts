/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-high-level/src/main/java/org/brts/highlevel/shrink/AudioDowngradeRuleResolver.java' is part of BRTS.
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

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.brts.common.model.StreamCodingType;
import org.brts.highlevel.shrink.DiscShrinkDescriptor.AudioDowngradeRule;
import org.brts.highlevel.shrink.DiscShrinkPlanner.Stream;
import org.brts.lowlevel.shrink.M2tsShrinkConfig.AudioDownconversion;

import lombok.extern.slf4j.Slf4j;

/** Validates global rules once and resolves them against retained inventory tracks. */
@Slf4j
public final class AudioDowngradeRuleResolver {
	private final List<Rule> rules;

	public AudioDowngradeRuleResolver(List<AudioDowngradeRule> source) {
		List<Rule> normalized = new ArrayList<>();
		if (source != null) {
			for (int i = 0; i < source.size(); i++) {
				Rule next = normalize(source.get(i), i);
				for (Rule earlier : normalized) {
					if (earlier.covers(next)) {
						throw new IllegalArgumentException("audioDowngradeRules[" + i + "] " + next.keys()
								+ " is structurally shadowed by audioDowngradeRules[" + earlier.index() + "] "
								+ earlier.keys());
					}
				}
				normalized.add(next);
			}
		}
		rules = List.copyOf(normalized);
	}

	/** Returns the first applicable target, or null when the retained track is unchanged. */
	public AudioDownconversion resolve(String clipId, Stream stream) {
		String language = stream.language() == null || stream.language().isBlank() ? "und"
				: stream.language().trim().toLowerCase(Locale.ROOT);
		for (Rule rule : rules) {
			if (!rule.matches(stream.codingType(), language)) {
				continue;
			}
			String reason = inapplicableReason(stream, rule.target());
			if (reason == null) {
				log.debug("Clip {} PID {} rule {}: selected {}", clipId, stream.pid(), rule.index(), rule.target());
				return rule.target();
			}
			log.debug("Clip {} PID {} rule {}: {}", clipId, stream.pid(), rule.index(), reason);
		}
		log.debug("Clip {} PID {}: no applicable audio downgrade rule", clipId, stream.pid());
		return null;
	}

	private static String inapplicableReason(Stream stream, AudioDownconversion target) {
		StreamCodingType type = stream.codingType();
		if (type == null || !type.isAudio()) {
			return "source audio codec is unknown";
		}
		if (target == AudioDownconversion.DTS) {
			return type == StreamCodingType.DTS_HD || type == StreamCodingType.DTS_HD_MASTER_AUDIO ? null
					: "DTS core extraction requires DTS-HD HRA/MA";
		}
		// TrueHD inventories can report five full-bandwidth channels with LFE not counted separately.
		if (type == StreamCodingType.DOLBY_TRUEHD && target == AudioDownconversion.AC3_640_KBPS_5_1
				&& Integer.valueOf(5).equals(stream.channels())) {
			return null;
		}
		if (stream.channels() == null || stream.channels() < target.getChannels()) {
			return "source channel count is unknown or insufficient for " + target;
		}
		if (type == StreamCodingType.DOLBY_AC3) {
			if (target == AudioDownconversion.AC3_640_KBPS_5_1) {
				return "AC-3 to AC-3 640 is not a downgrade";
			}
			if (stream.declaredBitrateKbps() == null || stream.declaredBitrateKbps() <= 192) {
				return "AC-3 source bitrate is unknown or not above 192 kbps";
			}
		}
		return null;
	}

	private static Rule normalize(AudioDowngradeRule source, int index) {
		String prefix = "audioDowngradeRules[" + index + "]";
		if (source == null) {
			throw new IllegalArgumentException(prefix + " must be an object");
		}
		String type = source.getAudioType();
		if (type == null || type.equalsIgnoreCase("all") || type.equals("*")) {
			type = null;
		} else {
			type = type.toUpperCase(Locale.ROOT);
			if (!Set.of("DTS-HD", "DTS", "TRUEHD", "E-AC-3", "AC-3").contains(type)) {
				throw new IllegalArgumentException(prefix + ".audioType has invalid value: " + source.getAudioType());
			}
		}
		Set<String> languages = null;
		if (source.getLanguages() != null) {
			if (source.getLanguages().isEmpty()) {
				throw new IllegalArgumentException(prefix + ".languages must not be empty");
			}
			languages = new LinkedHashSet<>();
			for (String language : source.getLanguages()) {
				if (language == null || !(language.matches("(?i)[a-z]{3}") || language.equals("*"))) {
					throw new IllegalArgumentException(prefix + ".languages contains invalid language: " + language);
				}
				languages.add(language.toLowerCase(Locale.ROOT));
			}
			if (languages.contains("*") || languages.contains("all")) {
				if (languages.size() != 1 || source.getLanguages().size() != 1) {
					throw new IllegalArgumentException(
							prefix + ".languages wildcard cannot be mixed with other values");
				}
				languages = null;
			} else {
				languages = Set.copyOf(languages);
			}
		}
		AudioDownconversion target;
		try {
			target = AudioDownconversion.valueOf(source.getTarget());
		} catch (IllegalArgumentException | NullPointerException e) {
			throw new IllegalArgumentException(
					prefix + ".target must be a valid AudioDownconversion: " + source.getTarget(), e);
		}
		return new Rule(index, type, languages, target);
	}

	private record Rule(int index, String type, Set<String> languages, AudioDownconversion target) {
		boolean covers(Rule other) {
			return (type == null || type.equals(other.type))
					&& (languages == null || other.languages != null && languages.containsAll(other.languages));
		}

		boolean matches(StreamCodingType coding, String language) {
			boolean typeMatches = type == null || switch (type) {
			case "DTS-HD" -> coding == StreamCodingType.DTS_HD || coding == StreamCodingType.DTS_HD_MASTER_AUDIO;
			case "DTS" -> coding == StreamCodingType.DTS;
			case "TRUEHD" -> coding == StreamCodingType.DOLBY_TRUEHD;
			case "E-AC-3" -> coding == StreamCodingType.DOLBY_AC3_PLUS;
			case "AC-3" -> coding == StreamCodingType.DOLBY_AC3;
			default -> false;
			};
			return typeMatches && (languages == null || languages.contains(language));
		}

		String keys() {
			return "{audioType=" + (type == null ? "*" : type) + ", languages="
					+ (languages == null ? "*" : languages.stream().sorted().toList()) + "}";
		}
	}
}
