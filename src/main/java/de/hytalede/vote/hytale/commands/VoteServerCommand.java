package de.hytalede.vote.hytale.commands;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.basecommands.CommandBase;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import de.hytalede.vote.hytale.VotePlugin;

import java.util.Objects;

/**
 * Opens the Vote UI.
 *
 * <p>Command name is configurable via config.json ("command" field, default "vote").</p>
 */
public final class VoteServerCommand extends CommandBase {
	private final VotePlugin plugin;

	public VoteServerCommand(VotePlugin plugin, String commandName) {
		super(commandName != null && !commandName.isBlank() ? commandName.trim() : "vote", "Open vote UI.");
		this.plugin = Objects.requireNonNull(plugin, "plugin");
		this.setAllowsExtraArguments(true);
	}

	@Override
	protected void executeSync(CommandContext context) {
		if (!context.isPlayer()) {
			context.sendMessage(Message.raw("This command can only be used by players."));
			return;
		}
		Ref<EntityStore> senderRef = context.senderAsPlayerRef();
		if (senderRef == null || !senderRef.isValid()) {
			context.sendMessage(Message.raw("No world available."));
			return;
		}
		Store<EntityStore> senderStore = senderRef.getStore();
		World w = senderStore != null ? senderStore.getExternalData().getWorld() : null;
		if (w == null) {
			context.sendMessage(Message.raw("No world available."));
			return;
		}

		// Commands can run off-thread; ensure all world/entity/UI access happens on the world thread.
		w.execute(() -> {
			try {
				Ref<EntityStore> ref = senderRef;
				if (ref == null || !ref.isValid()) {
					context.sendMessage(Message.raw("This command can only be used by players."));
					return;
				}
				Store<EntityStore> store = senderStore != null ? senderStore : ref.getStore();
				plugin.openVoteUi(ref, store);
			} catch (Throwable t) {
				context.sendMessage(Message.raw("Command failed."));
			}
		});
	}

	@Override
	protected boolean canGeneratePermission() {
		return false;
	}
}
