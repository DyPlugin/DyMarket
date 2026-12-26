package dev.dymarket.update;

import org.junit.jupiter.api.Test;

import static dev.dymarket.update.ModrinthUpdateChecker.compareVersions;
import static dev.dymarket.update.ModrinthUpdateChecker.gameVersion;
import static org.junit.jupiter.api.Assertions.*;

class ModrinthUpdateCheckerTest {
    @Test void everyStableReleaseIsNewerThanEveryBeta() {
        for (String beta : new String[] {"1.0.0-BETA", "1.1.0-BETA", "1.2.0-BETA", "2.0.0-beta.1", "1.3.0-SNAPSHOT"}) {
            assertTrue(compareVersions("1.0.0", beta) > 0, "1.0.0 is newer than " + beta);
            assertTrue(compareVersions(beta, "1.0.0") < 0, beta + " is not offered to 1.0.0");
        }
    }

    @Test void releasesOfOneKindCompareByNumber() {
        assertTrue(compareVersions("1.0.1", "1.0.0") > 0);
        assertTrue(compareVersions("1.1.0", "1.0.0") > 0);
        assertTrue(compareVersions("1.0.0", "1.0.1") < 0);
        assertTrue(compareVersions("1.10.0", "1.9.9") > 0);
        assertEquals(0, compareVersions("1.0.0", "1.0.0"));
        assertEquals(0, compareVersions("v1.0", "1.0.0"));
        assertTrue(compareVersions("1.2.0-BETA", "1.1.0-BETA") > 0);
    }

    private static String entry(String id, String version, String type) {
        return "{\"id\":\"" + id + "\",\"version_number\":\"" + version + "\",\"version_type\":\"" + type
                + "\",\"game_versions\":[\"26.4\",\"26.4.1\"],\"loaders\":[\"paper\",\"folia\"]}";
    }

    @Test void aLaterBetaIsNeverOffered() {
        String json = "[" + entry("aaa", "1.3.0-BETA", "beta") + "," + entry("bbb", "1.2.0-BETA", "release") + "," + entry("ccc", "1.0.0", "release") + "]";
        assertEquals("1.0.0", ModrinthUpdateChecker.selectRelease(json, "26.4.1", "paper").orElseThrow().version());
        String later = "[" + entry("ddd", "1.0.1", "release") + "," + entry("ccc", "1.0.0", "release") + "]";
        assertEquals("1.0.1", ModrinthUpdateChecker.selectRelease(later, "26.4", "folia").orElseThrow().version());
        assertTrue(ModrinthUpdateChecker.selectRelease(later, "26.3", "paper").isEmpty(), "only builds for this Minecraft version");
    }

    @Test void theGameVersionIsReadFromEveryKnownForm() {
        assertEquals("1.20.4", gameVersion("1.20.4-R0.1-SNAPSHOT"));
        assertEquals("1.20", gameVersion("1.20-R0.1-SNAPSHOT"));
        assertEquals("26.4", gameVersion("26.4-R0.1-SNAPSHOT"));
        assertEquals("26.4.1", gameVersion("26.4.1.build.12-stable"));
        assertEquals("26.3", gameVersion("26.3.build.4-alpha"));
    }
}
