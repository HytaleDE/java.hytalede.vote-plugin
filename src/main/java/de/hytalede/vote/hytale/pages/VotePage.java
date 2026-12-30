package de.hytalede.vote.hytale.pages;

import com.hypixel.hytale.codec.Codec;
import com.hypixel.hytale.codec.KeyedCodec;
import com.hypixel.hytale.codec.builder.BuilderCodec;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.protocol.packets.interface_.CustomPageLifetime;
import com.hypixel.hytale.protocol.packets.interface_.CustomUIEventBindingType;
import com.hypixel.hytale.server.core.entity.entities.player.pages.InteractiveCustomUIPage;
import com.hypixel.hytale.server.core.ui.builder.EventData;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.ui.builder.UIEventBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import de.hytalede.vote.hytale.VotePlugin;

import java.util.Objects;

public final class VotePage extends InteractiveCustomUIPage<VotePage.ViewData> {
	private static final String UI_DOCUMENT = "Pages/HytaleDE_VoteServer.ui";

	private static final BuilderCodec<ViewData> CODEC = BuilderCodec.builder(ViewData.class, ViewData::new)
			.append(new KeyedCodec<>("Action", Codec.STRING), (d, v) -> d.action = v, d -> d.action).add()
			.build();

	private final VotePlugin plugin;
	private final VotePlugin.VoteSnapshot snapshot;

	public VotePage(PlayerRef playerRef, VotePlugin plugin, VotePlugin.VoteSnapshot snapshot) {
		super(playerRef, CustomPageLifetime.CanDismiss, CODEC);
		this.plugin = Objects.requireNonNull(plugin, "plugin");
		this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
	}

	@Override
	public void build(Ref<EntityStore> ref, UICommandBuilder commandBuilder, UIEventBuilder eventBuilder, Store<EntityStore> store) {
		commandBuilder.append(UI_DOCUMENT);

		// Reset.
		commandBuilder.set("#HintLabel.Text", "");
		commandBuilder.set("#CheckButton.Text", "Voten");
		commandBuilder.set("#CheckButton.Disabled", false);

		plugin.applySnapshotToUi(commandBuilder, snapshot);

		// Bindings.
		eventBuilder.addEventBinding(CustomUIEventBindingType.Activating, "#CheckButton", EventData.of("Action", "Primary"), false);
		eventBuilder.addEventBinding(CustomUIEventBindingType.Activating, "#RewardsButton", EventData.of("Action", "OpenRewards"), false);
		eventBuilder.addEventBinding(CustomUIEventBindingType.Activating, "#LeaderboardButton", EventData.of("Action", "OpenLeaderboard"), false);
	}

	@Override
	public void handleDataEvent(Ref<EntityStore> ref, Store<EntityStore> store, ViewData data) {
		if (data == null || data.action == null) return;
		try {
			plugin.getLogger().at(java.util.logging.Level.INFO).log("[vote] ui action=%s", data.action);
		} catch (Throwable ignored) {
		}
		switch (data.action) {
			case "Primary" -> plugin.onPrimaryAction(playerRef, ref, store, this);
			case "OpenRewards" -> plugin.onOpenRewards(playerRef, ref, store);
			case "OpenLeaderboard" -> plugin.onOpenLeaderboard(playerRef, ref, store);
		}
	}

	@Override
	public void onDismiss(Ref<EntityStore> ref, Store<EntityStore> store) {
		// If an API call is in-flight, prevent dismiss/ESC closing the flow.
		if (plugin.isBusy(playerRef)) {
			plugin.reopenVoteUi(ref, store);
			return;
		}
		// Stop cooldown ticker and unregister page
		if (playerRef != null && playerRef.getUuid() != null) {
			plugin.unregisterPage(playerRef.getUuid());
		}
	}

	/**
	 * Public wrapper so the plugin can update the UI without accessing protected methods.
	 */
	public void pushUpdate(UICommandBuilder cb) {
		sendUpdate(cb, false);
	}

	public static final class ViewData {
		public String action;
	}
}
