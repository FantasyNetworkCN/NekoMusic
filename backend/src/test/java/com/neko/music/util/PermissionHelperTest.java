package com.neko.music.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PermissionHelperTest {

    @Test
    void testRoleGetsPlaybackExemptionButOrdinaryUserDoesNot() {
        assertTrue(PermissionHelper.isPlaybackExemptRole("TEST"));
        assertTrue(PermissionHelper.isPlaybackExemptRole("test"));
        assertTrue(PermissionHelper.isPlaybackExemptRole("ADMIN"));
        assertTrue(PermissionHelper.isPlaybackExemptRole("SUPER_ADMIN"));
        assertFalse(PermissionHelper.isPlaybackExemptRole("USER"));
        assertFalse(PermissionHelper.isPlaybackExemptRole(null));
    }
}
