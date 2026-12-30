package ai.frankrail.nav.server;

import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.NavGraphCodec;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavPlanResult;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavRouter;
import ai.frankrail.nav.core.TransitMode;
import ai.frankrail.nav.core.TravelProfile;
import ai.frankrail.nav.net.ClientCacheConfig;
import ai.frankrail.nav.net.NavClientProtocolHelper;
import ai.frankrail.nav.net.NavStateCodec;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies:
 * 1) {@link ClientCacheConfig} persistence & reload of full {@link NavPreferences} + {@link HudStyle}
 *    and 100% backward compatibility with legacy {@code client.json} files lacking preference keys.
 * 2) {@link NavPreferences} strictly forbids ALL transit modes when {@code DRIVE_ONLY} or {@code WALK_ONLY}
 *    is active, and honors {@code avoidBoat} alongside all other transit avoidance toggles.
 * 3) End-to-end M-map {@code "navigate_to"} command payloads ({@code update_prefs} + {@code start}) match
 *    the exact JSON schema parsed by the running {@code PlayerNavManager.handleClientCommand} and honor
 *    {@code DRIVE_ONLY} / {@code avoidMetro} / {@code avoidHsr} / {@code avoidAirplane} / {@code avoidBoat}
 *    against the real compiled {@code world2} {@code nav_graph.bin.gz}.
 * 4) Stale/default {@code S2C_NAV_STATE} packets never clobber saved local preferences, and chat
 *    {@code /nav mode|avoid|style} commands mirror cleanly into local preferences.
 */
final class NavPrefsAndMapActionTest {

    @Test
    void clientCacheConfigPersistsReloadsPrefsAndHandlesLegacyJson(@TempDir Path tempDir) throws Exception {
        // 1. Legacy client.json without preference keys must load cleanly with safe defaults
        Path legacyFile = tempDir.resolve("legacy_client.json");
        Files.writeString(legacyFile,
                "{\"mapLabelMode\":\"NONE\",\"cacheExpireDays\":14,\"maxTileCacheMb\":128,\"maxHistoryEntries\":25}",
                StandardCharsets.UTF_8);

        assertFalse(ClientCacheConfig.hasStoredPreferences(legacyFile),
                "Legacy client.json without pref keys must report hasStoredPreferences=false");
        ClientCacheConfig legacyLoaded = ClientCacheConfig.load(legacyFile);
        assertEquals(ClientCacheConfig.MODE_NONE, legacyLoaded.mapLabelMode());
        assertEquals(14, legacyLoaded.cacheExpireDays());
        assertEquals(128, legacyLoaded.maxTileCacheMb());
        assertEquals(25, legacyLoaded.maxHistoryEntries());
        assertEquals(NavPreferences.defaults(), legacyLoaded.navPreferences());
        assertEquals(TravelProfile.DRIVE_ONLY, legacyLoaded.directSubProfile());
        assertEquals(HudStyle.STANDARD, legacyLoaded.hudStyle());

        // 2. Full custom NavPreferences + directSubProfile + hudStyle round-trip through client.json
        NavPreferences customPrefs = new NavPreferences(
                TravelProfile.DRIVE_ONLY,
                true,  // avoidHsr
                true,  // avoidAirplane
                true,  // avoidMetro
                false, // avoidLightRail
                true,  // avoidBus
                true,  // avoidBoat
                true,  // avoidCableCar
                true,  // fewerTransfers
                true   // allowOffroadWheels
        );
        Path cfgFile = tempDir.resolve("client.json");
        ClientCacheConfig saved = ClientCacheConfig.defaults()
                .withMapLabelMode("NONE")
                .withCacheExpireDays(90)
                .withPreferences(customPrefs, TravelProfile.WALK_ONLY, HudStyle.MINIMAL);
        saved.save(cfgFile);

        assertTrue(ClientCacheConfig.hasStoredPreferences(cfgFile),
                "Saved client.json must report hasStoredPreferences=true");
        ClientCacheConfig reloaded = ClientCacheConfig.load(cfgFile);
        assertEquals(saved, reloaded);
        assertEquals(TravelProfile.DRIVE_ONLY, reloaded.navPreferences().profile());
        assertTrue(reloaded.navPreferences().avoidHsr());
        assertTrue(reloaded.navPreferences().avoidAirplane());
        assertTrue(reloaded.navPreferences().avoidMetro());
        assertFalse(reloaded.navPreferences().avoidLightRail());
        assertTrue(reloaded.navPreferences().avoidBus());
        assertTrue(reloaded.navPreferences().avoidBoat());
        assertTrue(reloaded.navPreferences().avoidCableCar());
        assertTrue(reloaded.navPreferences().fewerTransfers());
        assertTrue(reloaded.navPreferences().allowOffroadWheels());
        assertEquals(TravelProfile.WALK_ONLY, reloaded.directSubProfile());
        assertEquals(HudStyle.MINIMAL, reloaded.hudStyle());
    }

