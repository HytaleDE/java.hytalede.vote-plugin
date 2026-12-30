package de.hytalede.vote.hytale;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hypixel.hytale.common.semver.Semver;
import com.hypixel.hytale.common.semver.SemverRange;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VotePluginTest {
	private static final ObjectMapper JSON = new ObjectMapper();

	@Test
	void manifestTargetsTheSupportedServerRelease() throws IOException {
		var manifest = JSON.readTree(getClass().getResource("/manifest.json"));
		var range = SemverRange.fromString(manifest.path("ServerVersion").asText());
		assertTrue(range.satisfies(Semver.fromString("0.8.3")));
		assertFalse(range.satisfies(Semver.fromString("0.8.2")));
		assertFalse(range.satisfies(Semver.fromString("0.9.0-pre.2")));
		assertFalse(range.satisfies(Semver.fromString("0.9.0")));
		assertEquals(VotePlugin.class.getName(), manifest.path("Main").asText());
		assertTrue(manifest.path("IncludesAssetPack").asBoolean());
		for (var page : List.of("Server", "Rewards", "Leaderboard")) {
			assertNotNull(getClass().getResource("/Common/UI/Custom/Pages/HytaleDE_Vote" + page + ".ui"));
		}
	}

	@Test
	void defaultsContainNoLiveToken() throws IOException {
		var config = JSON.readValue(getClass().getResource("/config.json"), VotePlugin.VoteConfig.class);
		assertEquals("REPLACE_WITH_TOKEN", config.bearerToken);
		assertEquals("vote", config.command);
	}

	@Test
	void dailyRewardsAccumulateAcrossClaimedDays() throws IOException {
		var rewards = JSON.readValue(getClass().getResource("/rewards.json"), VotePlugin.RewardsFile.class);
		assertEquals(30, rewards.daily.size());
		assertEquals(14, VotePlugin.computeRewardsForStreak(rewards, 2, 2).get("Ore_Copper"));
		assertTrue(VotePlugin.computeRewardsForStreak(rewards, 2, 0).isEmpty());
		assertEquals(VotePlugin.computeRewardsForStreak(rewards, 30, 1),
				VotePlugin.computeRewardsForStreak(rewards, 31, 1));
	}
}
