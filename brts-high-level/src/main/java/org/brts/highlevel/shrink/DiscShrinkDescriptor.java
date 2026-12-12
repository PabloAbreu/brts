/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-high-level/src/main/java/org/brts/highlevel/shrink/DiscShrinkDescriptor.java' is part of BRTS.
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Optional global and per-playlist language preferences for disc shrinking. */
@Getter
@Setter
@NoArgsConstructor
public class DiscShrinkDescriptor {

	/** Null retains all audio tracks; otherwise contains ISO 639-2 language codes. */
	private List<String> audioLanguages;

	/** Null retains all subtitle tracks; otherwise contains ISO 639-2 language codes. */
	private List<String> subtitleLanguages;

	/** Optional preferences keyed by five-digit playlist ID; null fields inherit the global preference. */
	private Map<String, PlaylistPreferences> playlists;

	/** Ordered global audio downgrade rules; null or empty leaves audio unchanged. */
	private List<AudioDowngradeRule> audioDowngradeRules;

	/** Predicates are optional wildcards; target is an AudioDownconversion enum name. */
	@Getter
	@Setter
	@NoArgsConstructor
	public static class AudioDowngradeRule {
		@JsonDeserialize(using = StrictStringDeserializer.class)
		private String audioType;

		@JsonDeserialize(using = LanguagesDeserializer.class)
		private List<String> languages;

		@JsonDeserialize(using = StrictStringDeserializer.class)
		private String target;

		@JsonAnySetter
		public void rejectUnknownKey(String key, Object value) {
			throw new IllegalArgumentException("Unknown audio downgrade rule key: " + key);
		}
	}

	/** Avoid Jackson's default number/boolean-to-string coercion in rule keys. */
	public static class StrictStringDeserializer extends JsonDeserializer<String> {
		@Override
		public String deserialize(JsonParser parser, DeserializationContext context) throws IOException {
			if (!parser.hasToken(JsonToken.VALUE_STRING)) {
				return (String) context.handleUnexpectedToken(String.class, parser);
			}
			return parser.getText();
		}
	}

	/** Accept one string or an array of strings, without coercing other JSON values. */
	public static class LanguagesDeserializer extends JsonDeserializer<List<String>> {
		@Override
		public List<String> deserialize(JsonParser parser, DeserializationContext context) throws IOException {
			if (parser.hasToken(JsonToken.VALUE_STRING)) {
				return List.of(parser.getText());
			}
			if (!parser.hasToken(JsonToken.START_ARRAY)) {
				return context.reportInputMismatch(List.class, "languages must be a string or an array of strings");
			}
			List<String> values = new ArrayList<>();
			while (parser.nextToken() != JsonToken.END_ARRAY) {
				if (!parser.hasToken(JsonToken.VALUE_STRING)) {
					return context.reportInputMismatch(List.class, "languages array must contain only strings");
				}
				values.add(parser.getText());
			}
			return values;
		}
	}

	/**
	 * Language preferences for one playlist. Null fields inherit the corresponding global preference.
	 */
	@Getter
	@Setter
	@NoArgsConstructor
	public static class PlaylistPreferences {
		/**
		 * ISO 639-2 audio language codes to retain, or null to inherit the global preference. An empty list retains
		 * only tracks with unknown or undetermined language; those tracks are always retained.
		 */
		private List<String> audioLanguages;

		/**
		 * ISO 639-2 subtitle language codes to retain, or null to inherit the global preference. An empty list retains
		 * only tracks with unknown or undetermined language; those tracks are always retained.
		 */
		private List<String> subtitleLanguages;
	}
}