    @Test
    void driveOnlyAndWalkOnlyStrictlyForbidAllTransitModesAndAvoidBoatWorks() {
        NavPreferences driveOnly = NavPreferences.driveOnly();
        NavPreferences walkOnly = NavPreferences.walkOnly();
        assertFalse(driveOnly.allowsAnyTransitMode(), "DRIVE_ONLY must forbid every transit mode");
        assertFalse(walkOnly.allowsAnyTransitMode(), "WALK_ONLY must forbid every transit mode");
        for (TransitMode m : TransitMode.values()) {
            assertFalse(driveOnly.allowsMode(m), "DRIVE_ONLY must forbid " + m);
            assertFalse(walkOnly.allowsMode(m), "WALK_ONLY must forbid " + m);
        }

        NavPreferences noBoat = NavPreferences.defaults().withAvoidBoat(true);
        assertFalse(noBoat.allowsMode(TransitMode.BOAT), "avoidBoat=true must forbid BOAT");
        assertTrue(noBoat.allowsMode(TransitMode.METRO));
        assertTrue(noBoat.allowsAnyTransitMode());
    }

    @Test
    void mMapNavigateToCommandsCarryExactPlayerNavManagerSchemaAndHonorPrefsEndToEnd() throws Exception {
        Path graphPath = Path.of("src/main/resources/assets/frankrail_nav/data/nav_graph.bin.gz");
        assertTrue(Files.exists(graphPath), "Compiled nav_graph.bin.gz must exist");
        NavGraph graph;
        try (InputStream in = Files.newInputStream(graphPath)) {
            graph = NavGraphCodec.loadFromGzip(in);
        }

        // Case A: User selected DRIVE_ONLY (pure car) + avoidBoat/avoidMetro/avoidHsr/avoidAirplane,
        // then right-clicked M-map -> "Navigate Here" to 心湖·古城快速路 (2320, 37, -5157) from 鲤城 (-3710, 48, -4370)
        NavPreferences drivePrefs = NavPreferences.driveOnly()
                .withAvoidMetro(true)
                .withAvoidHsr(true)
                .withAvoidAirplane(true)
                .withAvoidBoat(true);

        List<JsonObject> cmds = NavClientProtocolHelper.buildStartCommands(
                2320.0, 37.0, -5157.0, "心湖·古城快速路", 0,
                HudStyle.FULL, drivePrefs,
                new double[]{-3710.0, 48.0, -4370.0},
                List.of(new NavClientProtocolHelper.ViaCoord(0.0, 65.0, -4600.0, "中转"))
        );

        assertEquals(2, cmds.size(), "M-map navigate_to must emit [update_prefs, start] in order");
        JsonObject updateCmd = cmds.get(0);
        JsonObject startCmd = cmds.get(1);

        // Verify exact C2S op & field names read verbatim by running PlayerNavManager.handleClientCommand
        assertEquals("update_prefs", updateCmd.get("op").getAsString());
        assertTrue(updateCmd.get("client_hud").getAsBoolean());
        assertEquals("FULL", updateCmd.get("style").getAsString());
        assertTrue(updateCmd.has("prefs") && updateCmd.get("prefs").isJsonObject());

        assertEquals("start", startCmd.get("op").getAsString());
        assertTrue(startCmd.get("client_hud").getAsBoolean());
        assertEquals(2320.0, startCmd.get("dest_x").getAsDouble(), 1e-6);
        assertEquals(37.0, startCmd.get("dest_y").getAsDouble(), 1e-6);
        assertEquals(-5157.0, startCmd.get("dest_z").getAsDouble(), 1e-6);
        assertEquals("心湖·古城快速路", startCmd.get("dest_label").getAsString());
        assertEquals(0, startCmd.get("route_index").getAsInt());
        assertEquals("FULL", startCmd.get("style").getAsString());
        assertTrue(startCmd.has("prefs") && startCmd.get("prefs").isJsonObject());

        // Feed BOTH payloads through exact server parser (NavStateCodec.decodePreferences)
        NavPreferences serverPrefsFromUpdate = NavStateCodec.decodePreferences(updateCmd.getAsJsonObject("prefs"));
        NavPreferences serverPrefsFromStart = NavStateCodec.decodePreferences(startCmd.getAsJsonObject("prefs"));
        assertEquals(drivePrefs, serverPrefsFromUpdate);
        assertEquals(drivePrefs, serverPrefsFromStart);

        // Run server NavRouter.plan using parsed server prefs -> MUST be 100% pure driving, 0 transit!
        NavPlanResult drivePlan = NavRouter.plan(
                graph,
                startCmd.get("start_x").getAsDouble(),
                startCmd.get("start_y").getAsDouble(),
                startCmd.get("start_z").getAsDouble(),
                startCmd.get("dest_x").getAsDouble(),
                startCmd.get("dest_y").getAsDouble(),
                startCmd.get("dest_z").getAsDouble(),
                startCmd.get("dest_label").getAsString(),
                serverPrefsFromStart
        );
        assertTrue(drivePlan.ok(), "DRIVE_ONLY from 鲤城 to 心湖·光福大道 must succeed: " + drivePlan.failureReasonZh());
        for (NavRoute route : drivePlan.routes()) {
            for (NavLeg leg : route.legs()) {
                assertNotEquals(NavLeg.LegKind.TRANSIT, leg.kind(),
                        "DRIVE_ONLY must NEVER route via metro/airplane/boat/HSR, got leg: " + leg.titleZh());
            }
        }

        // Case B: DRIVE_PLUS_TRANSIT with avoidMetro + avoidHsr + avoidAirplane + avoidBoat
        // (Airport to Airport where default mode picks AIRPLANE!)
        NavPreferences selectiveAvoid = NavPreferences.defaults()
                .withAvoidMetro(true)
                .withAvoidHsr(true)
                .withAvoidAirplane(true)
                .withAvoidBoat(true);
        List<JsonObject> cmdsB = NavClientProtocolHelper.buildStartCommands(
                10291.0, 80.0, -10436.0, "碧坪国际机场T3", 0,
                HudStyle.STANDARD, selectiveAvoid, null, List.of()
        );
        NavPreferences parsedB = NavStateCodec.decodePreferences(cmdsB.get(1).getAsJsonObject("prefs"));
        assertEquals(selectiveAvoid, parsedB);

        NavPlanResult planB = NavRouter.plan(
                graph, -4739, 52, -7806, 10291, 80, -10436, "碧坪国际机场T3", parsedB
        );
        if (planB.ok()) {
            for (NavRoute route : planB.routes()) {
                for (NavLeg leg : route.legs()) {
                    if (leg.kind() == NavLeg.LegKind.TRANSIT) {
                        assertNotEquals(TransitMode.METRO, leg.transitMode(), "avoidMetro must be honored");
                        assertNotEquals(TransitMode.HSR, leg.transitMode(), "avoidHsr must be honored");
                        assertNotEquals(TransitMode.AIRPLANE, leg.transitMode(), "avoidAirplane must be honored");
                        assertNotEquals(TransitMode.BOAT, leg.transitMode(), "avoidBoat must be honored");
                    }
                }
            }
        }

        // Case C: hello command carries full local prefs on join/S2C_SYNC_HELLO
        JsonObject helloCmd = NavClientProtocolHelper.buildHelloCommand("abc123", HudStyle.MINIMAL, drivePrefs);
        assertEquals("hello", helloCmd.get("op").getAsString());
        assertTrue(helloCmd.get("client_hud").getAsBoolean());
        assertEquals("MINIMAL", helloCmd.get("style").getAsString());
        assertEquals(drivePrefs, NavStateCodec.decodePreferences(helloCmd.getAsJsonObject("prefs")));
    }

