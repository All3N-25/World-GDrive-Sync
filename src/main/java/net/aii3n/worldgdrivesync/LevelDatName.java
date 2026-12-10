package net.aii3n.worldgdrivesync;

import net.aii3n.worldgdrivesync.io.AtomicFile;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Updates {@code Data.LevelName} inside a world's {@code level.dat}. */
public final class LevelDatName {
	private LevelDatName() {
	}

	/**
	 * Reads {@code worldFolder/level.dat}, sets {@code Data.LevelName} to {@code levelName},
	 * atomically rewrites {@code level.dat}, and removes {@code level.dat_old} if present so vanilla
	 * does not fall back to the previous name.
	 */
	public static void write(Path worldFolder, String levelName) throws IOException {
		Path levelDat = worldFolder.resolve("level.dat");
		if (!Files.isRegularFile(levelDat)) {
			throw new IOException("Missing level.dat in " + worldFolder);
		}
		CompoundTag root;
		try {
			root = NbtIo.readCompressed(levelDat, NbtAccounter.unlimitedHeap());
		} catch (RuntimeException e) {
			throw new IOException("Malformed level.dat in " + worldFolder, e);
		}
		CompoundTag data = root.getCompound("Data")
				.orElseThrow(() -> new IOException("level.dat is missing Data compound in " + worldFolder));
		data.putString("LevelName", levelName);
		AtomicFile.writeBytes(levelDat, out -> NbtIo.writeCompressed(root, out));
		Files.deleteIfExists(worldFolder.resolve("level.dat_old"));
	}
}
