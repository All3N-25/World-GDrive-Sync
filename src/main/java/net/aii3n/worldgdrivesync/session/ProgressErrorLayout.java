package net.aii3n.worldgdrivesync.session;

/**
 * Pure-Java vertical placement for a progress screen's failure state so long wrapped errors never
 * overlap the centered title above or the Back button below.
 */
public record ProgressErrorLayout(int errorY, int buttonY) {
	private static final int ERROR_PADDING_ABOVE = 16;
	private static final int ERROR_PADDING_BELOW = 16;
	private static final int BUTTON_HEIGHT = 20;
	private static final int BOTTOM_MARGIN = 28;

	public static ProgressErrorLayout place(int screenHeight, int errorHeight) {
		int titleY = Math.max(24, screenHeight / 2 - 40);
		int defaultButtonY = screenHeight / 2 + 40;
		int maxButtonY = Math.max(titleY + ERROR_PADDING_ABOVE + BUTTON_HEIGHT, screenHeight - BOTTOM_MARGIN);
		int preferredErrorY = screenHeight / 2 - 10;
		int maxErrorY = Math.max(titleY + ERROR_PADDING_ABOVE, maxButtonY - ERROR_PADDING_BELOW - errorHeight);
		int errorY = Math.min(preferredErrorY, maxErrorY);
		int buttonY = Math.min(maxButtonY, Math.max(defaultButtonY, errorY + errorHeight + ERROR_PADDING_BELOW));
		return new ProgressErrorLayout(errorY, buttonY);
	}
}
