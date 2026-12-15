package net.aii3n.worldgdrivesync.client;

import com.mojang.blaze3d.Blaze3D;
import net.aii3n.worldgdrivesync.WorldGDriveSync;
import net.aii3n.worldgdrivesync.google.GoogleAccount;
import net.aii3n.worldgdrivesync.google.GoogleEndpoints;
import net.aii3n.worldgdrivesync.google.GoogleSignInCoordinator;
import net.aii3n.worldgdrivesync.google.OAuthClient;
import net.aii3n.worldgdrivesync.google.SignIn;
import net.fabricmc.loader.api.FabricLoader;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.CompletableFuture;

/**
 * The game's one connection to the shared Google account, plus the sign-in in progress (if any),
 * so the sign-in keeps going when the player leaves the settings screen.
 */
public final class GoogleConnection {
	private static @Nullable GoogleConnection instance;

	private final GoogleAccount account;
	private final GoogleSignInCoordinator signIn = new GoogleSignInCoordinator();

	private GoogleConnection(GoogleAccount account) {
		this.account = account;
	}

	static void init() {
		instance = new GoogleConnection(new GoogleAccount(
				FabricLoader.getInstance().getConfigDir().resolve(WorldGDriveSync.MOD_ID).resolve("google-token.json"),
				OAuthClient.BUILT_IN,
				GoogleEndpoints.GOOGLE));
	}

	public static GoogleConnection get() {
		if (instance == null) throw new IllegalStateException("GoogleConnection used before client init");
		return instance;
	}

	public GoogleAccount account() {
		return account;
	}

	/** True while the mod still has the placeholder OAuth client, so sign-in can't work. */
	public boolean isClientMissing() {
		return OAuthClient.BUILT_IN.isPlaceholder();
	}

	public @Nullable SignIn signInInProgress() {
		return signIn.inProgress();
	}

	/** Why the last sign-in failed, until the next attempt. */
	public @Nullable String lastError() {
		return signIn.lastError();
	}

	/** Starts signing in through the system browser; returns at once. */
	public SignIn startSignIn() {
		return signIn.start(
				() -> account.signIn(Blaze3D::openUri),
				SharedWorlds::resetAccountStateIfInitialized,
				cause -> WorldGDriveSync.LOGGER.warn("Google sign-in failed", cause));
	}

	public void cancelSignIn() {
		signIn.cancel();
	}

	public void disconnect() {
		signIn.clearError();
		CompletableFuture<Void> revoke = account.disconnect();
		SharedWorlds.resetAccountStateIfInitialized();
		revoke.exceptionally(error -> {
			WorldGDriveSync.LOGGER.warn("Couldn't fully disconnect the Google account", error);
			return null;
		});
	}
}
