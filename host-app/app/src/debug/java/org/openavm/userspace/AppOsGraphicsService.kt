// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.view.Surface
import com.jacksonlin.labs.appos.Main
import java.util.UUID
import org.openavm.BuildConfig

/** AppOS owns process-wide EGL state and exports no gfxStop. Use one process per boot. */
class AppOsGraphicsService : Service() {
    private val renderer = object : IAppOsGraphics.Stub() {
        @Synchronized
        override fun start(
            window: Surface, width: Int, height: Int, hz: Int, density: Int, vulkan: Boolean,
            immediate: Boolean,
        ): String = try {
            require(window.isValid && width > 0 && height > 0 && density > 0 && hz in 10..240)
            val asg = vulkan && requestAsg(BuildConfig.GFX_ASG, Build.MODEL, Build.DEVICE, Build.SOC_MODEL)
            val name = desktopHost(hz, vulkan, UUID.randomUUID(), asg, immediate)
            System.loadLibrary("apposgfx")
            check(Main.gfxStart(window, width, height, density, name) == 0)
            name
        } catch (error: UnsatisfiedLinkError) {
            throw IllegalStateException("gfxStart", error)
        } finally {
            window.release()
        }

        @Synchronized
        override fun rebind(window: Surface): Boolean = try {
            window.isValid && Main.gfxSetWindow(window) == 0
        } finally {
            window.release()
        }

        // gfx_jni.c writes into one static status buffer.
        @Synchronized
        override fun status(): String = Main.gfxStatus()

        @Synchronized
        override fun send(events: IntArray) {
            require(events.size in 4..328 && events.size % 4 == 0)
            val count = events.size / 4
            check(Main.gfxInput(events, count) == count)
        }
    }

    override fun onBind(intent: Intent): IBinder? =
        renderer.takeIf { BuildConfig.GFX_DESKTOP && Application.getProcessName() == "$packageName:gfx" }

    override fun onDestroy() {
        super.onDestroy()
        if (Application.getProcessName() == "$packageName:gfx") Process.killProcess(Process.myPid())
    }
}
