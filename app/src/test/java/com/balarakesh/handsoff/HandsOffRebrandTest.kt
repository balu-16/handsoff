// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot
// HandsOff: new file — rebrand invariants (wake phrase, share scheme, moved helpers).

package com.balarakesh.handsoff

import com.balarakesh.handsoff.input.SystemGuards
import com.balarakesh.handsoff.routines.RoutineShareCodec
import com.balarakesh.handsoff.wake.WakeModelManager
import com.balarakesh.handsoff.wake.WakeProfileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class HandsOffRebrandTest {

    @Test
    fun `default wake phrase is Hey HandsOff`() {
        assertEquals("Hey HandsOff", WakeProfileStore.DEFAULT_PHRASE)
    }

    @Test
    fun `routine share links use handsoff scheme`() {
        assertEquals("handsoff_recipe_v1", RoutineShareCodec.SCHEMA)
        assertTrue(RoutineShareCodec.LINK_PREFIX.startsWith("handsoff://routine?v=1&d="))
    }

    @Test
    fun `banking and password-manager packages are blocked, normal apps are not`() {
        org.junit.Assert.assertTrue(SystemGuards.isBlockedPackage("com.example.mybank"))
        org.junit.Assert.assertTrue(SystemGuards.isBlockedPackage("com.bitwarden"))
        org.junit.Assert.assertTrue(SystemGuards.isBlockedPackage("com.paypal.android"))
        org.junit.Assert.assertTrue(SystemGuards.isBlockedPackage("com.chase.sig.android"))
        org.junit.Assert.assertTrue(SystemGuards.isBlockedPackage("com.wf.wellsfargomobile"))
        org.junit.Assert.assertTrue(SystemGuards.isBlockedPackage("com.capitalone.mobile"))
        org.junit.Assert.assertFalse(SystemGuards.isBlockedPackage("com.whatsapp"))
        org.junit.Assert.assertFalse(SystemGuards.isBlockedPackage("com.google.android.youtube"))
    }

    @Test
    fun `sha256File and formatBytes moved from removed updater still work`() {
        val dir = Files.createTempDirectory("handsoff-test").toFile()
        val f = File(dir, "hello.txt")
        f.writeText("hello")
        // SHA-256("hello")
        assertEquals(
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
            WakeModelManager.sha256File(f),
        )
        assertEquals("2 KB", WakeModelManager.formatBytes(1536L))
        assertEquals("1.00 MB", WakeModelManager.formatBytes(1024L * 1024L))
        assertEquals("", WakeModelManager.formatBytes(0L))
    }
}
