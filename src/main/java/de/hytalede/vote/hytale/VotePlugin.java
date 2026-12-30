package de.hytalede.vote.hytale;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.HytaleServer;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.asset.type.item.config.Item;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.event.events.player.PlayerDisconnectEvent;
import com.hypixel.hytale.server.core.event.events.player.PlayerReadyEvent;
import com.hypixel.hytale.server.core.inventory.Inventory;
import com.hypixel.hytale.server.core.inventory.ItemStack;
import com.hypixel.hytale.server.core.inventory.container.ItemContainer;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.plugin.JavaPluginInit;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import de.hytalede.vote.hytale.commands.VoteServerCommand;
import de.hytalede.vote.hytale.pages.LeaderboardPage;
import de.hytalede.vote.hytale.pages.RewardsPage;
import de.hytalede.vote.hytale.pages.VotePage;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.awt.Color;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public final class VotePlugin extends JavaPlugin {
	private static final String DEFAULT_CONFIG_RESOURCE = "/config.json";
	private static final String DEFAULT_REWARDS_RESOURCE = "/rewards.json";

	private static final String CONFIG_FILENAME = "config.json";
	private static final String REWARDS_FILENAME = "rewards.json";
	private static final String STATE_FILENAME = "state.json";

	private static final ObjectMapper JSON = new ObjectMapper()
			.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

	private final Object lock = new Object();
	private Path configPath;
	private Path rewardsPath;
	private Path statePath;

	private volatile VoteConfig config = new VoteConfig();
	private volatile RewardsFile rewards = new RewardsFile();
	private volatile VoteStateFile state = new VoteStateFile();

	private final ConcurrentHashMap<UUID, Long> lastApiCheckMillis = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<UUID, Long> lastAuthChatNoticeMillis = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<UUID, BusyState> busyByUser = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<UUID, ScheduledFuture<?>> cooldownTickers = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<UUID, VotePage> openPages = new ConcurrentHashMap<>();

	private HttpClient httpClient;
	private ExecutorService apiExecutor;
	private ScheduledExecutorService cooldownScheduler;

	public VotePlugin(JavaPluginInit init) {
		super(Objects.requireNonNull(init, "init"));
	}

	@Override
	protected void setup() {
		this.configPath = getDataDirectory().resolve(CONFIG_FILENAME);
		this.rewardsPath = getDataDirectory().resolve(REWARDS_FILENAME);
		this.statePath = getDataDirectory().resolve(STATE_FILENAME);

		ensureDefault(configPath, DEFAULT_CONFIG_RESOURCE);
		ensureDefault(rewardsPath, DEFAULT_REWARDS_RESOURCE);

		loadAll();

		this.httpClient = HttpClient.newBuilder()
				.connectTimeout(java.time.Duration.ofSeconds(5))
				.build();
		this.apiExecutor = Executors.newFixedThreadPool(2, r -> {
			Thread t = new Thread(r, "vote-api");
			t.setDaemon(true);
			return t;
		});
		this.cooldownScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "vote-cooldown");
			t.setDaemon(true);
			return t;
		});

		String cmdName = config.command != null && !config.command.isBlank() ? config.command.trim() : "vote";
		this.getCommandRegistry().registerCommand(new VoteServerCommand(this, cmdName));
		getLogger().at(java.util.logging.Level.INFO).log("[vote] Registered command: /%s", cmdName);

		this.getEventRegistry().registerGlobal(PlayerReadyEvent.class, this::onPlayerReady);
		this.getEventRegistry().registerGlobal(PlayerDisconnectEvent.class, this::onDisconnect);

		getLogger().at(Level.INFO).log("[vote] loaded (cooldown=%ss joinPopup=%s)",
				String.valueOf(config.voteCooldownSeconds),
				String.valueOf(config.joinPopupEnabled));
	}

	@Override
	protected void shutdown() {
		saveState();
		lastApiCheckMillis.clear();
		lastAuthChatNoticeMillis.clear();
		// Stop all cooldown tickers
		cooldownTickers.values().forEach(f -> f.cancel(false));
		cooldownTickers.clear();
		openPages.clear();
		if (cooldownScheduler != null) {
			cooldownScheduler.shutdownNow();
			cooldownScheduler = null;
		}
		if (apiExecutor != null) {
			try {
				apiExecutor.shutdown();
				apiExecutor.awaitTermination(2, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} catch (Throwable ignored) {
			} finally {
				apiExecutor.shutdownNow();
				apiExecutor = null;
			}
		}
		httpClient = null;
	}

	public VoteConfig getConfig() {
		return config;
	}

	public void openVoteUi(Ref<EntityStore> ref, Store<EntityStore> store) {
		if (ref == null || store == null) return;
		PlayerRef pr = store.getComponent(ref, PlayerRef.getComponentType());
		Player player = store.getComponent(ref, Player.getComponentType());
		if (pr == null || pr.getUuid() == null || player == null) return;
		UUID uuid = pr.getUuid();

		// Safety: if the player crashed/disconnected mid-call before, don't keep them stuck "busy" forever.
		busyByUser.remove(uuid);

		VoteSnapshot snap = snapshotFor(uuid, pr.getUsername());
		VotePage page = new VotePage(pr, this, snap);

		// Open page first (triggers onDismiss on old page → unregisterPage).
		// Then register the new page so the old page's unregister doesn't remove the new one.
		player.getPageManager().openCustomPage(ref, store, page);
		registerPage(uuid, page);

		// Start cooldown ticker if on cooldown
		if (snap.remainingMs > 0 && !snap.authRequired) {
			startCooldownTicker(uuid);
		}

		// Kick off a fresh status check so the UI reflects the latest API state.
		// Reset rate-limiter so the open always triggers a fresh check.
		lastApiCheckMillis.remove(uuid);
		refreshStatusAsync(pr, ref, store, page, false, true);
	}

	public void reopenVoteUi(Ref<EntityStore> ref, Store<EntityStore> store) {
		// Used to prevent ESC-close during in-flight API calls.
		try {
			openVoteUi(ref, store);
		} catch (Throwable ignored) {
		}
	}

	/**
	 * Called when the player clicks "Belohnungen" in the vote UI.
	 * Opens the rewards timeline page.
	 */
	public void onOpenRewards(PlayerRef pr, Ref<EntityStore> ref, Store<EntityStore> store) {
		if (pr == null || pr.getUuid() == null || ref == null || store == null) return;
		UUID uuid = pr.getUuid();

		// Unregister the vote page (it's being replaced).
		unregisterPage(uuid);

		Player player = store.getComponent(ref, Player.getComponentType());
		if (player == null) return;

		RewardsPage page = new RewardsPage(pr, this);
		player.getPageManager().openCustomPage(ref, store, page);
	}

	public void onOpenLeaderboard(PlayerRef pr, Ref<EntityStore> ref, Store<EntityStore> store) {
		if (pr == null || pr.getUuid() == null || ref == null || store == null) return;
		UUID uuid = pr.getUuid();

		// Unregister vote page (being replaced) and stop the cooldown ticker.
		unregisterPage(uuid);

		Player player = store.getComponent(ref, Player.getComponentType());
		if (player == null) return;

		LeaderboardPage page = new LeaderboardPage(pr, this);
		player.getPageManager().openCustomPage(ref, store, page);
	}

	public void populateLeaderboardLoading(UICommandBuilder cb) {
		if (cb == null) return;
		cb.set("#LbInfoLabel.Text", "Lade Bestenliste...");
		applyLeaderboardRows(cb, List.of());
	}

	public void refreshLeaderboardAsync(PlayerRef pr, Ref<EntityStore> ref, Store<EntityStore> store, LeaderboardPage page) {
		if (pr == null || pr.getUuid() == null || ref == null || store == null || page == null) return;
		UUID uuid = pr.getUuid();
		VoteConfig cfg = config;
		URI uri = buildLeaderboardEndpoint(cfg);

		if (uri == null) {
			UICommandBuilder cb = new UICommandBuilder();
			cb.set("#LbInfoLabel.Text", "Config error: endpoint missing.");
			applyLeaderboardRows(cb, List.of());
			page.pushUpdate(cb);
			return;
		}

		logApiCall("leaderboard", uri, uuid);
		CompletableFuture
				.supplyAsync(() -> callVoteLeaderboardApi(uri, cfg, uuid), apiExecutor)
				.orTimeout(8, TimeUnit.SECONDS)
				.whenComplete((result, throwable) -> {
					World world = store.getExternalData().getWorld();
					if (world == null) return;
					world.execute(() -> {
						if (!ref.isValid()) return;
						UICommandBuilder cb = new UICommandBuilder();
						try {
							if (throwable != null) {
								cb.set("#LbInfoLabel.Text", "API-Fehler (bitte erneut versuchen).");
								applyLeaderboardRows(cb, List.of());
								page.pushUpdate(cb);
								getLogger().at(Level.WARNING).withCause(throwable).log("[vote] leaderboard API call failed (user=%s)", pr.getUsername());
								return;
							}

							if (result == null) {
								cb.set("#LbInfoLabel.Text", "API-Fehler (leere Antwort).");
								applyLeaderboardRows(cb, List.of());
								page.pushUpdate(cb);
								return;
							}

							if (result.httpStatus() != 200) {
								cb.set("#LbInfoLabel.Text", "HTTP " + result.httpStatus());
								applyLeaderboardRows(cb, List.of());
								page.pushUpdate(cb);
								return;
							}

							List<LeaderboardApiEntry> entries = result.entries() != null ? result.entries() : List.of();
							cb.set("#LbInfoLabel.Text", entries.isEmpty() ? "Noch keine Votes vorhanden." : "Top 10 Spieler");
							applyLeaderboardRows(cb, entries);
							page.pushUpdate(cb);
						} catch (Throwable t) {
							cb.set("#LbInfoLabel.Text", "Fehler beim Anzeigen der Bestenliste.");
							applyLeaderboardRows(cb, List.of());
							page.pushUpdate(cb);
							getLogger().at(Level.WARNING).withCause(t).log("[vote] applyLeaderboard failed");
						}
					});
				});
	}

	private static String leaderboardDisplayName(LeaderboardApiEntry entry) {
		if (entry == null) return "-";
		String name = entry.playerName != null ? entry.playerName.trim() : "";
		if (!name.isBlank()) return name;
		String fallback = entry.playerUuid != null ? entry.playerUuid.trim() : "";
		return fallback.isBlank() ? "-" : fallback;
	}

	private static void applyLeaderboardRows(UICommandBuilder cb, List<LeaderboardApiEntry> entries) {
		List<LeaderboardApiEntry> safeEntries = entries != null ? entries : List.of();
		for (int i = 1; i <= 10; i++) {
			LeaderboardApiEntry entry = i <= safeEntries.size() ? safeEntries.get(i - 1) : null;
			String id = "#Lb" + i;
			if (entry == null) {
				cb.set(id + "Rank.Text", "");
				cb.set(id + "Name.Text", "-");
				cb.set(id + "Votes.Text", "");
				continue;
			}
			int rank = Math.max(1, entry.rank());
			cb.set(id + "Rank.Text", "#" + rank);
			cb.set(id + "Name.Text", leaderboardDisplayName(entry));
			cb.set(id + "Votes.Text", String.valueOf(Math.max(0, entry.votes())));
		}
	}

	/**
	 * Populates the rewards timeline UI with daily streak tiers and milestones.
	 * Left column: 30 daily timeline rows (with item slots/icons).
	 * Right column: milestone rows (with item slots/icons).
	 */
	public void populateRewardsTimeline(UICommandBuilder cb, UUID uuid) {
		RewardsFile rf = rewards != null ? rewards : new RewardsFile();
		PlayerVoteState ps;
		synchronized (lock) {
			ps = uuid != null && state != null && state.players != null ? state.players.get(uuid.toString()) : null;
		}

		int currentStreak = displayStreakForRewardsTimeline(ps, utcToday());
		int totalVotes = ps != null ? ps.lastVotes : 0;
		Set<String> claimedMs = ps != null && ps.claimedMilestones != null ? ps.claimedMilestones : Set.of();

		List<List<Reward>> daily = rf.daily != null ? rf.daily : List.of();
		int maxDays = daily.size();
		int nextDailyDay = Math.min(maxDays, Math.max(1, currentStreak + 1));

		// Streak info label.
		cb.set("#StreakInfo.Text", "Dein Streak: Tag " + currentStreak + " / " + maxDays);

		// ----- Daily rewards timeline (30 rows, 6 preview slots each) -----
		for (int day = 1; day <= 30; day++) {
			String rowId = "#DayRow" + day;
			String labelId = "#Day" + day + "Label";
			if (day > maxDays) {
				cb.set(rowId + ".Visible", false);
				continue;
			}
			cb.set(rowId + ".Visible", true);

			List<Reward> tier = daily.get(day - 1);
			List<Reward> stacks = splitIntoStacks(tier, rf);

			boolean received = currentStreak > 0 && day <= currentStreak;
			boolean upcoming = day == nextDailyDay;

			int extraStacks = Math.max(0, stacks.size() - 6);
			String dayLabel = String.format("  Tag %-2d", day) + (extraStacks > 0 ? ("  (+" + extraStacks + ")") : "");
			cb.set(labelId + ".Text", dayLabel);
			// Keep day labels vertically centered and emphasize the next reward row.
			cb.set(labelId + ".Style.VerticalAlignment", "Center");
			cb.set(labelId + ".Style.FontSize", upcoming ? 15 : 13);
			cb.set(labelId + ".Style.RenderBold", upcoming);

			// Clear 6 preview slots first.
			for (int slot = 1; slot <= 6; slot++) {
				String iconId = "#Day" + day + "Slot" + slot + "Icon";
				String qtyId = "#Day" + day + "Slot" + slot + "Qty";
				String upcomingId = "#Day" + day + "Slot" + slot + "Upcoming";
				String pastId = "#Day" + day + "Slot" + slot + "Past";
				cb.set(iconId + ".Visible", false);
				cb.set(iconId + ".ItemId", "");
				cb.set(iconId + ".TooltipText", "");
				cb.set(iconId + ".TooltipTextSpans", Message.raw(""));
				cb.set(qtyId + ".Text", "");
				// Daily timeline highlighting:
				// next reward = light blue, already received = dark.
				cb.set(upcomingId + ".Visible", upcoming);
				cb.set(pastId + ".Visible", received);
			}

			// Fill up to 6 stacks as icon previews.
			int slot = 1;
			for (Reward r : stacks) {
				if (r == null || !"item".equalsIgnoreCase(r.type)) continue;
				if (r.itemId == null || r.itemId.isBlank()) continue;
				if (slot > 6) break;
				String itemId = r.itemId.trim();
				int amount = Math.max(1, r.amount);
				String iconId = "#Day" + day + "Slot" + slot + "Icon";
				String qtyId = "#Day" + day + "Slot" + slot + "Qty";
				cb.set(iconId + ".Visible", true);
				cb.set(iconId + ".ItemId", itemId);
				cb.set(qtyId + ".Text", amount > 1 ? String.valueOf(amount) : "");
				String displayName = displayRewardName(r, itemId);
				String tooltip = amount > 1 ? (displayName + "  ×" + amount) : displayName;
				cb.set(iconId + ".TooltipTextSpans", Message.raw(tooltip).bold(true).color(TOOLTIP_GOLD));
				slot++;
			}
		}

		// ----- Milestones (rows with 2 preview slots each) -----
		List<Milestone> milestones = rf.milestones != null ? rf.milestones : List.of();

		// Sort milestones by minVotes ascending.
		List<Milestone> sorted = new ArrayList<>(milestones);
		sorted.sort((a, b) -> Integer.compare(a != null ? a.minVotes : 0, b != null ? b.minVotes : 0));
		Milestone nextMilestoneDef = null;
		for (Milestone m : sorted) {
			if (m == null || m.minVotes <= 0) continue;
			if (claimedMs.contains(String.valueOf(m.minVotes))) continue;
			nextMilestoneDef = m;
			break;
		}
		Integer nextMilestoneVotes = nextMilestoneDef != null ? nextMilestoneDef.minVotes : null;

		int previousMilestoneVotes = 0;
		if (nextMilestoneDef != null) {
			for (Milestone m : sorted) {
				if (m == null || m.minVotes <= 0) continue;
				if (m.minVotes < nextMilestoneDef.minVotes) {
					previousMilestoneVotes = Math.max(previousMilestoneVotes, m.minVotes);
				}
			}
		}

		cb.set("#MilestoneInfo.Text", "Gesamt-Votes: " + totalVotes);
		if (nextMilestoneDef != null) {
			int targetVotes = Math.max(1, nextMilestoneDef.minVotes);
			int rangeVotes = Math.max(1, targetVotes - previousMilestoneVotes);
			int progressVotes = Math.max(0, Math.min(rangeVotes, totalVotes - previousMilestoneVotes));
			int progressPercent = (int) Math.round((progressVotes * 100.0) / rangeVotes);
			int filledSegments = (int) Math.round((10.0 * progressVotes) / rangeVotes);
			filledSegments = Math.max(0, Math.min(10, filledSegments));

			cb.set("#MsProgressBox.Visible", true);
			cb.set("#MsProgressTitle.Text", "Nächster Meilenstein: " + targetVotes + " Votes");
			cb.set("#MsProgressText.Text", progressVotes + " / " + rangeVotes + " Votes (" + progressPercent + "%)");
			for (int seg = 1; seg <= 10; seg++) {
				cb.set("#MsProgressSeg" + seg + ".Visible", seg <= filledSegments);
			}
		} else {
			cb.set("#MsProgressBox.Visible", false);
			for (int seg = 1; seg <= 10; seg++) {
				cb.set("#MsProgressSeg" + seg + ".Visible", false);
			}
		}

		for (int i = 1; i <= 20; i++) {
			String rowId = "#MsRow" + i;
			String labelId = "#Ms" + i + "Label";

			// Clear 2 milestone slots first.
			for (int slot = 1; slot <= 2; slot++) {
				String iconId = "#Ms" + i + "Slot" + slot + "Icon";
				String qtyId = "#Ms" + i + "Slot" + slot + "Qty";
				cb.set(iconId + ".Visible", false);
				cb.set(iconId + ".ItemId", "");
				cb.set(iconId + ".TooltipText", "");
				cb.set(iconId + ".TooltipTextSpans", Message.raw(""));
				cb.set(qtyId + ".Text", "");
				if (i <= 5) {
					cb.set("#Ms" + i + "Slot" + slot + "NextBg.Visible", false);
					cb.set("#Ms" + i + "Slot" + slot + "ClaimedBg.Visible", false);
				}
			}

			if (i > sorted.size()) {
				cb.set(rowId + ".Visible", false);
				continue;
			}
			Milestone m = sorted.get(i - 1);
			if (m == null) {
				cb.set(rowId + ".Visible", false);
				continue;
			}
			cb.set(rowId + ".Visible", true);

			boolean claimed = claimedMs.contains(String.valueOf(m.minVotes));
			boolean reached = totalVotes >= m.minVotes;
			boolean nextMilestone = nextMilestoneVotes != null && m.minVotes == nextMilestoneVotes.intValue();
			List<Reward> stacks = splitIntoStacks(m.rewards, rf);

			int extraStacks = Math.max(0, stacks.size() - 2);
			String msText = String.format("  %d Votes", m.minVotes) + (extraStacks > 0 ? ("  (+" + extraStacks + ")") : "");
			cb.set(labelId + ".Text", msText);
			// Match daily behavior: next milestone emphasized, labels vertically centered.
			cb.set(labelId + ".Style.VerticalAlignment", "Center");
			cb.set(labelId + ".Style.FontSize", nextMilestone ? 13 : 12);
			cb.set(labelId + ".Style.RenderBold", nextMilestone);
			// Keep milestone emphasis stable via weight/size and slot overlays.
			// (Dynamic Style.TextColor can be rejected by the UI runtime on some builds.)
			if (i <= 5) {
				for (int slot = 1; slot <= 2; slot++) {
					cb.set("#Ms" + i + "Slot" + slot + "NextBg.Visible", nextMilestone);
					cb.set("#Ms" + i + "Slot" + slot + "ClaimedBg.Visible", claimed);
				}
			}

			// Fill up to 2 preview slots.
			int slot = 1;
			for (Reward r : stacks) {
				if (r == null || !"item".equalsIgnoreCase(r.type)) continue;
				if (r.itemId == null || r.itemId.isBlank()) continue;
				if (slot > 2) break;
				String itemId = r.itemId.trim();
				int amount = Math.max(1, r.amount);
				String iconId = "#Ms" + i + "Slot" + slot + "Icon";
				String qtyId = "#Ms" + i + "Slot" + slot + "Qty";
				cb.set(iconId + ".Visible", true);
				cb.set(iconId + ".ItemId", itemId);
				cb.set(qtyId + ".Text", amount > 1 ? String.valueOf(amount) : "");
				String displayName = displayRewardName(r, itemId);
				String tooltip = amount > 1 ? (displayName + "  ×" + amount) : displayName;
				cb.set(iconId + ".TooltipTextSpans", Message.raw(tooltip).bold(true).color(TOOLTIP_GOLD));
				slot++;
			}
		}
	}

	/** Returns a readable fallback name for an item id. */
	private static String fallbackItemName(String itemId) {
		if (itemId == null) return "";
		String name = itemId.trim();
		if (name.startsWith("Ore_")) name = name.substring(4);
		return name.replace('_', ' ');
	}

	/**
	 * Resolves a translated item name and falls back to a cleaned item id.
	 */
	private static String displayItemName(String itemId) {
		if (itemId == null || itemId.isBlank()) return "";
		return ITEM_DISPLAY_NAME_CACHE.computeIfAbsent(itemId.trim(), VotePlugin::resolveItemDisplayName);
	}

	private static String displayRewardName(Reward reward, String itemId) {
		if (reward != null && reward.displayName != null) {
			String explicit = reward.displayName.trim();
			if (!explicit.isBlank()) return explicit;
		}
		return displayItemName(itemId);
	}

	private static String resolveItemDisplayName(String itemId) {
		try {
			Item item = Item.getAssetMap().getAsset(itemId);
			if (item != null) {
				String key = item.getTranslationKey();
				if (key != null && !key.isBlank()) {
					String translated = Message.translation(key).getAnsiMessage();
					if (translated != null) {
						translated = translated.trim();
						if (!translated.isBlank() && !translated.equals(key)) {
							return translated;
						}
					}
				}
				String customName = resolveItemTranslationPropertyName(item);
				if (!customName.isBlank()) return customName;
			}
		} catch (Throwable ignored) {
		}
		return fallbackItemName(itemId);
	}

	private static String resolveItemTranslationPropertyName(Item item) {
		if (item == null) return "";
		Object props = invokeNoArgs(item, "getTranslationProperties");
		if (props == null) props = invokeNoArgs(item, "getTranslationProperty");
		return readNameProperty(props);
	}

	private static String readNameProperty(Object source) {
		if (source == null) return "";
		try {
			if (source instanceof CharSequence seq) {
				String s = seq.toString().trim();
				return s.isBlank() ? "" : s;
			}
			if (source instanceof Map<?, ?> map) {
				Object raw = map.get("Name");
				if (raw == null) raw = map.get("name");
				return readNameProperty(raw);
			}
			if (source instanceof JsonNode node) {
				JsonNode nameNode = node.get("Name");
				if (nameNode == null) nameNode = node.get("name");
				if (nameNode != null) return readNameProperty(nameNode.asText(""));
				return "";
			}

			Object methodValue = invokeNoArgs(source, "getName");
			if (methodValue == null) methodValue = invokeNoArgs(source, "name");
			String fromMethod = readNameProperty(methodValue);
			if (!fromMethod.isBlank()) return fromMethod;

			Field publicField;
			try {
				publicField = source.getClass().getField("Name");
			} catch (NoSuchFieldException e) {
				publicField = source.getClass().getField("name");
			}
			Object fieldValue = publicField.get(source);
			return readNameProperty(fieldValue);
		} catch (Throwable ignored) {
			return "";
		}
	}

	private static Object invokeNoArgs(Object target, String methodName) {
		if (target == null || methodName == null || methodName.isBlank()) return null;
		try {
			Method m = target.getClass().getMethod(methodName);
			return m.invoke(target);
		} catch (Throwable ignored) {
			return null;
		}
	}

	public boolean isBusy(PlayerRef pr) {
		if (pr == null || pr.getUuid() == null) return false;
		BusyState bs = busyByUser.get(pr.getUuid());
		return bs != null && bs.inFlight;
	}

	/** Register an open VotePage so the cooldown ticker can push updates to it. */
	public void registerPage(UUID uuid, VotePage page) {
		if (uuid == null || page == null) return;
		openPages.put(uuid, page);
	}

	/** Unregister the VotePage and stop any running cooldown ticker. */
	public void unregisterPage(UUID uuid) {
		if (uuid == null) return;
		openPages.remove(uuid);
		stopCooldownTicker(uuid);
	}

	/** Start a 1-second repeating ticker that updates the cooldown display in the HintLabel. */
	private void startCooldownTicker(UUID uuid) {
		stopCooldownTicker(uuid); // cancel any existing ticker first
		if (cooldownScheduler == null || cooldownScheduler.isShutdown()) return;

		ScheduledFuture<?> future = cooldownScheduler.scheduleAtFixedRate(() -> {
			try {
				VotePage page = openPages.get(uuid);
				if (page == null) {
					stopCooldownTicker(uuid);
					return;
				}
				VoteSnapshot snap = snapshotFor(uuid, null);
				if (snap.remainingMs <= 0) {
					// Cooldown expired: update UI one last time and stop ticker
					UICommandBuilder cb = new UICommandBuilder();
					cb.set("#HintLabel.Text", "");
					cb.set("#CheckButton.Text", "Für Server abstimmen");
					cb.set("#CheckButton.Disabled", false);
					page.pushUpdate(cb);
					stopCooldownTicker(uuid);
					return;
				}
				long totalSec = snap.remainingMs / 1000L;
				long h = totalSec / 3600;
				long m = (totalSec % 3600) / 60;
				long s = totalSec % 60;
				UICommandBuilder cb = new UICommandBuilder();
				cb.set("#HintLabel.Text", String.format("Nächster Vote in: %02d:%02d:%02d", h, m, s));
				cb.set("#CheckButton.Disabled", true);
				page.pushUpdate(cb);
			} catch (Throwable ignored) {
			}
		}, 1, 1, TimeUnit.SECONDS);

		cooldownTickers.put(uuid, future);
	}

	/** Stop any running cooldown ticker for this player. */
	private void stopCooldownTicker(UUID uuid) {
		ScheduledFuture<?> existing = cooldownTickers.remove(uuid);
		if (existing != null) {
			existing.cancel(false);
		}
	}

	public void onPrimaryAction(PlayerRef pr, Ref<EntityStore> ref, Store<EntityStore> store, VotePage page) {
		if (pr == null || pr.getUuid() == null || ref == null || store == null || page == null) return;
		UUID uuid = pr.getUuid();
		if (isBusy(pr)) {
			try {
				getLogger().at(Level.INFO).log("[vote] primary ignored (busy) uuid=%s", uuid.toString());
			} catch (Throwable ignored) {
			}
			return;
		}

		VoteSnapshot snap = snapshotFor(uuid, pr.getUsername());
		try {
			getLogger().at(Level.INFO).log("[vote] primary uuid=%s authRequired=%s claimableDaily=%s authUrlPresent=%s authUrlExpired=%s",
					uuid.toString(),
					String.valueOf(snap.authRequired),
					String.valueOf(snap.claimableDaily),
					String.valueOf(snap.authUrl != null && !snap.authUrl.isBlank()),
					String.valueOf(snap.authUrlExpiresAtMillis > 0 && System.currentTimeMillis() >= snap.authUrlExpiresAtMillis));
		} catch (Throwable ignored) {
		}
		// Decide primary action based on current known status.
		if (snap.authRequired) {
			// If we have no URL (or it expired), start auth. Otherwise: refresh status after user completes web flow.
			boolean hasUrl = snap.authUrl != null && !snap.authUrl.isBlank();
			boolean expired = snap.authUrlExpiresAtMillis > 0 && System.currentTimeMillis() >= snap.authUrlExpiresAtMillis;
			if (!hasUrl || expired) {
				try {
					getLogger().at(Level.INFO).log("[vote] primary -> authStart uuid=%s", uuid.toString());
				} catch (Throwable ignored) {
				}
				startAuthStartAsync(pr, ref, store, page);
				return;
			}
			try {
				getLogger().at(Level.INFO).log("[vote] primary -> status(refresh) uuid=%s", uuid.toString());
			} catch (Throwable ignored) {
			}
			refreshStatusAsync(pr, ref, store, page, false, false);
			return;
		}
		if (snap.claimableDaily > 0) {
			try {
				getLogger().at(Level.INFO).log("[vote] primary -> claim uuid=%s days=%s", uuid.toString(), String.valueOf(snap.claimableDaily));
			} catch (Throwable ignored) {
			}
			startClaimAsync(pr, ref, store, page);
			return;
		}
		// Check local cooldown before allowing a vote.
		if (snap.remainingMs > 0) {
			try {
				getLogger().at(Level.INFO).log("[vote] primary ignored (cooldown) uuid=%s remainingMs=%s", uuid.toString(), String.valueOf(snap.remainingMs));
			} catch (Throwable ignored) {
			}
			UICommandBuilder cb = new UICommandBuilder();
			long totalSec = snap.remainingMs / 1000L;
			long h = totalSec / 3600;
			long m = (totalSec % 3600) / 60;
			long s = totalSec % 60;
			cb.set("#HintLabel.Text", String.format("Nächster Vote in: %02d:%02d:%02d", h, m, s));
			applySnapshotToUi(cb, snap);
			page.pushUpdate(cb);
			return;
		}
		// No auth required, nothing to claim, no cooldown: direct vote from the server UI.
		try {
			getLogger().at(Level.INFO).log("[vote] primary -> vote uuid=%s", uuid.toString());
		} catch (Throwable ignored) {
		}
		startDirectVoteAsync(pr, ref, store, page);
	}

	private void setBusy(UUID uuid, boolean inFlight, String text) {
		if (uuid == null) return;
		if (!inFlight) {
			busyByUser.remove(uuid);
			return;
		}
		BusyState bs = new BusyState();
		bs.inFlight = true;
		bs.text = text != null ? text : "Bitte warten...";
		busyByUser.put(uuid, bs);
	}

	private String busyText(UUID uuid) {
		BusyState bs = uuid != null ? busyByUser.get(uuid) : null;
		return bs != null && bs.text != null ? bs.text : "";
	}

	// ---- Logging helpers ----

	private static String sanitizeOneLine(String s, int maxChars) {
		if (s == null) return "";
		String x = s.replace('\n', ' ').replace('\r', ' ').trim();
		if (maxChars > 0 && x.length() > maxChars) {
			return x.substring(0, maxChars) + "...";
		}
		return x;
	}

	private void logApiCall(String op, URI uri, UUID uuid) {
		try {
			String u = uri != null ? uri.toString() : "<null>";
			getLogger().at(Level.INFO).log("[vote] api call op=%s url=%s uuid=%s vanity=%s",
					String.valueOf(op),
					u,
					uuid != null ? uuid.toString() : "<null>",
					(config != null && config.vanityUrl != null) ? config.vanityUrl : "");
		} catch (Throwable ignored) {
		}
	}

	private void logApiResponse(String op, int httpStatus) {
		try {
			getLogger().at(Level.INFO).log("[vote] api resp op=%s http=%s", op, httpStatus);
		} catch (Throwable ignored) {
		}
	}

	// ---- Status/Auth/Claim async flows ----

	private void refreshStatusAsync(PlayerRef pr, Ref<EntityStore> ref, Store<EntityStore> store, VotePage page, boolean openIfNeeded, boolean notifyAuthChat) {
		if (pr == null || pr.getUuid() == null || ref == null || store == null || page == null) return;
		UUID uuid = pr.getUuid();

		// Basic rate-limit to protect the API.
		long now = System.currentTimeMillis();
		Long last = lastApiCheckMillis.get(uuid);
		if (last != null && now - last < 5_000L) {
			try {
				getLogger().at(Level.INFO).log("[vote] status rate-limited uuid=%s ageMs=%s", uuid.toString(), String.valueOf(now - last));
			} catch (Throwable ignored) {
			}
			// Just refresh the UI from local state (no "Bitte warten" text that stays forever).
			UICommandBuilder cb = new UICommandBuilder();
			cb.set("#HintLabel.Text", "");
			VoteSnapshot snap = snapshotFor(uuid, pr.getUsername());
			applySnapshotToUi(cb, snap);
			if (notifyAuthChat) {
				sendAuthReminderChatIfNeeded(store, ref, pr, snap);
			}
			page.pushUpdate(cb);
			return;
		}
		lastApiCheckMillis.put(uuid, now);

		setBusy(uuid, true, "Prüfe...");
		logApiCall("status", buildStatusEndpoint(config), uuid);

		UICommandBuilder starting = new UICommandBuilder();
		starting.set("#HintLabel.Text", "Prüfe...");
		applySnapshotToUi(starting, snapshotFor(uuid, pr.getUsername()));
		page.pushUpdate(starting);

		VoteConfig cfg = config;
		URI uri = buildStatusEndpoint(cfg);
		if (uri == null) {
			setBusy(uuid, false, null);
			UICommandBuilder cb = new UICommandBuilder();
			cb.set("#HintLabel.Text", "Config error: endpoint missing.");
			applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
			page.pushUpdate(cb);
			return;
		}

		CompletableFuture
				.supplyAsync(() -> callVoteStatusApi(uri, cfg, uuid, pr.getUsername()), apiExecutor)
				.orTimeout(8, TimeUnit.SECONDS)
				.whenComplete((result, throwable) -> {
					World world = store.getExternalData().getWorld();
					if (world == null) return;
					world.execute(() -> {
						try {
							if (!ref.isValid()) return;
							applyStatusResultOnWorldThread(pr, store, ref, page, result, throwable, openIfNeeded, notifyAuthChat);
						} catch (Throwable t) {
							setBusy(uuid, false, null);
							getLogger().at(Level.WARNING).withCause(t).log("[vote] applyResult failed");
						}
					});
				});
	}

	private void applyStatusResultOnWorldThread(PlayerRef pr, Store<EntityStore> store, Ref<EntityStore> ref, VotePage page,
	                                           VoteStatusApiResult result, Throwable throwable, boolean openIfNeeded, boolean notifyAuthChat) {
		if (pr == null || pr.getUuid() == null) return;
		UUID uuid = pr.getUuid();
		setBusy(uuid, false, null);

		if (throwable != null) {
			UICommandBuilder cb = new UICommandBuilder();
			cb.set("#HintLabel.Text", "API-Fehler (bitte erneut versuchen).");
			applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
			if (page != null) page.pushUpdate(cb);
			getLogger().at(Level.WARNING).withCause(throwable).log("[vote] API call failed (user=%s)", pr.getUsername());
			return;
		}
		if (result == null) {
			UICommandBuilder cb = new UICommandBuilder();
			cb.set("#HintLabel.Text", "API-Fehler (leere Antwort).");
			applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
			if (page != null) page.pushUpdate(cb);
			return;
		}

		long nowMs = System.currentTimeMillis();
		PlayerVoteState ps;
		synchronized (lock) {
			if (state.players == null) state.players = new LinkedHashMap<>();
			ps = state.players.computeIfAbsent(uuid.toString(), _k -> new PlayerVoteState());
		}

		if (result.httpStatus == 200) {
			synchronized (lock) {
				ps.lastStatusCheckMillis = nowMs;
				ps.lastVotes = Math.max(0, result.votes);
				ps.lastVotePower = Math.max(0, result.votePower);
				ps.lastClaimableDaily = Math.max(0, result.claimableDaily);
				ps.lastNextEligibleSeconds = Math.max(0, result.nextEligibleSeconds);
				ps.lastAuthRequired = result.authRequired;
				ps.lastAuthUrl = result.authUrl != null ? result.authUrl : "";
				ps.lastAuthUrlExpiresAtMillis = result.authUrlExpiresAtMillis;
				// Sync streak from API (authoritative — includes website votes).
				// Important: 0 is a valid value (streak broken), so always assign.
				ps.voteStreakDays = Math.max(0, result.voteStreak);
				// Sync claimed milestones from API (single source of truth).
				ps.claimedMilestones.clear();
				if (result.claimedMilestones != null) {
					for (int mv : result.claimedMilestones) {
						ps.claimedMilestones.add(String.valueOf(mv));
					}
				}
			}
			try {
				getLogger().at(Level.INFO).log("[vote] status parsed uuid=%s votes=%s votePower=%s claimableDaily=%s nextEligibleSeconds=%s voteStreak=%s authRequired=%s",
						uuid.toString(),
						String.valueOf(Math.max(0, result.votes)),
						String.valueOf(Math.max(0, result.votePower)),
						String.valueOf(Math.max(0, result.claimableDaily)),
						String.valueOf(Math.max(0, result.nextEligibleSeconds)),
						String.valueOf(result.voteStreak),
						String.valueOf(result.authRequired));
			} catch (Throwable ignored) {
			}
			saveState();
			VoteSnapshot snap = snapshotFor(uuid, pr.getUsername());
			UICommandBuilder cb = new UICommandBuilder();
			cb.set("#HintLabel.Text", snap.claimableDaily > 0 ? ("Du hast " + snap.claimableDaily + " Tag(e) zum Abholen.") : "");
			applySnapshotToUi(cb, snap);
			if (notifyAuthChat) {
				sendAuthReminderChatIfNeeded(store, ref, pr, snap);
			}
			if (openIfNeeded && (snap.claimableDaily > 0 || snap.authRequired)) {
				openVoteUi(ref, store);
				return;
			}
			if (page != null) page.pushUpdate(cb);
			return;
		}

		// Non-200 status -> show hint, keep previous snapshot data.
		UICommandBuilder cb = new UICommandBuilder();
		if (result.httpStatus == 403) {
			cb.set("#HintLabel.Text", "Bearer Token ungültig (403).");
		} else if (result.httpStatus == 401) {
			cb.set("#HintLabel.Text", "Nicht autorisiert (401) - bearerToken prüfen.");
		} else if (result.httpStatus == 400) {
			cb.set("#HintLabel.Text", "Ungültige Anfrage (400) - vanityUrl prüfen.");
		} else {
			cb.set("#HintLabel.Text", "HTTP " + result.httpStatus);
		}
		applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
		if (page != null) page.pushUpdate(cb);
	}

	private void sendAuthReminderChatIfNeeded(Store<EntityStore> store, Ref<EntityStore> ref, PlayerRef pr, VoteSnapshot snap) {
		if (store == null || ref == null || pr == null || pr.getUuid() == null || snap == null) return;
		if (!snap.authRequired) return;
		String url = snap.authUrl != null ? snap.authUrl.trim() : "";
		if (url.isBlank()) return;

		UUID uuid = pr.getUuid();
		long now = System.currentTimeMillis();
		Long last = lastAuthChatNoticeMillis.get(uuid);
		if (last != null && now - last < 10_000L) return;
		lastAuthChatNoticeMillis.put(uuid, now);

		try {
			pr.sendMessage(Message.raw("[Vote] Bitte verknuepfe deinen Account, um fuer den Server zu voten.").color(Color.CYAN));
			pr.sendMessage(
					Message.raw("(Klick mich)")
							.color(Color.ORANGE)
							.bold(true)
							.link(url)
			);
		} catch (Throwable ignored) {
		}
	}

	private void startAuthStartAsync(PlayerRef pr, Ref<EntityStore> ref, Store<EntityStore> store, VotePage page) {
		if (pr == null || pr.getUuid() == null) return;
		UUID uuid = pr.getUuid();
		if (isBusy(pr)) return;
		lastApiCheckMillis.put(uuid, System.currentTimeMillis());

		setBusy(uuid, true, "Erzeuge Link...");
		logApiCall("authStart", buildAuthStartEndpoint(config), uuid);
		UICommandBuilder cb0 = new UICommandBuilder();
		cb0.set("#HintLabel.Text", "Erzeuge Link...");
		applySnapshotToUi(cb0, snapshotFor(uuid, pr.getUsername()));
		page.pushUpdate(cb0);

		VoteConfig cfg = config;
		URI uri = buildAuthStartEndpoint(cfg);
		if (uri == null) {
			setBusy(uuid, false, null);
			UICommandBuilder cb = new UICommandBuilder();
			cb.set("#HintLabel.Text", "Config error: endpoint missing.");
			applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
			page.pushUpdate(cb);
			return;
		}

		String usernameLower = pr.getUsername() != null ? pr.getUsername().trim().toLowerCase() : "";
		CompletableFuture
				.supplyAsync(() -> callAuthStartApi(uri, cfg, uuid, usernameLower), apiExecutor)
				.orTimeout(8, TimeUnit.SECONDS)
				.whenComplete((result, throwable) -> {
					World world = store.getExternalData().getWorld();
					if (world == null) return;
					world.execute(() -> {
						setBusy(uuid, false, null);
						if (!ref.isValid()) return;
						if (throwable != null || result == null) {
							UICommandBuilder cb = new UICommandBuilder();
							cb.set("#HintLabel.Text", "Authentifizierung fehlgeschlagen (bitte erneut versuchen).");
							applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
							page.pushUpdate(cb);
							return;
						}
						if (result.httpStatus == 200) {
							synchronized (lock) {
								PlayerVoteState ps = state.players.computeIfAbsent(uuid.toString(), _k -> new PlayerVoteState());
								ps.lastAuthRequired = true;
								ps.lastAuthUrl = result.authUrl != null ? result.authUrl : "";
								ps.lastAuthUrlExpiresAtMillis = result.authUrlExpiresAtMillis;
								ps.lastStatusCheckMillis = System.currentTimeMillis();
							}
							saveState();
							UICommandBuilder cb = new UICommandBuilder();
							cb.set("#HintLabel.Text", "");
							applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
							page.pushUpdate(cb);
							return;
						}
						UICommandBuilder cb = new UICommandBuilder();
						cb.set("#HintLabel.Text", "HTTP " + result.httpStatus);
						applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
						page.pushUpdate(cb);
					});
				});
	}

	private void startClaimAsync(PlayerRef pr, Ref<EntityStore> ref, Store<EntityStore> store, VotePage page) {
		if (pr == null || pr.getUuid() == null) return;
		UUID uuid = pr.getUuid();
		if (isBusy(pr)) return;

		// Pre-flight: check inventory space before calling the claim API.
		int claimableDays;
		synchronized (lock) {
			PlayerVoteState ps = state.players.get(uuid.toString());
			claimableDays = ps != null ? Math.max(0, ps.lastClaimableDaily) : 0;
		}
		if (claimableDays > 0) {
			RewardsFile rf = rewards != null ? rewards : new RewardsFile();
			Map<String, Integer> previewItems;
			synchronized (lock) {
				PlayerVoteState ps = state.players.computeIfAbsent(uuid.toString(), _k -> new PlayerVoteState());
				previewItems = previewDailyRewards(ps, rf, claimableDays);
			}
			if (!canFitRewards(store, ref, previewItems)) {
				int slotsNeeded = previewItems.size();
				getLogger().at(Level.INFO).log("[vote] claim blocked: not enough inventory space uuid=%s claimDays=%s slotsNeeded=%s",
						uuid.toString(), String.valueOf(claimableDays), String.valueOf(slotsNeeded));
				UICommandBuilder cb = new UICommandBuilder();
				cb.set("#HintLabel.Text", "Nicht genug Platz im Inventar! (" + slotsNeeded + " Slots benötigt)");
				applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
				page.pushUpdate(cb);
				return;
			}
		}

		lastApiCheckMillis.put(uuid, System.currentTimeMillis());

		setBusy(uuid, true, "Hole ab...");
		logApiCall("claim", buildClaimEndpoint(config), uuid);
		UICommandBuilder cb0 = new UICommandBuilder();
		cb0.set("#HintLabel.Text", "Hole ab...");
		applySnapshotToUi(cb0, snapshotFor(uuid, pr.getUsername()));
		page.pushUpdate(cb0);

		VoteConfig cfg = config;
		URI uri = buildClaimEndpoint(cfg);
		if (uri == null) {
			setBusy(uuid, false, null);
			UICommandBuilder cb = new UICommandBuilder();
			cb.set("#HintLabel.Text", "Config error: endpoint missing.");
			applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
			page.pushUpdate(cb);
			return;
		}

		CompletableFuture
				.supplyAsync(() -> callVoteClaimApi(uri, cfg, uuid), apiExecutor)
				.orTimeout(12, TimeUnit.SECONDS)
				.whenComplete((result, throwable) -> {
					World world = store.getExternalData().getWorld();
					if (world == null) return;
					world.execute(() -> {
						setBusy(uuid, false, null);
						if (!ref.isValid()) return;

						if (throwable != null || result == null) {
							UICommandBuilder cb = new UICommandBuilder();
							cb.set("#HintLabel.Text", "Abholen fehlgeschlagen (bitte erneut versuchen).");
							applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
							page.pushUpdate(cb);
							return;
						}

						if (result.httpStatus == 200) {
							int claimedDays = Math.max(0, result.claimedDays);
							int votes = Math.max(0, result.votes);
							int apiStreak = Math.max(1, result.voteStreak);
							int previousVotes;
							boolean hadStatusSnapshot;

							RewardsFile rf = rewards != null ? rewards : new RewardsFile();
							// API is the single source of truth for streak.
							Map<String, Integer> itemAmounts = computeRewardsForStreak(rf, apiStreak, claimedDays);

							PlayerVoteState ps;
							synchronized (lock) {
								ps = state.players.computeIfAbsent(uuid.toString(), _k -> new PlayerVoteState());
								previousVotes = Math.max(0, ps.lastVotes);
								hadStatusSnapshot = ps.lastStatusCheckMillis > 0L;
								ps.lastVotes = votes;
								ps.voteStreakDays = apiStreak;
								ps.lastVotePower = Math.max(0, result.votePower);
								ps.lastDailyRewardDate = utcToday().toString();
								ps.lastClaimableDaily = Math.max(0, ps.lastClaimableDaily - claimedDays);
							}
							int grantedStacks = applyRewardsToPlayer(store, ref, itemAmounts);
							saveState();
							int milestoneStacks = grantMilestoneRewardsIfNeeded(store, ref, uuid, previousVotes, votes, hadStatusSnapshot);
							int totalStacks = grantedStacks + milestoneStacks;

							// Send reward audit log for each claimed day (fire-and-forget)
							if (result.claimedDayKeys != null) {
								for (String dk : result.claimedDayKeys) {
									sendRewardLogAsync(uuid, "website-claim", dk, itemAmounts);
								}
							}

							try {
								getLogger().at(Level.INFO).log("[vote] claim success uuid=%s claimedDays=%s votes=%s streak=%s grantedStacks=%s milestoneStacks=%s items=%s dayKeys=%s",
										uuid.toString(),
										String.valueOf(claimedDays),
										String.valueOf(votes),
										String.valueOf(result.voteStreak),
										String.valueOf(grantedStacks),
										String.valueOf(milestoneStacks),
										sanitizeOneLine(String.valueOf(itemAmounts), 220),
										sanitizeOneLine(String.valueOf(result.claimedDayKeys), 120));
							} catch (Throwable ignored) {
							}

							UICommandBuilder cb = new UICommandBuilder();
							String hintText = "Abgeholt: " + claimedDays + " Tag(e). Items: " + totalStacks;
							if (milestoneStacks > 0) hintText += " (inkl. Meilenstein-Bonus!)";
							cb.set("#HintLabel.Text", hintText);
							applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
							page.pushUpdate(cb);

							// Refresh status to sync UI (claimable should now be 0).
							lastApiCheckMillis.remove(uuid);
							refreshStatusAsync(pr, ref, store, page, false, false);
							return;
						}

						if (result.httpStatus == 208) {
							UICommandBuilder cb = new UICommandBuilder();
							cb.set("#HintLabel.Text", "Nichts zum Abholen.");
							applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
							page.pushUpdate(cb);

							// Also refresh status on 208 (nothing to claim) to sync UI.
							lastApiCheckMillis.remove(uuid);
							refreshStatusAsync(pr, ref, store, page, false, false);
							return;
						}

					if (result.httpStatus == 409) {
						try {
							getLogger().at(Level.INFO).log("[vote] claim auth required (409) uuid=%s -> auto auth start", uuid.toString());
						} catch (Throwable ignored) {
						}
						synchronized (lock) {
							PlayerVoteState ps = state.players.computeIfAbsent(uuid.toString(), _k -> new PlayerVoteState());
							ps.lastAuthRequired = true;
						}
						saveState();
						// Chain into auth start so the user gets the link in one step.
						startAuthStartAsync(pr, ref, store, page);
						return;
					}

						UICommandBuilder cb = new UICommandBuilder();
						cb.set("#HintLabel.Text", "HTTP " + result.httpStatus);
						applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
						page.pushUpdate(cb);
					});
				});
	}

	private void startDirectVoteAsync(PlayerRef pr, Ref<EntityStore> ref, Store<EntityStore> store, VotePage page) {
		if (pr == null || pr.getUuid() == null) return;
		UUID uuid = pr.getUuid();
		if (isBusy(pr)) return;

		// Pre-flight: check inventory space before calling the vote API.
		{
			RewardsFile preRf = rewards != null ? rewards : new RewardsFile();
			Map<String, Integer> previewItems;
			synchronized (lock) {
				PlayerVoteState ps = state.players.computeIfAbsent(uuid.toString(), _k -> new PlayerVoteState());
				previewItems = previewDailyRewards(ps, preRf, 1);
			}
			if (!canFitRewards(store, ref, previewItems)) {
				int slotsNeeded = previewItems.size();
				getLogger().at(Level.INFO).log("[vote] vote blocked: not enough inventory space uuid=%s slotsNeeded=%s",
						uuid.toString(), String.valueOf(slotsNeeded));
				UICommandBuilder cb = new UICommandBuilder();
				cb.set("#HintLabel.Text", "Nicht genug Platz im Inventar! (" + slotsNeeded + " Slots benötigt)");
				applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
				page.pushUpdate(cb);
				return;
			}
		}

		lastApiCheckMillis.put(uuid, System.currentTimeMillis());

		setBusy(uuid, true, "Voten...");
		logApiCall("vote", buildVoteEndpoint(config), uuid);
		UICommandBuilder cb0 = new UICommandBuilder();
		cb0.set("#HintLabel.Text", "Voten...");
		applySnapshotToUi(cb0, snapshotFor(uuid, pr.getUsername()));
		page.pushUpdate(cb0);

		VoteConfig cfg = config;
		URI uri = buildVoteEndpoint(cfg);
		if (uri == null) {
			setBusy(uuid, false, null);
			UICommandBuilder cb = new UICommandBuilder();
			cb.set("#HintLabel.Text", "Config error: endpoint missing.");
			applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
			page.pushUpdate(cb);
			return;
		}

		CompletableFuture
				.supplyAsync(() -> callVoteDirectApi(uri, cfg, uuid), apiExecutor)
				.orTimeout(8, TimeUnit.SECONDS)
				.whenComplete((result, throwable) -> {
					World world = store.getExternalData().getWorld();
					if (world == null) return;
					world.execute(() -> {
						setBusy(uuid, false, null);
						if (!ref.isValid()) return;
						if (throwable != null || result == null) {
							UICommandBuilder cb = new UICommandBuilder();
							cb.set("#HintLabel.Text", "Vote fehlgeschlagen (bitte erneut versuchen).");
							applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
							page.pushUpdate(cb);
							return;
						}

						if (result.httpStatus == 200) {
							int votes = Math.max(0, result.votes);
							int apiStreak = Math.max(1, result.voteStreak);
							int previousVotes;
							boolean hadStatusSnapshot;

							RewardsFile rf = rewards != null ? rewards : new RewardsFile();
							// API is the single source of truth for streak. In-game vote = 1 day.
							Map<String, Integer> itemAmounts = computeRewardsForStreak(rf, apiStreak, 1);

							synchronized (lock) {
								PlayerVoteState ps = state.players.computeIfAbsent(uuid.toString(), _k -> new PlayerVoteState());
								previousVotes = Math.max(0, ps.lastVotes);
								hadStatusSnapshot = ps.lastStatusCheckMillis > 0L;
								ps.lastVotes = votes;
								ps.voteStreakDays = apiStreak;
								ps.lastVotePower = Math.max(0, result.votePower);
								ps.lastDailyRewardDate = utcToday().toString();
								ps.lastVoteCheckMillis = System.currentTimeMillis();
								ps.lastAuthRequired = false;
								ps.lastAuthUrl = "";
								ps.lastAuthUrlExpiresAtMillis = 0L;
								ps.lastClaimableDaily = 0;
								// Set 24h cooldown locally so the UI immediately shows the timer.
								ps.lastNextEligibleSeconds = 86400;
								ps.lastStatusCheckMillis = System.currentTimeMillis();
							}
							int grantedStacks = applyRewardsToPlayer(store, ref, itemAmounts);
							saveState();
							int milestoneStacks = grantMilestoneRewardsIfNeeded(store, ref, uuid, previousVotes, votes, hadStatusSnapshot);
							int totalStacks = grantedStacks + milestoneStacks;

							// Send reward audit log (fire-and-forget)
							sendRewardLogAsync(uuid, "server-vote", utcToday().toString(), itemAmounts);

							try {
								getLogger().at(Level.INFO).log("[vote] vote success uuid=%s votes=%s grantedStacks=%s milestoneStacks=%s items=%s",
										uuid.toString(),
										String.valueOf(votes),
										String.valueOf(grantedStacks),
										String.valueOf(milestoneStacks),
										sanitizeOneLine(String.valueOf(itemAmounts), 220));
							} catch (Throwable ignored) {
							}

							UICommandBuilder cb = new UICommandBuilder();
							String hintText = "Erfolgreich gevotet! Items: " + totalStacks;
							if (milestoneStacks > 0) hintText += " (inkl. Meilenstein-Bonus!)";
							cb.set("#HintLabel.Text", hintText);
							applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
							page.pushUpdate(cb);
							return;
						}

						if (result.httpStatus == 208) {
							try {
								getLogger().at(Level.INFO).log("[vote] vote already (208) uuid=%s", uuid.toString());
							} catch (Throwable ignored) {
							}
							// API says already voted → set cooldown locally so button is disabled.
							synchronized (lock) {
								PlayerVoteState ps = state.players.computeIfAbsent(uuid.toString(), _k -> new PlayerVoteState());
								// We don't know exact remaining seconds, but set a reasonable default.
								// The status refresh on next UI open will get the precise value.
								if (ps.lastNextEligibleSeconds <= 0) {
									ps.lastNextEligibleSeconds = 86400;
									ps.lastStatusCheckMillis = System.currentTimeMillis();
								}
							}
							saveState();
							UICommandBuilder cb = new UICommandBuilder();
							cb.set("#HintLabel.Text", "Du hast bereits gevotet (Cooldown).");
							applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
							page.pushUpdate(cb);
							return;
						}

					if (result.httpStatus == 409) {
						try {
							getLogger().at(Level.INFO).log("[vote] vote auth required (409) uuid=%s -> auto auth start", uuid.toString());
						} catch (Throwable ignored) {
						}
						// Server says player is not linked yet — immediately trigger auth start to get URL.
						synchronized (lock) {
							PlayerVoteState ps = state.players.computeIfAbsent(uuid.toString(), _k -> new PlayerVoteState());
							ps.lastAuthRequired = true;
						}
						saveState();
						// Chain into auth start so the user gets the link in one step.
						startAuthStartAsync(pr, ref, store, page);
						return;
					}

					if (result.httpStatus == 403 || result.httpStatus == 401) {
							UICommandBuilder cb = new UICommandBuilder();
							cb.set("#HintLabel.Text", "Bearer Token ungültig (403).");
							applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
							page.pushUpdate(cb);
							return;
						}

						UICommandBuilder cb = new UICommandBuilder();
						cb.set("#HintLabel.Text", "HTTP " + result.httpStatus);
						applySnapshotToUi(cb, snapshotFor(uuid, pr.getUsername()));
						page.pushUpdate(cb);
					});
				});
	}

	private static LocalDate utcToday() {
		return LocalDate.now(ZoneOffset.UTC);
	}

	private static LocalDate parseIsoDate(String s) {
		try {
			if (s == null || s.isBlank()) return null;
			return LocalDate.parse(s.trim());
		} catch (Throwable ignored) {
			return null;
		}
	}

	private static int predictStreakAfterNextVote(PlayerVoteState ps, LocalDate today) {
		if (ps == null || today == null) return 1;
		int streak = Math.max(0, ps.voteStreakDays);
		LocalDate last = parseIsoDate(ps.lastDailyRewardDate);
		if (last == null) return 1;
		if (last.equals(today.minusDays(1))) return Math.max(1, streak + 1);
		// Already voted today → next vote is tomorrow → streak continues.
		if (last.equals(today)) return Math.max(1, streak + 1);
		return 1;
	}

	private static int displayStreakForRewardsTimeline(PlayerVoteState ps, LocalDate today) {
		if (ps == null || today == null) return 0;
		int streak = Math.max(0, ps.voteStreakDays);
		LocalDate last = parseIsoDate(ps.lastDailyRewardDate);
		if (last == null) return streak;
		if (last.isBefore(today.minusDays(1))) return 0;
		return streak;
	}

	private static List<Reward> dailyTierForStreakDay(RewardsFile rf, int streakDay) {
		if (rf == null || rf.daily == null || rf.daily.isEmpty()) return List.of();
		int idx = Math.max(0, Math.min(rf.daily.size() - 1, Math.max(1, streakDay) - 1));
		List<Reward> tier = rf.daily.get(idx);
		return tier != null ? tier : List.of();
	}

	/**
	 * Computes daily rewards based on the API-authoritative streak.
	 * The API is the single source of truth for streak calculation.
	 *
	 * For {@code days} claimed days ending at {@code apiStreak}, the individual
	 * day streaks are: {@code apiStreak - days + 1}, {@code apiStreak - days + 2}, ..., {@code apiStreak}.
	 *
	 * @param rf        the loaded rewards file
	 * @param apiStreak the final streak value returned by the API (after vote/claim)
	 * @param days      number of days to compute rewards for (1 for in-game vote, N for claim)
	 * @return merged map of itemId → total amount
	 */
	private static Map<String, Integer> computeRewardsForStreak(RewardsFile rf, int apiStreak, int days) {
		Map<String, Integer> out = new HashMap<>();
		if (rf == null || days <= 0 || apiStreak <= 0) return out;

		int startStreak = Math.max(1, apiStreak - days + 1);
		for (int i = 0; i < days; i++) {
			int dayStreak = startStreak + i;
			List<Reward> tier = dailyTierForStreakDay(rf, dayStreak);
			for (Reward r : tier) {
				if (r == null || !"item".equalsIgnoreCase(r.type)) continue;
				if (r.itemId == null || r.itemId.isBlank()) continue;
				out.merge(r.itemId.trim(), Math.max(1, r.amount), Integer::sum);
			}
		}
		return out;
	}

	/**
	 * Read-only preview of daily rewards for pre-flight inventory space checks.
	 * Uses the last known API streak from local state (best-effort estimate).
	 */
	private static Map<String, Integer> previewDailyRewards(PlayerVoteState ps, RewardsFile rf, int daysToGrant) {
		if (ps == null || rf == null || daysToGrant <= 0) return Map.of();
		// Predict streak: last known API streak + the days we're about to grant.
		int currentStreak = Math.max(0, ps.voteStreakDays);
		int predictedFinalStreak = currentStreak + daysToGrant;
		return computeRewardsForStreak(rf, predictedFinalStreak, daysToGrant);
	}

	/**
	 * Converts reward amounts map into a list of ItemStacks for inventory capacity checking.
	 */
	private static List<ItemStack> toItemStackList(Map<String, Integer> itemAmounts) {
		List<ItemStack> stacks = new ArrayList<>();
		if (itemAmounts == null) return stacks;
		for (Map.Entry<String, Integer> e : itemAmounts.entrySet()) {
			String itemId = e.getKey();
			int amount = e.getValue() != null ? e.getValue() : 0;
			if (itemId == null || itemId.isBlank() || amount <= 0) continue;
			stacks.add(new ItemStack(itemId.trim(), amount));
		}
		return stacks;
	}

	/**
	 * Checks if the player's inventory can fit all the given items.
	 * Uses {@link ItemContainer#canAddItemStacks} which correctly accounts for stacking with existing items.
	 */
	private boolean canFitRewards(Store<EntityStore> store, Ref<EntityStore> ref, Map<String, Integer> itemAmounts) {
		if (itemAmounts == null || itemAmounts.isEmpty()) return true;
		try {
			Player player = store.getComponent(ref, Player.getComponentType());
			if (player == null) return false;
			Inventory inv = player.getInventory();
			if (inv == null) return false;
			ItemContainer all = inv.getCombinedBackpackStorageHotbar();
			if (all == null) return false;
			List<ItemStack> stacks = toItemStackList(itemAmounts);
			if (stacks.isEmpty()) return true;
			return all.canAddItemStacks(stacks);
		} catch (Throwable t) {
			getLogger().at(Level.WARNING).withCause(t).log("[vote] canFitRewards check failed, allowing by default");
			return true; // fail open — don't block the vote if the check itself errors
		}
	}

	private int applyRewardsToPlayer(Store<EntityStore> store, Ref<EntityStore> ref, Map<String, Integer> itemAmounts) {
		if (itemAmounts == null || itemAmounts.isEmpty()) return 0;
		Player player = store.getComponent(ref, Player.getComponentType());
		if (player == null) return 0;
		Inventory inv = player.getInventory();
		if (inv == null) return 0;
		ItemContainer all = inv.getCombinedBackpackStorageHotbar();
		if (all == null) return 0;

		int granted = 0;
		for (Map.Entry<String, Integer> e : itemAmounts.entrySet()) {
			String itemId = e.getKey();
			int amount = e.getValue() != null ? e.getValue() : 0;
			if (itemId == null || itemId.isBlank() || amount <= 0) continue;
			try {
				all.addItemStack(new ItemStack(itemId.trim(), amount));
				granted++;
			} catch (Throwable t) {
				getLogger().at(Level.WARNING).withCause(t).log("[vote] failed to grant itemId=%s amount=%s", itemId, amount);
			}
		}
		return granted;
	}

	/**
	 * Grants milestone rewards if the player's vote count meets thresholds not yet claimed.
	 * Uses the API's claimedMilestones as the single source of truth (cached in PlayerVoteState).
	 * Returns the number of item stacks granted (for display in hint text).
	 */
	private int grantMilestoneRewardsIfNeeded(Store<EntityStore> store, Ref<EntityStore> ref, UUID uuid, int previousVotes, int currentVotes, boolean hadStatusSnapshot) {
		if (uuid == null) return 0;
		RewardsFile rf = rewards != null ? rewards : new RewardsFile();
		List<Milestone> milestones = rf.milestones != null ? rf.milestones : List.of();
		if (milestones.isEmpty()) return 0;
		int safeCurrentVotes = Math.max(0, currentVotes);
		int safePreviousVotes = Math.max(0, previousVotes);
		// First known non-zero vote total should become baseline (no retroactive payouts).
		if (!hadStatusSnapshot && safePreviousVotes <= 0 && safeCurrentVotes > 0) {
			safePreviousVotes = safeCurrentVotes;
		}

		PlayerVoteState ps;
		synchronized (lock) {
			ps = state.players.computeIfAbsent(uuid.toString(), _k -> new PlayerVoteState());
		}

		List<Reward> granted = new ArrayList<>();
		List<Integer> newlyClaimed = new ArrayList<>();
		boolean stateChanged = false;

		for (Milestone m : milestones) {
			if (m == null) continue;
			if (m.minVotes <= 0) continue;
			if (safeCurrentVotes < m.minVotes) continue;
			// Only milestones crossed by this action are eligible for reward grants.
			if (safePreviousVotes >= m.minVotes) continue;
			boolean alreadyLocal;
			synchronized (lock) {
				if (ps.claimedMilestones == null) ps.claimedMilestones = ConcurrentHashMap.newKeySet();
				alreadyLocal = ps.claimedMilestones.contains(String.valueOf(m.minVotes));
			}
			if (alreadyLocal) continue;

			// API is single source of truth: first claim milestone remotely, then grant locally.
			Boolean claimedNow = claimMilestoneApiSync(uuid, m.minVotes);
			if (claimedNow == null) {
				getLogger().at(Level.WARNING).log("[vote] milestone claim skipped (api unavailable) uuid=%s minVotes=%s",
						uuid.toString(), String.valueOf(m.minVotes));
				continue;
			}

			synchronized (lock) {
				if (ps.claimedMilestones == null) ps.claimedMilestones = ConcurrentHashMap.newKeySet();
				ps.claimedMilestones.add(String.valueOf(m.minVotes));
				stateChanged = true;
			}

			if (claimedNow) {
				if (m.rewards != null) granted.addAll(m.rewards);
				newlyClaimed.add(m.minVotes);
			}
		}
		if (granted.isEmpty()) {
			if (stateChanged) saveState();
			return 0;
		}

		Map<String, Integer> amounts = new HashMap<>();
		for (Reward r : granted) {
			if (r == null) continue;
			if (!"item".equalsIgnoreCase(r.type)) continue;
			if (r.itemId == null || r.itemId.isBlank()) continue;
			amounts.merge(r.itemId.trim(), Math.max(1, r.amount), Integer::sum);
		}
		int stacks = applyRewardsToPlayer(store, ref, amounts);
		if (stacks > 0) {
			getLogger().at(Level.INFO).log("[vote] milestone rewards granted (user=%s stacks=%s votes=%s milestones=%s)",
					uuid.toString(), String.valueOf(stacks), String.valueOf(safeCurrentVotes), newlyClaimed.toString());
		}

		saveState();

		return stacks;
	}

	/**
	 * Claims a milestone at the API and returns whether it was newly claimed.
	 * Returns null if API communication failed.
	 */
	private Boolean claimMilestoneApiSync(UUID uuid, int minVotes) {
		VoteConfig cfg = config;
		URI uri = buildMilestoneClaimEndpoint(cfg);
		if (uri == null) return null;
		try {
			String token = cfg != null && cfg.bearerToken != null ? cfg.bearerToken : "";
			String vanity = cfg != null && cfg.vanityUrl != null ? cfg.vanityUrl.trim() : "";
			String payload = "{\"uuid\":\"" + uuid + "\",\"vanityUrl\":\"" + vanity + "\",\"minVotes\":" + minVotes + "}";
			HttpRequest req = HttpRequest.newBuilder(uri)
					.timeout(java.time.Duration.ofSeconds(8))
					.header("Content-Type", "application/json")
					.header("Authorization", "Bearer " + token)
					.POST(HttpRequest.BodyPublishers.ofString(payload))
					.build();
			HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
			logApiResponse("milestone/claim", resp.statusCode());
			if (resp.statusCode() != 200) return null;
			boolean claimed = false;
			try {
				if (resp.body() != null && !resp.body().isBlank()) {
					var node = JSON.readTree(resp.body());
					if (node != null && node.has("claimed") && node.get("claimed").isBoolean()) {
						claimed = node.get("claimed").asBoolean();
					}
				}
			} catch (Throwable ignored) {
			}
			return claimed;
		} catch (Throwable t) {
			getLogger().at(Level.WARNING).withCause(t).log("[vote] milestone claim API call failed (uuid=%s minVotes=%s)", uuid, minVotes);
			return null;
		}
	}

	public VoteSnapshot snapshotFor(UUID uuid, String username) {
		VoteConfig cfg = config != null ? config : new VoteConfig();
		long now = System.currentTimeMillis();
		PlayerVoteState ps;
		synchronized (lock) {
			ps = state != null && state.players != null ? state.players.get(uuid != null ? uuid.toString() : "") : null;
		}
		int votes = ps != null ? ps.lastVotes : 0;
		int votePower = ps != null ? Math.max(0, ps.lastVotePower) : 0;
		int claimableDaily = ps != null ? ps.lastClaimableDaily : 0;
		int nextEligibleSeconds = ps != null ? ps.lastNextEligibleSeconds : 0;
		boolean authRequired = ps != null && ps.lastAuthRequired;
		String authUrl = ps != null ? ps.lastAuthUrl : "";
		long authUrlExpiresAt = ps != null ? ps.lastAuthUrlExpiresAtMillis : 0L;

		// Compute remaining cooldown, accounting for time elapsed since the status was checked.
		long remainingMs;
		if (ps == null || ps.lastStatusCheckMillis <= 0L) {
			long last = ps != null ? ps.lastVoteCheckMillis : 0L;
			long cdMs = Math.max(0L, cfg.voteCooldownSeconds) * 1000L;
			long next = last > 0L ? (last + cdMs) : 0L;
			boolean eligible = last <= 0L || cdMs <= 0L || now >= next;
			remainingMs = eligible ? 0L : Math.max(0L, next - now);
		} else {
			// nextEligibleSeconds was the remaining cooldown at lastStatusCheckMillis.
			// Subtract the elapsed time since then to get the current remaining time.
			long originalRemainingMs = Math.max(0L, nextEligibleSeconds) * 1000L;
			long elapsedSinceCheck = now - ps.lastStatusCheckMillis;
			remainingMs = Math.max(0L, originalRemainingMs - elapsedSinceCheck);
		}
		boolean eligible = !authRequired && claimableDaily > 0;

		String vanity = cfg.vanityUrl != null ? cfg.vanityUrl : "";
		String voteUrl = vanity.isBlank() ? "" : ("https://hytl.de/server/" + vanity);

		boolean busy = uuid != null && (busyByUser.get(uuid) != null && busyByUser.get(uuid).inFlight);
		String busyText = busy ? busyText(uuid) : "";

		return new VoteSnapshot(
				uuid,
				username != null ? username : "Player",
				vanity,
				voteUrl,
				votes,
				votePower,
				eligible,
				remainingMs,
				claimableDaily,
				authRequired,
				authUrl,
				authUrlExpiresAt,
				busy,
				busyText
		);
	}

	public void applySnapshotToUi(UICommandBuilder cb, VoteSnapshot snap) {
		if (cb == null || snap == null) return;
		cb.set("#WindowTitle.Text", "Hytalecommunity.de");
		cb.set("#BlockNameLabel.Text", snap.authRequired ? "" : "Vote jetzt für deinen Lieblingsserver auf der deutschsprachigen Hytale-Serverliste auf hytl.de");
		cb.set("#BlockNameLabel.Visible", !snap.authRequired);

		// Hide these default status lines in the main box (per UI requirements).
		cb.set("#StatusLabel.Text", "");
		cb.set("#StatusLabel.Visible", false);
		cb.set("#RpmLabel.Text", "");
		cb.set("#RpmLabel.Visible", false);

		// Auth UI
		cb.set("#AuthBox.Visible", snap.authRequired);
		String displayUrl = snap.authUrl != null ? snap.authUrl.replace("https://", "").replace("http://", "") : "";
		cb.set("#AuthUrlLabel.Text", displayUrl);
		cb.set("#AuthHintLabel.Text", "Öffne die URL im Browser, verknüpfe deinen Account und erlaube dem Server zu voten. Danach auf \"Aktualisieren\" klicken.");
		cb.set("#DailyRewards.Visible", !snap.authRequired);
		// Label text: "Nächste Belohnungen" during cooldown, "Heutige Belohnungen" otherwise.
		boolean onCooldown = snap.remainingMs > 0 && !snap.authRequired;
		cb.set("#DailyRewardsLabel.Text", onCooldown ? "Nächste Belohnungen" : "Heutige Belohnungen");

		// No modal overlay; keep UI interactive and rely on Disabled flags.
		// (Close button removed from UI)

		boolean primaryEnabled = !snap.busy;
		boolean primaryVisible = true;
		String primaryText;
		String cooldownHint = null;
		if (snap.busy) {
			primaryText = "Bitte warten...";
			primaryEnabled = false;
		} else if (snap.authRequired) {
			boolean hasUrl = snap.authUrl != null && !snap.authUrl.isBlank();
			boolean expired = snap.authUrlExpiresAtMillis > 0 && System.currentTimeMillis() >= snap.authUrlExpiresAtMillis;
			primaryText = (!hasUrl || expired) ? "Authentifizieren" : "Aktualisieren";
		} else if (snap.claimableDaily > 0) {
			primaryText = "Belohnungen abholen";
		} else if (snap.remainingMs > 0 && !snap.authRequired) {
			// User is on cooldown (already voted within 24h) — hide vote button, show timer in hint area.
			long totalSec = snap.remainingMs / 1000L;
			long h = totalSec / 3600;
			long m = (totalSec % 3600) / 60;
			long s = totalSec % 60;
			primaryText = "Für Server abstimmen";
			primaryEnabled = false;
			primaryVisible = false;
			cooldownHint = String.format("Nächster Vote in: %02d:%02d:%02d", h, m, s);
		} else {
			primaryText = "Für Server abstimmen";
		}
		cb.set("#CheckButton.Text", primaryText);
		cb.set("#CheckButton.Disabled", !primaryEnabled);
		cb.set("#CheckButton.Visible", primaryVisible);

		// Show cooldown timer in the hint area and manage the ticker.
		if (cooldownHint != null) {
			cb.set("#HintLabel.Text", cooldownHint);
			// Ensure the cooldown ticker is running so it counts down every second.
			if (snap.uuid != null && openPages.containsKey(snap.uuid)) {
				if (!cooldownTickers.containsKey(snap.uuid)) {
					startCooldownTicker(snap.uuid);
				}
			}
		} else if (snap.uuid != null) {
			// No cooldown — stop any running ticker.
			stopCooldownTicker(snap.uuid);
		}

		// Daily reward icons (what you would get for the next successful vote).
		RewardsFile rf = rewards != null ? rewards : new RewardsFile();
		PlayerVoteState ps;
		synchronized (lock) {
			ps = snap.uuid != null && state != null && state.players != null ? state.players.get(snap.uuid.toString()) : null;
		}
		int predictedStreak = predictStreakAfterNextVote(ps, utcToday());
		List<Reward> tier = dailyTierForStreakDay(rf, predictedStreak);
		List<Reward> dailyStacks = splitIntoStacks(tier, rf);

		// Only preview milestone rewards that can be claimed now or with the next vote.
		List<Milestone> milestones = rf.milestones != null ? rf.milestones : List.of();
		Set<String> claimed = (ps != null && ps.claimedMilestones != null) ? ps.claimedMilestones : Set.of();
		Milestone nextMilestone = null;
		int votesAfterNextVote = Math.max(0, snap.votes) + Math.max(1, snap.votePower);
		for (Milestone m : milestones) {
			if (m == null || m.minVotes <= 0) continue;
			if (claimed.contains(String.valueOf(m.minVotes))) continue;
			if (m.minVotes > votesAfterNextVote) continue;
			if (nextMilestone == null || m.minVotes < nextMilestone.minVotes) {
				nextMilestone = m;
			}
		}
		List<Reward> milestoneStacks = nextMilestone != null ? splitIntoStacks(nextMilestone.rewards, rf) : null;
		int milestoneMinVotes = nextMilestone != null ? nextMilestone.minVotes : 0;

		// Fill all 8 slots: daily items first, then milestone items with gold border.
		applyRewardSlots(cb, dailyStacks, milestoneStacks, milestoneMinVotes);
	}

	private static final int MAX_DAILY_REWARD_SLOTS = 6;
	private static final int MAX_MILESTONE_REWARD_SLOTS = 2;
	private static final int TOTAL_REWARD_SLOTS = 8;
	private static final ConcurrentHashMap<String, String> ITEM_DISPLAY_NAME_CACHE = new ConcurrentHashMap<>();

	private static final Color TOOLTIP_GOLD = new Color(255, 204, 0);
	private static final Color TOOLTIP_GRAY = new Color(180, 180, 180);
	private static final Color MILESTONE_GOLD = new Color(255, 200, 0);

	// NOTE: Never set .Background dynamically via cb.set() — Hytale breaks the rendering.
	// Milestone gold border is toggled via #RewardSlotXGold.Visible instead.

	/**
	 * Splits a list of rewards into individual inventory stacks, respecting per-item stack sizes.
	 * E.g. 50 Ore_Gold with stackSize 25 → two entries of 25 each.
	 */
	private static List<Reward> splitIntoStacks(List<Reward> rewards, RewardsFile rf) {
		if (rewards == null || rewards.isEmpty()) return List.of();
		Map<String, Integer> sizes = rf != null && rf.stackSizes != null ? rf.stackSizes : Map.of();
		int defaultSize = rf != null && rf.defaultStackSize > 0 ? rf.defaultStackSize : 99;

		List<Reward> result = new ArrayList<>();
		for (Reward r : rewards) {
			if (r == null || !"item".equalsIgnoreCase(r.type) || r.itemId == null || r.itemId.isBlank()) continue;
			String id = r.itemId.trim();
			int stackSize = sizes.getOrDefault(id, defaultSize);
			if (stackSize <= 0) stackSize = defaultSize;
			int remaining = Math.max(1, r.amount);
			while (remaining > 0) {
				Reward stack = new Reward();
				stack.type = r.type;
				stack.itemId = r.itemId;
				stack.displayName = r.displayName;
				stack.amount = Math.min(remaining, stackSize);
				result.add(stack);
				remaining -= stack.amount;
			}
		}
		return result;
	}

	/**
	 * Fills all 8 reward slots. Daily items first, then milestone items.
	 * Milestone items get a gold border (via Background) and a tooltip showing the milestone threshold.
	 * Empty slots keep the default dark background.
	 *
	 * @param dailyStacks    daily rewards already split into stacks
	 * @param milestoneStacks milestone rewards already split into stacks (may be null)
	 * @param milestoneMinVotes vote threshold for the milestone (for tooltip), 0 if none
	 */
	private static void applyRewardSlots(UICommandBuilder cb,
										 List<Reward> dailyStacks,
										 List<Reward> milestoneStacks,
										 int milestoneMinVotes) {
		// Clear all 8 slots (reset item, quantity, tooltip, gold border, and hide icon).
		for (int i = 1; i <= TOTAL_REWARD_SLOTS; i++) {
			String s = "#RewardSlot" + i;
			cb.set(s + "Gold.Visible", false);
			cb.set(s + "Qty.Text", "");
			cb.set(s + "Icon.ItemId", "");
			cb.set(s + "Icon.Visible", false);
			cb.set(s + "Icon.TooltipText", "");
			cb.set(s + "Icon.TooltipTextSpans", Message.raw(""));
		}

		int slot = 1;

		// --- Fill daily reward stacks ---
		if (dailyStacks != null) {
			for (Reward r : dailyStacks) {
				if (r == null) continue;
				if (!"item".equalsIgnoreCase(r.type)) continue;
				if (r.itemId == null || r.itemId.isBlank()) continue;
				if (slot > TOTAL_REWARD_SLOTS) break;

				String itemId = r.itemId.trim();
				int amount = Math.max(1, r.amount);
				String s = "#RewardSlot" + slot;
				cb.set(s + "Icon.Visible", true);
				cb.set(s + "Icon.ItemId", itemId);
				cb.set(s + "Qty.Text", amount > 1 ? String.valueOf(amount) : "");

				String displayName = displayRewardName(r, itemId);
				String tooltipText = amount > 1 ? (displayName + "  ×" + amount) : displayName;
				cb.set(s + "Icon.TooltipTextSpans",
						Message.raw(tooltipText).bold(true).color(TOOLTIP_GOLD));

				slot++;
			}
		}

		// --- Fill milestone reward stacks (gold border) ---
		if (milestoneStacks != null && !milestoneStacks.isEmpty()) {
			for (Reward r : milestoneStacks) {
				if (r == null) continue;
				if (!"item".equalsIgnoreCase(r.type)) continue;
				if (r.itemId == null || r.itemId.isBlank()) continue;
				if (slot > TOTAL_REWARD_SLOTS) break;

				String itemId = r.itemId.trim();
				int amount = Math.max(1, r.amount);
				String s = "#RewardSlot" + slot;

				// Gold border for milestone items (toggle overlay visibility).
				cb.set(s + "Gold.Visible", true);
				cb.set(s + "Icon.Visible", true);
				cb.set(s + "Icon.ItemId", itemId);
				cb.set(s + "Qty.Text", amount > 1 ? String.valueOf(amount) : "");

				// Tooltip with milestone info.
				String displayName = displayRewardName(r, itemId);
				String tooltip = amount > 1 ? (displayName + "  ×" + amount) : displayName;
				cb.set(s + "Icon.TooltipTextSpans", Message.raw(tooltip).bold(true).color(TOOLTIP_GOLD));

				slot++;
			}
		}
	}

	// ---- Events ----

	private void onPlayerReady(PlayerReadyEvent event) {
		Ref<EntityStore> ref = event.getPlayerRef();
		if (ref == null || !ref.isValid()) return;
		Store<EntityStore> store = ref.getStore();
		World world = store.getExternalData().getWorld();
		if (world == null) return;
		world.execute(() -> onPlayerReadyOnWorldThread(ref));
	}

	private void onPlayerReadyOnWorldThread(Ref<EntityStore> ref) {
		if (ref == null || !ref.isValid()) return;
		Store<EntityStore> store = ref.getStore();
		PlayerRef pr = store.getComponent(ref, PlayerRef.getComponentType());
		Player player = store.getComponent(ref, Player.getComponentType());
		if (pr == null || pr.getUuid() == null || player == null) return;
		final UUID uuid = pr.getUuid();
		final String username = pr.getUsername();

		VoteConfig cfg = config != null ? config : new VoteConfig();

		// Always fetch fresh status from the API so local state (authRequired, claimableDaily, etc.)
		// is up-to-date even if the join popup is disabled.
		// If joinPopupEnabled, we open the UI when auth or claim is needed.
		final boolean openPopup = cfg.joinPopupEnabled;
		long delayMs = Math.max(0, cfg.joinPopupDelaySeconds) * 1000L;
		HytaleServer.SCHEDULED_EXECUTOR.schedule(() -> {
			try {
				Ref<EntityStore> liveRef = ref;
				if (!liveRef.isValid()) return;
				Store<EntityStore> liveStore = liveRef.getStore();
				World w = liveStore.getExternalData().getWorld();
				if (w == null) return;
				CompletableFuture
						.supplyAsync(() -> callVoteStatusApi(buildStatusEndpoint(config), config, uuid, username), apiExecutor)
						.orTimeout(8, TimeUnit.SECONDS)
						.whenComplete((result, throwable) -> {
							w.execute(() -> {
								try {
									if (!liveRef.isValid()) return;
									PlayerRef livePr = liveStore.getComponent(liveRef, PlayerRef.getComponentType());
									Player livePlayer = liveStore.getComponent(liveRef, Player.getComponentType());
									if (livePr == null || livePr.getUuid() == null || livePlayer == null) return;
									// Guard against rare races where the entity changed between ready event and callback.
									if (!uuid.equals(livePr.getUuid())) return;
									applyStatusResultOnWorldThread(livePr, liveStore, liveRef, null, result, throwable, openPopup, false);
								} catch (Throwable ignored) {
								}
							});
						});
			} catch (Throwable ignored) {
			}
		}, delayMs, TimeUnit.MILLISECONDS);
	}

	private void onDisconnect(PlayerDisconnectEvent event) {
		PlayerRef pr = event.getPlayerRef();
		if (pr != null && pr.getUuid() != null) {
			lastApiCheckMillis.remove(pr.getUuid());
			lastAuthChatNoticeMillis.remove(pr.getUuid());
			busyByUser.remove(pr.getUuid());
			unregisterPage(pr.getUuid());
		}
	}

	// ---- IO ----

	private void loadAll() {
		synchronized (lock) {
			this.config = loadOrDefault(configPath, VoteConfig.class, new VoteConfig());
			this.rewards = loadRewards(rewardsPath);
			this.state = loadOrDefault(statePath, VoteStateFile.class, new VoteStateFile());
			if (this.state.players == null) this.state.players = new LinkedHashMap<>();
			if (this.rewards.daily == null) this.rewards.daily = new ArrayList<>();
			if (this.rewards.milestones == null) this.rewards.milestones = new ArrayList<>();
		}
	}

	/**
	 * Loads rewards.json with backwards-compatible migration.
	 *
	 * Old format:  "daily": [ {Reward}, {Reward}, ... ]
	 * New format:  "daily": [ [ {Reward}, ... ], [ {Reward}, ... ], ... ]
	 */
	private RewardsFile loadRewards(Path path) {
		try {
			if (path == null || !Files.exists(path)) return new RewardsFile();
			JsonNode root = JSON.readTree(path.toFile());
			if (root == null) return new RewardsFile();

			JsonNode dailyNode = root.get("daily");
			if (dailyNode != null && dailyNode.isArray() && dailyNode.size() > 0) {
				JsonNode first = dailyNode.get(0);
				// v1: array of objects
				if (first != null && first.isObject()) {
					RewardsFileV1 v1 = JSON.treeToValue(root, RewardsFileV1.class);
					RewardsFile rf = new RewardsFile();
					if (v1 != null) {
						if (v1.daily != null && !v1.daily.isEmpty()) {
							rf.daily.add(new ArrayList<>(v1.daily)); // treat as "day 1" tier
						}
						if (v1.milestones != null) {
							rf.milestones = v1.milestones;
						}
					}
					// Best-effort write-back migration.
					try {
						JSON.writerWithDefaultPrettyPrinter().writeValue(path.toFile(), rf);
						getLogger().at(Level.INFO).log("[vote] migrated rewards.json daily format -> tiered daily rewards");
					} catch (Throwable ignored) {
					}
					return validateRewards(rf);
				}
			}

			RewardsFile rf = JSON.treeToValue(root, RewardsFile.class);
			return rf != null ? validateRewards(rf) : new RewardsFile();
		} catch (Throwable t) {
			getLogger().at(Level.WARNING).withCause(t).log("[vote] failed to load rewards.json, using defaults");
			return new RewardsFile();
		}
	}

	/**
	 * Validates the loaded rewards.
	 * After stack-size splitting, daily items may use at most {@link #MAX_DAILY_REWARD_SLOTS} slots (6)
	 * and milestones at most {@link #MAX_MILESTONE_REWARD_SLOTS} slots (2), for a combined max of
	 * {@link #TOTAL_REWARD_SLOTS} (8). Warnings are logged if limits are exceeded.
	 */
	private RewardsFile validateRewards(RewardsFile rf) {
		if (rf == null) return new RewardsFile();
		// Validate daily tiers — check slot count AFTER stack splitting.
		if (rf.daily != null) {
			for (int tierIdx = 0; tierIdx < rf.daily.size(); tierIdx++) {
				List<Reward> tier = rf.daily.get(tierIdx);
				if (tier == null) continue;
				List<Reward> split = splitIntoStacks(tier, rf);
				if (split.size() > MAX_DAILY_REWARD_SLOTS) {
					getLogger().at(Level.WARNING).log(
							"[vote] rewards.json daily tier %d needs %d slots after stack splitting (max %d) — UI will truncate",
							tierIdx + 1, split.size(), MAX_DAILY_REWARD_SLOTS);
				}
			}
		}
		// Validate milestone rewards — check slot count AFTER stack splitting.
		if (rf.milestones != null) {
			for (int msIdx = 0; msIdx < rf.milestones.size(); msIdx++) {
				Milestone m = rf.milestones.get(msIdx);
				if (m == null || m.rewards == null) continue;
				List<Reward> split = splitIntoStacks(m.rewards, rf);
				if (split.size() > MAX_MILESTONE_REWARD_SLOTS) {
					getLogger().at(Level.WARNING).log(
							"[vote] rewards.json milestone %d (minVotes=%d) needs %d slots after stack splitting (max %d) — UI will truncate",
							msIdx + 1, m.minVotes, split.size(), MAX_MILESTONE_REWARD_SLOTS);
				}
			}
		}
		return rf;
	}

	private void saveState() {
		synchronized (lock) {
			try {
				Files.createDirectories(statePath.getParent());
				JSON.writerWithDefaultPrettyPrinter().writeValue(statePath.toFile(), state);
			} catch (Exception e) {
				getLogger().at(Level.WARNING).withCause(e).log("[vote] failed to save state at %s", statePath.toAbsolutePath().toString());
			}
		}
	}

	private void ensureDefault(Path path, String resource) {
		try {
			if (Files.exists(path)) return;
			Files.createDirectories(path.getParent());
			try (InputStream in = VotePlugin.class.getResourceAsStream(resource)) {
				if (in == null) {
					getLogger().at(Level.WARNING).log("[vote] default resource missing: %s", resource);
					return;
				}
				Files.copy(in, path, StandardCopyOption.REPLACE_EXISTING);
			}
			getLogger().at(Level.INFO).log("[vote] created default file: %s", path.toAbsolutePath().toString());
		} catch (Throwable t) {
			getLogger().at(Level.WARNING).withCause(t).log("[vote] failed to create default file: %s", String.valueOf(path));
		}
	}

	private static <T> T loadOrDefault(Path path, Class<T> type, T def) {
		try {
			if (path != null && Files.exists(path)) {
				T v = JSON.readValue(path.toFile(), type);
				return v != null ? v : def;
			}
		} catch (Throwable ignored) {
		}
		return def;
	}

	// ---- API ----

	private static URI buildVoteEndpoint(VoteConfig cfg) {
		if (cfg == null || cfg.endpoint == null || cfg.endpoint.isBlank()) return null;
		String base = cfg.endpoint.trim();
		if (!base.endsWith("/")) base = base + "/";
		return URI.create(base + "server/vote");
	}

	private static URI buildStatusEndpoint(VoteConfig cfg) {
		if (cfg == null || cfg.endpoint == null || cfg.endpoint.isBlank()) return null;
		String base = cfg.endpoint.trim();
		if (!base.endsWith("/")) base = base + "/";
		return URI.create(base + "server/vote/status");
	}

	private static URI buildAuthStartEndpoint(VoteConfig cfg) {
		if (cfg == null || cfg.endpoint == null || cfg.endpoint.isBlank()) return null;
		String base = cfg.endpoint.trim();
		if (!base.endsWith("/")) base = base + "/";
		return URI.create(base + "server/vote/auth/start");
	}

	private static URI buildClaimEndpoint(VoteConfig cfg) {
		if (cfg == null || cfg.endpoint == null || cfg.endpoint.isBlank()) return null;
		String base = cfg.endpoint.trim();
		if (!base.endsWith("/")) base = base + "/";
		return URI.create(base + "server/vote/claim");
	}

	private static URI buildMilestoneClaimEndpoint(VoteConfig cfg) {
		if (cfg == null || cfg.endpoint == null || cfg.endpoint.isBlank()) return null;
		String base = cfg.endpoint.trim();
		if (!base.endsWith("/")) base = base + "/";
		return URI.create(base + "server/vote/milestone/claim");
	}

	private static URI buildLeaderboardEndpoint(VoteConfig cfg) {
		if (cfg == null || cfg.endpoint == null || cfg.endpoint.isBlank()) return null;
		String base = cfg.endpoint.trim();
		if (!base.endsWith("/")) base = base + "/";
		return URI.create(base + "server/vote/leaderboard");
	}

	private static URI buildRewardLogEndpoint(VoteConfig cfg) {
		if (cfg == null || cfg.endpoint == null || cfg.endpoint.isBlank()) return null;
		String base = cfg.endpoint.trim();
		if (!base.endsWith("/")) base = base + "/";
		return URI.create(base + "server/vote/reward-log");
	}

	private VoteStatusApiResult callVoteStatusApi(URI uri, VoteConfig cfg, UUID uuid, String playerName) {
		try {
			if (uri == null) {
				return new VoteStatusApiResult(400, 0, 0, 0, 0, 1, false, "", 0L, Set.of());
			}
			String token = cfg != null ? cfg.bearerToken : null;
			String vanity = cfg != null && cfg.vanityUrl != null ? cfg.vanityUrl.trim() : "";
			String safeName = playerName != null ? playerName.trim() : "";
			safeName = safeName.replace("\\", "\\\\").replace("\"", "\\\"");
			String payload = "{\"uuid\":\"" + uuid + "\",\"vanityUrl\":\"" + vanity + "\""
					+ (safeName.isBlank() ? "" : ",\"name\":\"" + safeName + "\"")
					+ "}";
			HttpRequest req = HttpRequest.newBuilder(uri)
					.timeout(java.time.Duration.ofSeconds(8))
					.header("Content-Type", "application/json")
					.header("Authorization", "Bearer " + (token != null ? token : ""))
					.POST(HttpRequest.BodyPublishers.ofString(payload))
					.build();
			HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
			logApiResponse("status", resp.statusCode());
			int votes = 0;
			int claimableDaily = 0;
			int nextEligibleSeconds = 0;
			int voteStreak = 0;
			int votePower = 1;
			boolean authRequired = false;
			String authUrl = "";
			long authUrlExpiresAtMillis = 0L;
			Set<Integer> claimedMilestones = new HashSet<>();
			try {
				if (resp.body() != null && !resp.body().isBlank()) {
					var node = JSON.readTree(resp.body());
					if (node != null) {
						if (node.has("votes") && node.get("votes").canConvertToInt()) {
							votes = node.get("votes").asInt();
						}
						if (node.has("claimableDaily") && node.get("claimableDaily").canConvertToInt()) {
							claimableDaily = node.get("claimableDaily").asInt();
						}
						if (node.has("nextEligibleSeconds") && node.get("nextEligibleSeconds").canConvertToInt()) {
							nextEligibleSeconds = node.get("nextEligibleSeconds").asInt();
						}
						if (node.has("voteStreak") && node.get("voteStreak").canConvertToInt()) {
							voteStreak = node.get("voteStreak").asInt();
						}
						if (node.has("votePower") && node.get("votePower").canConvertToInt()) {
							votePower = node.get("votePower").asInt();
						}
						if (node.has("authRequired") && node.get("authRequired").isBoolean()) {
							authRequired = node.get("authRequired").asBoolean();
						}
						if (node.has("authUrl") && node.get("authUrl").isTextual()) {
							authUrl = node.get("authUrl").asText();
						}
						if (node.has("authUrlExpiresAtMillis") && node.get("authUrlExpiresAtMillis").canConvertToLong()) {
							authUrlExpiresAtMillis = node.get("authUrlExpiresAtMillis").asLong();
						}
						if (node.has("claimedMilestones") && node.get("claimedMilestones").isArray()) {
							for (var elem : node.get("claimedMilestones")) {
								if (elem.canConvertToInt()) {
									claimedMilestones.add(elem.asInt());
								}
							}
						}
					}
				}
			} catch (Throwable ignored) {
			}
			return new VoteStatusApiResult(resp.statusCode(), votes, claimableDaily, nextEligibleSeconds, voteStreak, votePower, authRequired, authUrl, authUrlExpiresAtMillis, claimedMilestones);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	private AuthStartApiResult callAuthStartApi(URI uri, VoteConfig cfg, UUID uuid, String usernameLower) {
		try {
			if (uri == null) {
				return new AuthStartApiResult(400, "", 0, 0L);
			}
			String token = cfg != null ? cfg.bearerToken : null;
			String vanity = cfg != null && cfg.vanityUrl != null ? cfg.vanityUrl.trim() : "";
			String name = usernameLower != null ? usernameLower.trim().toLowerCase() : "";
			String payload = "{\"uuid\":\"" + uuid + "\",\"vanityUrl\":\"" + vanity + "\",\"name\":\"" + name + "\"}";
			HttpRequest req = HttpRequest.newBuilder(uri)
					.timeout(java.time.Duration.ofSeconds(8))
					.header("Content-Type", "application/json")
					.header("Authorization", "Bearer " + (token != null ? token : ""))
					.POST(HttpRequest.BodyPublishers.ofString(payload))
					.build();
			HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
			logApiResponse("authStart", resp.statusCode());
			String authUrl = "";
			int expiresSeconds = 0;
			try {
				if (resp.body() != null && !resp.body().isBlank()) {
					var node = JSON.readTree(resp.body());
					if (node != null) {
						if (node.has("authUrl") && node.get("authUrl").isTextual()) {
							authUrl = node.get("authUrl").asText();
						}
						if (node.has("expiresSeconds") && node.get("expiresSeconds").canConvertToInt()) {
							expiresSeconds = node.get("expiresSeconds").asInt();
						}
					}
				}
			} catch (Throwable ignored) {
			}
			long expiresAtMillis = expiresSeconds > 0 ? (System.currentTimeMillis() + (expiresSeconds * 1000L)) : 0L;
			return new AuthStartApiResult(resp.statusCode(), authUrl, expiresSeconds, expiresAtMillis);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	private VoteDirectApiResult callVoteDirectApi(URI uri, VoteConfig cfg, UUID uuid) {
		try {
			if (uri == null) {
				return new VoteDirectApiResult(400, 0, 0, 1);
			}
			String token = cfg != null ? cfg.bearerToken : null;
			String vanity = cfg != null && cfg.vanityUrl != null ? cfg.vanityUrl.trim() : "";
			String payload = "{\"uuid\":\"" + uuid + "\",\"vanityUrl\":\"" + vanity + "\"}";
			HttpRequest req = HttpRequest.newBuilder(uri)
					.timeout(java.time.Duration.ofSeconds(8))
					.header("Content-Type", "application/json")
					.header("Authorization", "Bearer " + (token != null ? token : ""))
					.POST(HttpRequest.BodyPublishers.ofString(payload))
					.build();
			HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
			logApiResponse("vote", resp.statusCode());
			int votes = 0;
			int voteStreak = 0;
			int votePower = 1;
			try {
				if (resp.body() != null && !resp.body().isBlank()) {
					var node = JSON.readTree(resp.body());
					if (node != null) {
						if (node.has("votes") && node.get("votes").canConvertToInt()) {
							votes = node.get("votes").asInt();
						}
						if (node.has("voteStreak") && node.get("voteStreak").canConvertToInt()) {
							voteStreak = node.get("voteStreak").asInt();
						}
						if (node.has("votePower") && node.get("votePower").canConvertToInt()) {
							votePower = node.get("votePower").asInt();
						}
					}
				}
			} catch (Throwable ignored) {
			}
			return new VoteDirectApiResult(resp.statusCode(), votes, voteStreak, votePower);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	private VoteClaimApiResult callVoteClaimApi(URI uri, VoteConfig cfg, UUID uuid) {
		try {
			if (uri == null) {
				return new VoteClaimApiResult(400, 0, 0, 0, 1, List.of());
			}
			String token = cfg != null ? cfg.bearerToken : null;
			String vanity = cfg != null && cfg.vanityUrl != null ? cfg.vanityUrl.trim() : "";
			String payload = "{\"uuid\":\"" + uuid + "\",\"vanityUrl\":\"" + vanity + "\"}";
			HttpRequest req = HttpRequest.newBuilder(uri)
					.timeout(java.time.Duration.ofSeconds(12))
					.header("Content-Type", "application/json")
					.header("Authorization", "Bearer " + (token != null ? token : ""))
					.POST(HttpRequest.BodyPublishers.ofString(payload))
					.build();
			HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
			logApiResponse("claim", resp.statusCode());
			int votes = 0;
			int claimedDays = 0;
			int voteStreak = 0;
			int votePower = 1;
			List<String> claimedDayKeys = new ArrayList<>();
			try {
				if (resp.body() != null && !resp.body().isBlank()) {
					var node = JSON.readTree(resp.body());
					if (node != null) {
						if (node.has("votes") && node.get("votes").canConvertToInt()) votes = node.get("votes").asInt();
						if (node.has("claimedDays") && node.get("claimedDays").canConvertToInt()) claimedDays = node.get("claimedDays").asInt();
						if (node.has("voteStreak") && node.get("voteStreak").canConvertToInt()) voteStreak = node.get("voteStreak").asInt();
						if (node.has("votePower") && node.get("votePower").canConvertToInt()) votePower = node.get("votePower").asInt();
						if (node.has("claimedDayKeys") && node.get("claimedDayKeys").isArray()) {
							for (var el : node.get("claimedDayKeys")) {
								if (el.isTextual()) claimedDayKeys.add(el.asText());
							}
						}
					}
				}
			} catch (Throwable ignored) {
			}
			return new VoteClaimApiResult(resp.statusCode(), votes, claimedDays, voteStreak, votePower, claimedDayKeys);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	private VoteLeaderboardApiResult callVoteLeaderboardApi(URI uri, VoteConfig cfg, UUID uuid) {
		try {
			if (uri == null) {
				return new VoteLeaderboardApiResult(400, List.of());
			}
			String token = cfg != null ? cfg.bearerToken : null;
			String vanity = cfg != null && cfg.vanityUrl != null ? cfg.vanityUrl.trim() : "";
			String payload = "{\"uuid\":\"" + uuid + "\",\"vanityUrl\":\"" + vanity + "\"}";
			HttpRequest req = HttpRequest.newBuilder(uri)
					.timeout(java.time.Duration.ofSeconds(8))
					.header("Content-Type", "application/json")
					.header("Authorization", "Bearer " + (token != null ? token : ""))
					.POST(HttpRequest.BodyPublishers.ofString(payload))
					.build();
			HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
			logApiResponse("leaderboard", resp.statusCode());

			List<LeaderboardApiEntry> entries = new ArrayList<>();
			try {
				if (resp.body() != null && !resp.body().isBlank()) {
					var node = JSON.readTree(resp.body());
					if (node != null) {
						JsonNode arr = node.get("entries");
						if (arr != null && arr.isArray()) {
							for (JsonNode elem : arr) {
								if (elem == null || !elem.isObject()) continue;
								int rank = elem.has("rank") && elem.get("rank").canConvertToInt()
										? elem.get("rank").asInt()
										: (entries.size() + 1);
								String playerUuid = elem.has("playerUuid") && elem.get("playerUuid").isTextual()
										? elem.get("playerUuid").asText()
										: "";
								String playerName = elem.has("playerName") && elem.get("playerName").isTextual()
										? elem.get("playerName").asText()
										: "";
								int votes = elem.has("votes") && elem.get("votes").canConvertToInt()
										? elem.get("votes").asInt()
										: 0;
								entries.add(new LeaderboardApiEntry(
										Math.max(1, rank),
										playerUuid != null ? playerUuid.trim() : "",
										playerName != null ? playerName.trim() : "",
										Math.max(0, votes)
								));
							}
						}
					}
				}
			} catch (Throwable ignored) {
			}
			return new VoteLeaderboardApiResult(resp.statusCode(), entries);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	/**
	 * Fire-and-forget: sends a reward audit log to the API so server owners can
	 * see which items each player received. Runs on the apiExecutor.
	 *
	 * @param source  "server-vote" (direct in-game) or "website-claim" (claim pickup)
	 * @param dayKey  YYYY-MM-DD
	 * @param items   Map of itemId -> amount
	 */
	private void sendRewardLogAsync(UUID uuid, String source, String dayKey, Map<String, Integer> items) {
		if (items == null || items.isEmpty()) return;
		VoteConfig cfg = config;
		URI uri = buildRewardLogEndpoint(cfg);
		if (uri == null) return;
		String token = cfg != null ? cfg.bearerToken : null;
		String vanity = cfg != null && cfg.vanityUrl != null ? cfg.vanityUrl.trim() : "";

		// Build items JSON array
		StringBuilder itemsJson = new StringBuilder("[");
		boolean first = true;
		for (Map.Entry<String, Integer> e : items.entrySet()) {
			if (!first) itemsJson.append(",");
			first = false;
			itemsJson.append("{\"itemId\":\"")
					.append(e.getKey().replace("\"", "\\\""))
					.append("\",\"amount\":")
					.append(e.getValue())
					.append("}");
		}
		itemsJson.append("]");

		String payload = "{\"uuid\":\"" + uuid
				+ "\",\"vanityUrl\":\"" + vanity
				+ "\",\"source\":\"" + source
				+ "\",\"dayKey\":\"" + dayKey
				+ "\",\"items\":" + itemsJson
				+ "}";

		CompletableFuture.runAsync(() -> {
			try {
				HttpRequest req = HttpRequest.newBuilder(uri)
						.timeout(java.time.Duration.ofSeconds(8))
						.header("Content-Type", "application/json")
						.header("Authorization", "Bearer " + (token != null ? token : ""))
						.POST(HttpRequest.BodyPublishers.ofString(payload))
						.build();
				HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
				logApiResponse("reward-log", resp.statusCode());
			} catch (Throwable t) {
				try {
					getLogger().at(Level.WARNING).log("[vote] reward-log failed uuid=%s dayKey=%s err=%s",
							uuid.toString(), dayKey, t.getMessage());
				} catch (Throwable ignored) {
				}
			}
		}, apiExecutor);
	}

	private static String formatDuration(long ms) {
		if (ms <= 0) return "0s";
		long s = ms / 1000;
		long h = s / 3600;
		long m = (s % 3600) / 60;
		long sec = s % 60;
		if (h > 0) return h + "h " + m + "m";
		if (m > 0) return m + "m " + sec + "s";
		return sec + "s";
	}

	// ---- Data model ----

	public static final class VoteConfig {
		public String endpoint = "https://api.hytl.de/api/v1/";
		public String bearerToken = "REPLACE_WITH_TOKEN";
		public String vanityUrl = "myserver123";
		public String command = "vote";
		public int voteCooldownSeconds = 86400;
		public boolean joinPopupEnabled = true;
		public int joinPopupDelaySeconds = 4;
		/** If true, daily rewards scale with consecutive vote days (streak). If false, always tier 1. */
		public boolean streakEnabled = true;
	}

	public static final class RewardsFile {
		/**
		 * Daily streak rewards.
		 * Index 0 = day 1, index 1 = day 2, ...
		 */
		public List<List<Reward>> daily = new ArrayList<>();
		public List<Milestone> milestones = new ArrayList<>();
		/**
		 * Per-item maximum stack sizes (e.g. "Ore_Gold" → 25).
		 * Items not listed here use {@link #defaultStackSize}.
		 */
		public Map<String, Integer> stackSizes = new LinkedHashMap<>();
		/** Default stack size for items not listed in {@link #stackSizes}. */
		public int defaultStackSize = 99;
	}

	/**
	 * Backwards-compatible model for legacy rewards.json (daily was a flat list).
	 */
	public static final class RewardsFileV1 {
		public List<Reward> daily = new ArrayList<>();
		public List<Milestone> milestones = new ArrayList<>();
	}

	public static final class Reward {
		public String type = "item";
		public String itemId = "";
		public String displayName = "";
		public int amount = 1;
	}

	public static final class Milestone {
		public int minVotes = 0;
		public List<Reward> rewards = new ArrayList<>();
	}

	public static final class VoteStateFile {
		public Map<String, PlayerVoteState> players = new LinkedHashMap<>();
	}

	public static final class PlayerVoteState {
		public long lastVoteCheckMillis = 0L;
		public int lastVotes = 0;
		public int voteStreakDays = 0;
		public String lastDailyRewardDate = "";
		public Set<String> claimedMilestones = ConcurrentHashMap.newKeySet();

		// server-authoritative status cache (for offline votes + auth)
		public long lastStatusCheckMillis = 0L;
		public int lastVotePower = 1;
		public int lastClaimableDaily = 0;
		public int lastNextEligibleSeconds = 0;
		public boolean lastAuthRequired = false;
		public String lastAuthUrl = "";
		public long lastAuthUrlExpiresAtMillis = 0L;
	}

	public record VoteSnapshot(
			UUID uuid,
			String username,
			String vanityUrl,
			String voteUrl,
			int votes,
			int votePower,
			boolean eligible,
			long remainingMs
			,
			int claimableDaily,
			boolean authRequired,
			String authUrl,
			long authUrlExpiresAtMillis,
			boolean busy,
			String busyText
	) {
	}

	private static final class BusyState {
		boolean inFlight;
		String text;
	}

	private record VoteStatusApiResult(
			int httpStatus,
			int votes,
			int claimableDaily,
			int nextEligibleSeconds,
			int voteStreak,
			int votePower,
			boolean authRequired,
			String authUrl,
			long authUrlExpiresAtMillis,
			Set<Integer> claimedMilestones
	) {
	}

	private record AuthStartApiResult(
			int httpStatus,
			String authUrl,
			int expiresSeconds,
			long authUrlExpiresAtMillis
	) {
	}

	private record VoteDirectApiResult(
			int httpStatus,
			int votes,
			int voteStreak,
			int votePower
	) {
	}

	private record VoteClaimApiResult(
			int httpStatus,
			int votes,
			int claimedDays,
			int voteStreak,
			int votePower,
			List<String> claimedDayKeys
	) {
	}

	private record LeaderboardApiEntry(
			int rank,
			String playerUuid,
			String playerName,
			int votes
	) {
	}

	private record VoteLeaderboardApiResult(
			int httpStatus,
			List<LeaderboardApiEntry> entries
	) {
	}
}
