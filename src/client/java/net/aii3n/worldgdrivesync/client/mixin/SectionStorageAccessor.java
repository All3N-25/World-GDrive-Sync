package net.aii3n.worldgdrivesync.client.mixin;

import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes {@code SectionStorage.simpleRegionStorage} so periodic uploads can flush POI writes synchronously. */
@Mixin(SectionStorage.class)
public interface SectionStorageAccessor {
	@Accessor("simpleRegionStorage")
	SimpleRegionStorage wgds$simpleRegionStorage();
}
