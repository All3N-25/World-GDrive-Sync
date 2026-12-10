package net.aii3n.worldgdrivesync.client.screen;

import net.aii3n.worldgdrivesync.client.SharedWorlds;
import net.aii3n.worldgdrivesync.session.Backup;
import net.aii3n.worldgdrivesync.session.CopySource;
import net.aii3n.worldgdrivesync.session.CrashedSession;
import net.aii3n.worldgdrivesync.session.SharedWorld;
import net.aii3n.worldgdrivesync.session.SingleplayerCopyName;
import net.aii3n.worldgdrivesync.session.WorldStatus;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.CommonColors;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Unified Copy to Singleplayer screen: lists Local Pending Upload (when present), the Current Save,
 * and Backups newest first, with an editable singleplayer world name field.
 */
public class CopyToSingleplayerScreen extends Screen {
	private final Screen lastScreen;
	private final SharedWorld world;
	private final @Nullable String preselectedBackupId;
	private final HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this);

	private @Nullable SourceList list;
	private @Nullable EditBox nameBox;
	private @Nullable Button copyButton;
	private @Nullable LinearLayout footer;

	private @Nullable List<CopySource> sources;
	private @Nullable String loadError;
	private boolean loading;
	private @Nullable CopySource selectedSource;
	private @Nullable SingleplayerCopyName nameModel;
	private boolean updatingNameBox;

	public CopyToSingleplayerScreen(Screen lastScreen, SharedWorld world, @Nullable String preselectedBackupId) {
		super(Component.translatable("world-gdrive-sync.copy.title", world.name()));
		this.lastScreen = lastScreen;
		this.world = world;
		this.preselectedBackupId = preselectedBackupId;
	}

	@Override
	public void added() {
		if (loading || sources != null) return;
		loading = true;
		SharedWorlds.get().run(coordinator -> coordinator.copySources(world.id())).whenCompleteAsync((result, error) -> {
			loading = false;
			if (error != null) {
				loadError = SharedWorlds.describe(error);
			} else {
				sources = result;
				if (!result.isEmpty()) {
					selectedSource = pickInitialSource(result);
					nameModel = new SingleplayerCopyName(world.name(), selectedSource);
				}
			}
			rebuildWidgets();
		}, screenExecutor);
	}

	private CopySource pickInitialSource(List<CopySource> available) {
		if (preselectedBackupId != null) {
			for (CopySource source : available) {
				if (source instanceof CopySource.FromBackup from && from.backup().id().equals(preselectedBackupId)) {
					return source;
				}
			}
		}
		for (CopySource source : available) {
			if (source instanceof CopySource.CurrentSave) return source;
		}
		return available.getFirst();
	}

	@Override
	protected void init() {
		if (list != null && list.getSelected() != null) {
			selectedSource = list.getSelected().source;
		}
		layout.removeChildren();
		list = null;
		nameBox = null;

		layout.setHeaderHeight(33);
		layout.addTitleHeader(title, font);

		footer = layout.addToFooter(LinearLayout.vertical().spacing(4));
		footer.defaultCellSetting().alignHorizontallyCenter();
		footer.addChild(text(Component.translatable("world-gdrive-sync.copy.note.detached").withStyle(ChatFormatting.GRAY)));
		if (!(world.status() instanceof WorldStatus.Free)) {
			footer.addChild(text(Component.translatable("world-gdrive-sync.copy.note.locked").withStyle(ChatFormatting.GOLD)));
		}
		footer.addChild(new StringWidget(Component.translatable("world-gdrive-sync.copy.nameLabel"), font));
		nameBox = footer.addChild(new EditBox(font, 300, 20, Component.translatable("world-gdrive-sync.copy.nameLabel")));
		nameBox.setMaxLength(128);
		nameBox.setHint(Component.translatable("world-gdrive-sync.copy.nameHint"));
		if (nameModel != null) {
			updatingNameBox = true;
			try {
				nameBox.setValue(nameModel.currentName());
			} finally {
				updatingNameBox = false;
			}
		}
		nameBox.setEditable(nameModel != null);
		nameBox.setResponder(text -> {
			if (updatingNameBox || nameModel == null) return;
			nameModel.editName(text);
			updateCopyButton();
		});

		LinearLayout buttons = footer.addChild(LinearLayout.horizontal().spacing(8));
		copyButton = buttons.addChild(Button.builder(Component.translatable("world-gdrive-sync.copy.confirm"),
				b -> startCopy()).width(150).build());
		buttons.addChild(Button.builder(CommonComponents.GUI_CANCEL, b -> onClose()).width(150).build());

		footer.arrangeElements();
		layout.setFooterHeight(footer.getHeight() + 14);

		if (loadError != null) {
			layout.addToContents(text(Component.translatable("world-gdrive-sync.copy.loadFailed", loadError).withStyle(ChatFormatting.RED)));
		} else if (sources == null) {
			layout.addToContents(text(Component.translatable("world-gdrive-sync.sharedWorlds.loading")));
		} else if (sources.isEmpty()) {
			layout.addToContents(text(Component.translatable("world-gdrive-sync.copy.empty")));
		} else {
			list = layout.addToContents(new SourceList(minecraft, width, layout.getContentHeight(), layout.getHeaderHeight(),
					world, sources, this));
			list.select(selectedSource);
		}

		updateCopyButton();
		layout.arrangeElements();
		layout.visitWidgets(this::addRenderableWidget);
	}

	private MultiLineTextWidget text(Component message) {
		return new MultiLineTextWidget(message, font).setMaxWidth(320).setCentered(true);
	}

	@Override
	protected void repositionElements() {
		if (footer != null) {
			footer.arrangeElements();
			layout.setFooterHeight(footer.getHeight() + 14);
		}
		if (list != null) list.updateSize(width, layout);
		layout.arrangeElements();
	}

	void onSourceSelected(@Nullable CopySource source) {
		selectedSource = source;
		if (source != null && nameModel != null) {
			nameModel.selectSource(source);
			syncNameBoxFromModel();
		}
		updateCopyButton();
	}

	private void syncNameBoxFromModel() {
		if (nameBox == null || nameModel == null) return;
		if (nameBox.getValue().equals(nameModel.currentName())) return;
		updatingNameBox = true;
		try {
			nameBox.setValue(nameModel.currentName());
		} finally {
			updatingNameBox = false;
		}
	}

	private void updateCopyButton() {
		if (copyButton == null) return;
		CopySource current = list != null && list.getSelected() != null ? list.getSelected().source : null;
		copyButton.active = current != null && nameModel != null && nameModel.canSubmit();
	}

	private void startCopy() {
		CopySource source = list != null && list.getSelected() != null ? list.getSelected().source : null;
		if (source == null || nameModel == null || !nameModel.canSubmit()) return;
		minecraft.gui.setScreen(new CopyProgressScreen(lastScreen, this, world, source, nameModel.currentName()));
	}

	@Override
	public void onClose() {
		minecraft.gui.setScreen(lastScreen);
	}

	private static final class SourceList extends ObjectSelectionList<SourceList.Entry> {
		private final CopyToSingleplayerScreen screen;

		SourceList(Minecraft minecraft, int width, int height, int y, SharedWorld world, List<CopySource> sources,
				CopyToSingleplayerScreen screen) {
			super(minecraft, width, height, y, 36);
			this.screen = screen;
			for (CopySource source : sources) addEntry(new Entry(minecraft, world, source));
		}

		void select(@Nullable CopySource source) {
			if (source == null) return;
			children().stream().filter(entry -> Objects.equals(entry.source, source)).findFirst().ifPresent(this::setSelected);
		}

		@Override
		public void setSelected(@Nullable Entry selected) {
			super.setSelected(selected);
			screen.onSourceSelected(selected != null ? selected.source : null);
		}

		@Override
		public int getRowWidth() {
			return 300;
		}

		static final class Entry extends ObjectSelectionList.Entry<Entry> {
			private final Minecraft minecraft;
			private final SharedWorld world;
			final CopySource source;

			Entry(Minecraft minecraft, SharedWorld world, CopySource source) {
				this.minecraft = minecraft;
				this.world = world;
				this.source = source;
			}

			@Override
			public Component getNarration() {
				return Component.translatable("narrator.select", headline());
			}

			private Component headline() {
				return switch (source) {
					case CopySource.LocalPendingUpload local ->
							Component.translatable("world-gdrive-sync.copy.source.pendingUpload", local.revision());
					case CopySource.CurrentSave current ->
							Component.translatable("world-gdrive-sync.copy.source.currentSave", current.revision());
					case CopySource.FromBackup from -> {
						Backup backup = from.backup();
						yield Component.translatable("world-gdrive-sync.backups.entry", backup.revision(), BackupsScreen.when(backup.savedAt()));
					}
				};
			}

			private @Nullable Component detail() {
				return switch (source) {
					case CopySource.LocalPendingUpload local ->
							Component.translatable("world-gdrive-sync.copy.source.pendingUpload.detail").withStyle(ChatFormatting.GOLD);
					case CopySource.CurrentSave current ->
							Component.literal(BackupsScreen.when(world.savedAt())).withStyle(ChatFormatting.GRAY);
					case CopySource.FromBackup from -> {
						if (from.backup().unmerged().isEmpty()) yield null;
						CrashedSession session = from.backup().unmerged().get();
						yield Component.translatable("world-gdrive-sync.backups.unmerged",
								session.hostName(), BackupsScreen.WHEN.format(session.startedAt())).withStyle(ChatFormatting.GOLD);
					}
				};
			}

			@Override
			public void extractContent(GuiGraphicsExtractor graphics, boolean hovered) {
				int x = getContentX() + 3;
				int y = getContentY() + 1;
				graphics.text(minecraft.font, headline(), x, y, CommonColors.WHITE, false);
				Component detail = detail();
				if (detail != null) {
					graphics.text(minecraft.font, detail, x, y + 12, CommonColors.LIGHT_GRAY, false);
				}
			}
		}
	}
}
