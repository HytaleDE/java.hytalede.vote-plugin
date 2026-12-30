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
import java.util.UUID;

public final class RewardsPage extends InteractiveCustomUIPage<RewardsPage.ViewData> {
	private static final String UI_DOCUMENT = "Pages/HytaleDE_VoteRewards.ui";

	private static final BuilderCodec<ViewData> CODEC = BuilderCodec.builder(ViewData.class, ViewData::new)
			.append(new KeyedCodec<>("Action", Codec.STRING), (d, v) -> d.action = v, d -> d.action).add()
			.build();

	private final VotePlugin plugin;
	private final UUID playerUuid;

	public RewardsPage(PlayerRef playerRef, VotePlugin plugin) {
		super(playerRef, CustomPageLifetime.CanDismiss, CODEC);
		this.plugin = Objects.requireNonNull(plugin, "plugin");
		this.playerUuid = playerRef != null ? playerRef.getUuid() : null;
	}

	@Override
	public void build(Ref<EntityStore> ref, UICommandBuilder commandBuilder, UIEventBuilder eventBuilder, Store<EntityStore> store) {
		commandBuilder.append(UI_DOCUMENT);

		// Populate the timeline with current player data.
		plugin.populateRewardsTimeline(commandBuilder, playerUuid);

		// Bindings.
		eventBuilder.addEventBinding(CustomUIEventBindingType.Activating, "#BackButton", EventData.of("Action", "Back"), false);
	}

	@Override
	public void handleDataEvent(Ref<EntityStore> ref, Store<EntityStore> store, ViewData data) {
		if (data == null || data.action == null) return;
		switch (data.action) {
			case "Back" -> plugin.openVoteUi(ref, store);
		}
	}

	@Override
	public void onDismiss(Ref<EntityStore> ref, Store<EntityStore> store) {
		// Nothing special needed — the page simply closes.
	}

	public static final class ViewData {
		public String action;
	}
}
