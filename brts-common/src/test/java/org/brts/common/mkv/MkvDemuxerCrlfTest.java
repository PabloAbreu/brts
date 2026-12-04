/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-common/src/test/java/org/brts/common/mkv/MkvDemuxerCrlfTest.java' is part of BRTS.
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

package org.brts.common.mkv;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class MkvDemuxerCrlfTest {
	@Test
	void normalizesMixedLineEndingsAcrossWrites() throws Exception {
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		try (MkvDemuxer.CrlfOutputStream stream = new MkvDemuxer.CrlfOutputStream(buffer)) {
			stream.write("é\r".getBytes(StandardCharsets.UTF_8));
			stream.flush();
			stream.write("\nline\nnext\rlast\\Ntext\r\r\n".getBytes(StandardCharsets.UTF_8));
		}
		assertThat(buffer.toString(StandardCharsets.UTF_8)).isEqualTo("é\r\nline\r\nnext\r\nlast\\Ntext\r\n\r\n");
	}
}