    @Test
    void staleServerNavStateNeverClobbersLocalPreferencesAndChatCommandsMirrorLocally() {
        NavPreferences localDrive = NavPreferences.driveOnly().withAvoidBoat(true);
        NavPreferences serverDefaults = NavPreferences.defaults();

        // Unsynced join -> reject server defaults
        assertFalse(NavClientProtocolHelper.shouldAcceptServerPrefs(localDrive, serverDefaults, true, false, false));
        // Awaiting client-initiated start response -> reject older server state
        assertFalse(NavClientProtocolHelper.shouldAcceptServerPrefs(localDrive, serverDefaults, true, true, true));
        // Inactive/stop server state -> reject
        assertFalse(NavClientProtocolHelper.shouldAcceptServerPrefs(localDrive, serverDefaults, false, true, false));
        // Fresh server defaults while local has custom prefs -> reject
        assertFalse(NavClientProtocolHelper.shouldAcceptServerPrefs(localDrive, serverDefaults, true, true, false));
        // Intentional non-default change from server while active & synced -> accept
        NavPreferences serverWalk = NavPreferences.walkOnly();
        assertTrue(NavClientProtocolHelper.shouldAcceptServerPrefs(localDrive, serverWalk, true, true, false));

        // Chat commands mirror cleanly into local preferences so M-map never overwrites them
        NavClientProtocolHelper.ChatPrefUpdate u1 = NavClientProtocolHelper.applyChatCommandToPreferences(
                "nav mode drive", NavPreferences.defaults(), TravelProfile.DRIVE_ONLY, HudStyle.STANDARD);
        assertTrue(u1.changed());
        assertEquals(TravelProfile.DRIVE_ONLY, u1.preferences().profile());

        NavClientProtocolHelper.ChatPrefUpdate u2 = NavClientProtocolHelper.applyChatCommandToPreferences(
                "/nav avoid boat", u1.preferences(), u1.directSubProfile(), u1.hudStyle());
        assertTrue(u2.changed());
        assertTrue(u2.preferences().avoidBoat());

        NavClientProtocolHelper.ChatPrefUpdate u3 = NavClientProtocolHelper.applyChatCommandToPreferences(
                "nav avoid air", u2.preferences(), u2.directSubProfile(), u2.hudStyle());
        assertTrue(u3.changed());
        assertTrue(u3.preferences().avoidAirplane());

        NavClientProtocolHelper.ChatPrefUpdate u4 = NavClientProtocolHelper.applyChatCommandToPreferences(
                "nav style minimal", u3.preferences(), u3.directSubProfile(), u3.hudStyle());
        assertTrue(u4.changed());
        assertEquals(HudStyle.MINIMAL, u4.hudStyle());

        // Routing chat commands trigger pre-sync; non-routing subcommands do not
        assertTrue(NavClientProtocolHelper.isNavRoutingCommand("nav 100 -200"));
        assertTrue(NavClientProtocolHelper.isNavRoutingCommand("/nav 心湖站"));
        assertFalse(NavClientProtocolHelper.isNavRoutingCommand("nav stop"));
        assertFalse(NavClientProtocolHelper.isNavRoutingCommand("nav labels none"));
        assertFalse(NavClientProtocolHelper.isNavRoutingCommand("nav mode drive"));
    }
}
