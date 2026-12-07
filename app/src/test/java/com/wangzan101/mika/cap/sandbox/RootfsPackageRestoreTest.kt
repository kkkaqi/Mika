package com.wangzan101.mika.cap.sandbox

import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.core.workspace.SandboxTree
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RootfsPackageRestoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun pendingPackagesWaitForNetworkAndRetryUntilInstalled() = runBlocking {
        val dirs = SandboxDirs(tmp.newFolder("sandbox"), tmp.newFolder("cache"), tmp.newFolder("lib"), JVM_GATE, SandboxTree())
        val state = SandboxState(dirs, File(tmp.root, "sandbox-settings.json")) { listOf("arm64-v8a") }
        File(dirs.rootfs, "bin/sh").apply { parentFile?.mkdirs(); writeText("shell") }
        state.markStep(InstallStep.Done, "v1")
        val pending = File(dirs.root, "apk-restore").apply { writeText("ffmpeg\n") }
        val asked = mutableListOf<List<String>>()
        val bundle = RuntimeBundle("v1", "", 0, 0) { error("ready rootfs must not be extracted again") }
        val retry = RootfsInstaller(dirs, state, bundle, restorePackages = { packages ->
            asked += packages
            if (asked.size == 1) 1 to "network down" else 0 to ""
        })

        state.networkAllowed = false
        retry.install { _, _ -> }
        assertTrue(asked.isEmpty())
        assertTrue(pending.exists())

        state.networkAllowed = true
        retry.install { _, _ -> }
        assertEquals(listOf(listOf("ffmpeg")), asked)
        assertTrue(pending.exists())
        assertEquals(SandboxStatus.Ready(network = true), state.status.value)

        retry.install { _, _ -> }
        assertFalse(pending.exists())
        retry.install { _, _ -> }
        assertEquals(listOf(listOf("ffmpeg"), listOf("ffmpeg")), asked)
    }
}
