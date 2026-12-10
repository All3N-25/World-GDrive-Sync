package net.aii3n.worldgdrivesync.session;

import java.io.IOException;
import java.nio.file.Path;

/** Updates a copied world's {@code level.dat} display name without pulling Minecraft types into {@code session/}. */
@FunctionalInterface
public interface SingleplayerLevelNameWriter {
	void writeLevelName(Path worldFolder, String levelName) throws IOException;
}
