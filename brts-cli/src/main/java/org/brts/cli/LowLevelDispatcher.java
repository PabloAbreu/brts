/*-
 * ===_LICENSE_BEGIN_===
 * BRTS — Blu-ray Tools Suite for authoring Blu-ray discs
 * This file 'brts-cli/src/main/java/org/brts/cli/LowLevelDispatcher.java' is part of BRTS.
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

package org.brts.cli;

import org.brts.cli.low.AudioConvertCli;
import org.brts.cli.low.BatchRunCli;
import org.brts.cli.low.BdjoCli;
import org.brts.cli.low.BrtsInfoCli;
import org.brts.cli.low.ChapterThumbnailsCli;
import org.brts.cli.low.ClipInfoCli;
import org.brts.cli.low.ClipRegenCli;
import org.brts.cli.low.DiscCli;
import org.brts.cli.low.IndexBdmvCli;
import org.brts.cli.low.M2tsCli;
import org.brts.cli.low.M2tsShrinkCli;
import org.brts.cli.low.MkvCli;
import org.brts.cli.low.MkvToPlaylistCli;
import org.brts.cli.low.Mp4Cli;
import org.brts.cli.low.MovieObjectsCli;
import org.brts.cli.low.NavSimulCli;
import org.brts.cli.low.PgsCli;
import org.brts.cli.low.PlaylistCli;
import org.brts.cli.low.PlaylistToMkvCli;
import org.brts.cli.low.RleConverterCli;
import org.brts.cli.low.TemplateCli;
import org.brts.cli.low.TitleMenuCli;
import org.brts.cli.low.VideoConvertCli;
import org.brts.cli.low.VideoGenCli;

/**
 * Dispatches low-level subcommands.
 */
public class LowLevelDispatcher {

	private static final LevelDispatcher dispatcher;

	static {
		dispatcher = new LevelDispatcher("low");
		dispatcher.register(new ClipInfoCli.Parse()).register(new ClipInfoCli.Write())
				.register(new M2tsShrinkCli.Shrink()).register(new ClipRegenCli.Regen())
				.register(new PlaylistCli.Parse()).register(new PlaylistCli.Write())
				.register(new PlaylistCli.FindPlaylist()).register(new IndexBdmvCli.Parse())
				.register(new IndexBdmvCli.Write()).register(new MovieObjectsCli.Parse())
				.register(new MovieObjectsCli.Write()).register(new BdjoCli.Parse()).register(new BdjoCli.Write())
				.register(new MkvCli.Info()).register(new MkvCli.Extract()).register(new Mp4Cli.Info())
				.register(new M2tsCli.Info()).register(new M2tsCli.Probe()).register(new M2tsCli.Extract())
				.register(new M2tsCli.Create()).register(new M2tsCli.Dump()).register(new M2tsCli.IgsDemux())
				.register(new M2tsCli.M2tsIgsMux()).register(new M2tsCli.IgsMux()).register(new PgsCli.Create())
				.register(new RleConverterCli.Convert()).register(new PlaylistToMkvCli.Extract())
				.register(new MkvToPlaylistCli.Convert()).register(new BrtsInfoCli.Info())
				.register(new NavSimulCli.Simul()).register(new DiscCli.Create()).register(new TitleMenuCli.Create())
				.register(new VideoGenCli.Generate()).register(new VideoConvertCli.Convert())
				.register(new AudioConvertCli.Convert()).register(new ChapterThumbnailsCli.Extract())
				.register(new TemplateCli.Render()).register(new BatchRunCli.Run());
	}

	public static LevelDispatcher getLevelDispatcher() {
		return dispatcher;
	}

	public static void main(String[] args) throws Exception {
		dispatcher.dispatch(args);
	}

}
