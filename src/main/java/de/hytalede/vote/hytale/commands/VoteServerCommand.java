package de.hytalede.vote.hytale.commands;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractPlayerCommand;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import de.hytalede.vote.hytale.VotePlugin;

import java.util.Objects;

/**
 * Opens the Vote UI.
 *
 * <p>Command name is configurable via config.json ("command" field, default "vote").</p>
 */
public final class VoteServerCommand extends AbstractPlayerCommand {
	private final VotePlugin plugin;

	public VoteServerCommand(VotePlugin plugin, String commandName) {
		super(commandName != null && !commandName.isBlank() ? commandName.trim() : "vote", "Open vote UI.");
		this.plugin = Objects.requireNonNull(plugin, "plugin");
		this.setAllowsExtraArguments(true);
		this.requireNoPermission();
	}

	@Override
	protected void execute(CommandContext context, Store<EntityStore> store, Ref<EntityStore> ref, PlayerRef playerRef, World world) {
		plugin.openVoteUi(ref, store);
	}
}
