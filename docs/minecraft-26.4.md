# Minecraft 26.4 integration notes

What the decompiled 26.4 sources say that memory of 1.21.x gets wrong (and what 26.4 changed from 26.3). The mod uses Mojang names directly (26.x is unobfuscated). Check a class against the sources before using it: `./gradlew genSources` writes them under `.gradle/loom-cache/minecraftMaven/net/minecraft/minecraft-{common,clientOnly}-*/26.4/*-sources.jar`.

## Renamed or removed APIs

| 1.21.x / 26.3 | 26.4 |
|---|---|
| `minecraft.setScreen(s)` / `minecraft.screen` | `minecraft.gui.setScreen(s)` / `minecraft.gui.screen()` |
| `render(GuiGraphics, …)` / 26.3 `extractRenderState(GuiGraphicsExtractor, int mouseX, int mouseY, float a)` | `extractRenderState(GuiGraphicsExtractor)` (read cursor via `graphics.mouseX()` / `graphics.mouseY()`) |
| `renderBackground(…)` / 26.3 `extractBackground(GuiGraphicsExtractor, …)` | `extractBackground(GuiGraphicsExtractor)` |
| `GuiGraphics.drawString` / `drawCenteredString` | `GuiGraphicsExtractor.text(…)` / `centeredText(…)`, `fill(x0, y0, x1, y1, argb)` |
| `ObjectSelectionList.Entry.render(…)` / 26.3 `extractContent(GuiGraphicsExtractor, mouseX, mouseY, hovered, a)` | `Entry.extractContent(GuiGraphicsExtractor, boolean hovered)`, geometry from `getContentX()/Y()/Width()/Height()` |
| Fabric `Screens.getButtons(screen)` | `Screens.getWidgets(screen)` |
| Fabric `ScreenEvents.beforeRender/afterRender` / 26.3 `beforeExtract/afterExtract(..., mouseX, mouseY, tickDelta)` | `ScreenEvents.beforeExtract/afterExtract` with `(Screen, GuiGraphicsExtractor)` |
| `Util.getPlatform().openUri(uri)` | removed: `com.mojang.blaze3d.Blaze3D.openUri(URI)` (client only) |
| `EditBox.setFilter` | removed: validate in `setResponder(Consumer<String>)` |
| key/mouse handlers taking ints | `keyPressed(KeyEvent)`, `mouseClicked(MouseButtonEvent, boolean doubleClick)` |
| `ResourceLocation` | `net.minecraft.resources.Identifier` |

`Screen.screenExecutor` runs a task on the client thread only while that screen is still showing, so it's the safe way to post an async result back to a screen.

## Verified 26.4 signatures (NBT, world storage, UI)

- **`NbtIo`**:
  - `readCompressed(Path file, NbtAccounter accounter)` / `readCompressed(InputStream in, NbtAccounter accounter)` (e.g. `NbtAccounter.unlimitedHeap()` or `NbtAccounter.defaultQuota()`).
  - `writeCompressed(CompoundTag tag, Path file)` / `writeCompressed(CompoundTag tag, OutputStream out)`.
- **`CompoundTag`**: `Optional<CompoundTag> getCompound(String name)` (and `CompoundTag getCompoundOrEmpty(String name)`), `void putString(String name, String value)`.
- **`LevelStorageSource`**: `Path getBaseDir()`, `Path getLevelPath(String levelId)`, `static LevelStorageSource createDefault(Path path)`.
- **`SelectWorldScreen`**: `public SelectWorldScreen(Screen lastScreen)` (reads `minecraft.getLevelSource()`).
- **`EditBox`**: constructors `(Font, Component)`, `(Font, int width, int height, Component)`, `(Font, int x, int y, int width, int height, Component)`, `(Font, int x, int y, int width, int height, @Nullable EditBox oldBox, Component)`; methods `setResponder(Consumer<String>)`, `setValue(String)`, `getValue()`, `setMaxLength(int)`, `setHint(Component)`.

## World lifecycle gotchas

- **Opening a world outside `saves/`** needs no mixin: `new WorldOpenFlows(mc, LevelStorageSource.createDefault(sharedsavesDir)).openWorld(levelId, onCancel)`. The integrated server then saves into that folder. See `SharedWorldLauncher`.
- **Save-and-quit** (`Minecraft.disconnectFromWorld`) blocks the client thread until the integrated server has fully stopped, then shows the title screen. After `ServerLifecycleEvents.SERVER_STOPPED` the world folder is complete and unlocked.
- **Closing the window or a crash** gives no chance to upload. That's why the Local Copy record carries a session marker, set on Play and cleared only after a successful final upload.
- **Saving while hosting:** `server.saveEverything(true, true, true)` must run on the server thread (`server.submit`), and flushes `region/`, `entities/`, `data/`, and `level.dat` synchronously, while `PoiManager` (`SectionStorage.flushAll()`) queues `poi/*.mca` writes onto its background `IOWorker` without joining. Call `((SectionStorageAccessor) level.getPoiManager()).wgds$simpleRegionStorage().synchronize(true).join()` for every `ServerLevel` on that same thread. To avoid freezing the server thread for a full-world copy, periodic uploads use a two-pass snapshot (`WhileHosted.twoPassCopier`): Pass 1 copies the live folder off-thread and records `(size, mtime)`, then Pass 2 flushes on the server thread and delta-syncs only files that are new, changed, deleted, or modified within/after `pass1Start - 2s` (catching any region file touched mid-Pass-1).
- **`session.lock`** is held with a `FileLock` while the world is open. Always leave it out of copies and zips.
- **Cancelled 26.4 FileFixer upgrades (accepted limit):** `WorldOpenFlows.openWorld` may upgrade chunk/level data in `sharedsaves/<worldId>` before showing Minecraft's `"Join Now?"` confirmation. If the player cancels there, `leaveWithoutPlaying` clears `sessionStartedAt` and releases the Lock while leaving the upgraded files in `sharedsaves/<worldId>` (avoiding expensive multi-hundred-MB pre-launch disk snapshots). Cloud Drive still keeps the prior un-upgraded Revision: a newer Revision from another player overwrites the local copy normally, and otherwise the next Host session uploads the upgraded world as the next Revision (downgrading locally below 26.4 is not supported).

## Threads and timers

- Network I/O never runs in a tick handler or on the render thread. Hand it to the mod's own executors. Heartbeats have a dedicated thread so a long upload can't starve them.
- Timers compare wall-clock time, not tick counts: the integrated server pauses while the pause menu is open.

## Unverified in game

Essential replaces the vanilla main menu. The Shared Worlds button comes from Fabric's `ScreenEvents.AFTER_INIT` on `TitleScreen` (`TitleScreenButton`); check that it still shows with Essential installed.
