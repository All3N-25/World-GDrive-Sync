package net.aii3n.worldgdrivesync;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LevelDatNameTest {
	@TempDir
	Path world;

	@Test
	void updatesLevelNameInCompressedLevelDatAndPreservesSiblingTags() throws IOException {
		CompoundTag player = new CompoundTag();
		player.putFloat("Health", 18.5f);
		CompoundTag data = new CompoundTag();
		data.putString("LevelName", "Original Shared World");
		data.putInt("GameType", 0);
		data.putLong("RandomSeed", 424242L);
		data.put("Player", player);
		CompoundTag root = new CompoundTag();
		root.put("Data", data);
		root.putInt("DataVersion", 4786);

		Path levelDat = world.resolve("level.dat");
		Path levelDatOld = world.resolve("level.dat_old");
		NbtIo.writeCompressed(root, levelDat);
		NbtIo.writeCompressed(root, levelDatOld);

		LevelDatName.write(world, "Original Shared World (Rev 3)");

		CompoundTag updated = NbtIo.readCompressed(levelDat, NbtAccounter.unlimitedHeap());
		assertEquals(4786, updated.getIntOr("DataVersion", -1));
		CompoundTag updatedData = updated.getCompoundOrEmpty("Data");
		assertEquals("Original Shared World (Rev 3)", updatedData.getStringOr("LevelName", ""));
		assertEquals(0, updatedData.getIntOr("GameType", -1));
		assertEquals(424242L, updatedData.getLongOr("RandomSeed", -1L));
		assertEquals(18.5f, updatedData.getCompoundOrEmpty("Player").getFloatOr("Health", 0f));
		assertFalse(Files.exists(levelDatOld), "level.dat_old should be removed so vanilla cannot fall back to the old name");
	}

	@Test
	void throwsIOExceptionWhenLevelDatIsMissing() {
		assertThrows(IOException.class, () -> LevelDatName.write(world, "Solo"));
	}

	@Test
	void throwsIOExceptionWhenLevelDatIsMalformedOrMissingDataCompound() throws IOException {
		Path levelDat = world.resolve("level.dat");
		Files.writeString(levelDat, "not gzipped nbt", StandardCharsets.UTF_8);
		assertThrows(IOException.class, () -> LevelDatName.write(world, "Solo"));

		CompoundTag withoutData = new CompoundTag();
		withoutData.putInt("DataVersion", 4786);
		NbtIo.writeCompressed(withoutData, levelDat);
		assertThrows(IOException.class, () -> LevelDatName.write(world, "Solo"));
	}
}
