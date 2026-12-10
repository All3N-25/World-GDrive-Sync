package net.aii3n.worldgdrivesync.session;

import java.nio.file.Path;

/**
 * The detached singleplayer world produced by copying a Shared World.
 *
 * @param folder    the new folder inside the player's singleplayer directory
 * @param levelName the world name written into {@code level.dat}
 */
public record SingleplayerCopy(Path folder, String levelName) {
}
