package net.aii3n.worldgdrivesync.client.screen;

import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

final class AlertScreens {
	private AlertScreens() {
	}

	static AlertScreen mandatoryContinue(Runnable onContinue, Component title, Component message) {
		return new AlertScreen(onContinue, title, message, CommonComponents.GUI_CONTINUE, false);
	}

	static AlertScreen back(Runnable onBack, Component title, Component message) {
		return new AlertScreen(onBack, title, message, CommonComponents.GUI_BACK, true) {
			@Override
			public void onClose() {
				onBack.run();
			}
		};
	}
}
