package io.ncbpfluffybear.fluffymachines.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MinecraftReleaseVersionTest {

    @Test
    void acceptsStableAndKnownPreReleaseFormats() {
        assertEquals(12111, MinecraftReleaseVersion.legacyKey("1.21.11"));
        assertEquals(262, MinecraftReleaseVersion.legacyKey("26.2"));
        assertEquals(263, MinecraftReleaseVersion.legacyKey("26.3"));
        assertEquals(264, MinecraftReleaseVersion.legacyKey("26.4"));
        assertEquals(2641, MinecraftReleaseVersion.legacyKey("26.4.1"));
        assertEquals(264, MinecraftReleaseVersion.legacyKey("26.4 Release Candidate 1"));
        assertEquals(264, MinecraftReleaseVersion.legacyKey("26.4-rc-1"));
        assertEquals(264, MinecraftReleaseVersion.legacyKey("26.4-rc2"));
        assertEquals(264, MinecraftReleaseVersion.legacyKey("26.4 Pre-Release 2"));
        assertEquals(264, MinecraftReleaseVersion.legacyKey("26.4-pre-2"));
        assertEquals(1212, MinecraftReleaseVersion.legacyKey("1.21.2-pre2"));
        assertEquals(2641, MinecraftReleaseVersion.legacyKey(" 26.4.1 Release Candidate 12 "));
    }

    @Test
    void rejectsMalformedAndOverflowingVersions() {
        for (String version : new String[] {null, "", "26", "26.4.1.2", "26.4 Snapshot 1", "26.4 Release Candidate", "26.4 Release Candidate 0", "26.4-rc-0", "26.4-rc-1-extra", "26.-4", "26.4foo", "26.4.2147483648", "2147483648.4", "26.4294967295", "26w49a"}) {
            assertThrows(IllegalArgumentException.class, () -> MinecraftReleaseVersion.legacyKey(version), String.valueOf(version));
        }
    }
}
