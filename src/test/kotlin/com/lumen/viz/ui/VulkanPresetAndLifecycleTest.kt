package com.lumen.viz.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VulkanPresetAndLifecycleTest {

    @Test
    fun presetIdsMatchNativeSubstringRules() {
        assertEquals(0, VulkanPreset.NEBULA_TUNNEL.nativeIndex)
        assertEquals(1, VulkanPreset.LIQUID_FERROFLUID.nativeIndex)
        assertEquals(2, VulkanPreset.SYNTHWAVE_HORIZON.nativeIndex)
        assertEquals(3, VulkanPreset.PARTICLE_OCEAN.nativeIndex)

        assertTrue(VulkanPreset.LIQUID_FERROFLUID.nativeId.contains("ferrofluid"))
        assertTrue(VulkanPreset.SYNTHWAVE_HORIZON.nativeId.contains("synthwave"))
        assertTrue(VulkanPreset.PARTICLE_OCEAN.nativeId.contains("particle"))
        assertEquals(6, VulkanPreset.ALL.size)
        VulkanPreset.ALL.forEachIndexed { index, preset ->
            assertEquals(index, preset.nativeIndex)
            assertEquals(preset, VulkanPreset.fromId(preset.nativeId, strict = true))
        }
    }

    @Test
    fun presetFromIdSupportsExactSubstringDefaultAndStrict() {
        assertEquals(VulkanPreset.NEBULA_TUNNEL, VulkanPreset.fromId("vk_nebula_tunnel"))
        assertEquals(VulkanPreset.LIQUID_FERROFLUID, VulkanPreset.fromId("Ferrofluid"))
        assertEquals(VulkanPreset.SYNTHWAVE_HORIZON, VulkanPreset.fromId("SYNTHWAVE_MODE"))
        assertEquals(VulkanPreset.PARTICLE_OCEAN, VulkanPreset.fromId("my_particle_viz"))
        assertEquals(VulkanPreset.NEBULA_TUNNEL, VulkanPreset.fromId("unknown"))
        assertEquals(VulkanPreset.NEBULA_TUNNEL, VulkanPreset.fromId(null))
        assertNull(VulkanPreset.fromId("unknown", strict = true))
        assertNull(VulkanPreset.fromId("  ", strict = true))
    }

    @Test
    fun lifecycleBlocksFramesUntilSurfaceSizeAndNativeHandleReady() {
        val sm = VulkanLifecycleStateMachine(VulkanPreset.NEBULA_TUNNEL)
        assertFalse(sm.shouldScheduleFrames)

        val gen = sm.onSurfaceCreated()
        assertTrue(sm.canInitializeNative)
        assertFalse(sm.shouldScheduleFrames)

        sm.onNativeCreated(true)
        assertFalse(sm.shouldScheduleFrames) // size is still 0x0

        assertTrue(sm.onSurfaceSizeChanged(1080, 2400))
        assertTrue(sm.shouldScheduleFrames)
        assertTrue(sm.tryAcquireFrameSchedule())
        assertFalse(sm.tryAcquireFrameSchedule()) // prevents duplicate callback

        assertTrue(sm.onFrameCallbackFired(gen, 1_000_000L))
        assertFalse(sm.onFrameCallbackFired(gen, 1_000_000L)) // non-monotonic rejected
        assertFalse(sm.onFrameCallbackFired(gen, 999_999L)) // backwards rejected
        assertTrue(sm.onFrameCallbackFired(gen, 16_666_667L))
    }

    @Test
    fun zeroSizeAndPauseStopScheduling() {
        val sm = VulkanLifecycleStateMachine()
        sm.onSurfaceCreated()
        sm.onNativeCreated(true)
        sm.onSurfaceSizeChanged(800, 600)
        assertTrue(sm.shouldScheduleFrames)

        sm.onSurfaceSizeChanged(0, 600)
        assertFalse(sm.shouldScheduleFrames)

        sm.onSurfaceSizeChanged(800, 600)
        assertTrue(sm.shouldScheduleFrames)

        assertTrue(sm.onPause())
        assertFalse(sm.onPause()) // idempotent
        assertFalse(sm.shouldScheduleFrames)

        assertTrue(sm.onResume())
        assertFalse(sm.onResume()) // idempotent
        assertTrue(sm.shouldScheduleFrames)
    }

    @Test
    fun staleGenerationCallbacksRejectedAfterSurfaceDestroyOrPresetSwitch() {
        val sm = VulkanLifecycleStateMachine(VulkanPreset.NEBULA_TUNNEL)
        val gen1 = sm.onSurfaceCreated()
        sm.onNativeCreated(true)
        sm.onSurfaceSizeChanged(1080, 1920)
        assertTrue(sm.tryAcquireFrameSchedule())

        assertFalse(sm.onPresetChanged(VulkanPreset.NEBULA_TUNNEL)) // unchanged no-op
        assertTrue(sm.onPresetChanged(VulkanPreset.SYNTHWAVE_HORIZON))
        assertFalse(sm.onFrameCallbackFired(gen1, 20_000_000L))

        val gen2 = sm.surfaceGeneration
        assertTrue(gen2 > gen1)
        sm.onNativeDestroyed()
        sm.onNativeCreated(true)
        assertTrue(sm.tryAcquireFrameSchedule())

        val gen3 = sm.onSurfaceDestroyed()
        assertTrue(gen3 > gen2)
        assertFalse(sm.onFrameCallbackFired(gen2, 40_000_000L))
        assertFalse(sm.shouldScheduleFrames)
    }

    @Test
    fun failedInitializationAllowsRecoveryOnPresetSwitchOrNewSurface() {
        val sm = VulkanLifecycleStateMachine(VulkanPreset.PARTICLE_OCEAN)
        sm.onSurfaceCreated()
        sm.onNativeCreated(false)
        assertTrue(sm.hasFailed)
        assertFalse(sm.canInitializeNative)
        assertFalse(sm.shouldScheduleFrames)

        assertTrue(sm.onPresetChanged(VulkanPreset.LIQUID_FERROFLUID))
        assertFalse(sm.hasFailed)
        assertTrue(sm.canInitializeNative)
    }

    @Test
    fun releaseIsIdempotentAndBlocksFurtherActivity() {
        val sm = VulkanLifecycleStateMachine()
        sm.onSurfaceCreated()
        sm.onNativeCreated(true)
        sm.onSurfaceSizeChanged(640, 480)

        val relGen1 = sm.onRelease()
        val relGen2 = sm.onRelease()
        assertEquals(relGen1, relGen2)
        assertTrue(sm.isReleased)
        assertFalse(sm.shouldScheduleFrames)
        assertFalse(sm.canInitializeNative)
        assertFalse(sm.onResume())
        assertFalse(sm.onPresetChanged(VulkanPreset.SYNTHWAVE_HORIZON))
    }

    @Test
    fun windowVisibilityNeverOverridesActivityPauseAndViceVersa() {
        val sm = VulkanLifecycleStateMachine(
            initialPreset = VulkanPreset.NEBULA_TUNNEL,
            initialActivityResumed = false,
            initialWindowVisible = false,
        )
        sm.onSurfaceCreated()
        sm.onSurfaceSizeChanged(1080, 1920)
        assertFalse(sm.canInitializeNative)
        assertFalse(sm.shouldScheduleFrames)

        // Window becomes visible while activity is still paused -> must remain inactive.
        assertTrue(sm.setWindowVisible(true))
        assertFalse(sm.setWindowVisible(true)) // idempotent
        assertFalse(sm.isEffectivelyActive)
        assertFalse(sm.canInitializeNative)
        assertFalse(sm.shouldScheduleFrames)

        // Window hides, activity resumes -> still inactive because window is hidden.
        assertTrue(sm.setWindowVisible(false))
        assertTrue(sm.setActivityResumed(true))
        assertFalse(sm.isEffectivelyActive)
        assertFalse(sm.canInitializeNative)

        // Window becomes visible while activity is resumed -> now active.
        assertTrue(sm.setWindowVisible(true))
        assertTrue(sm.isEffectivelyActive)
        assertTrue(sm.canInitializeNative)
        sm.onNativeCreated(true)
        assertTrue(sm.shouldScheduleFrames)

        // Activity pauses while window stays visible -> stops rendering.
        assertTrue(sm.setActivityResumed(false))
        assertFalse(sm.isEffectivelyActive)
        assertFalse(sm.shouldScheduleFrames)
    }

    @Test
    fun redundantNativeResizeIsSuppressedAndResetOnHandleChange() {
        val sm = VulkanLifecycleStateMachine(VulkanPreset.NEBULA_TUNNEL)
        sm.onSurfaceCreated()
        sm.onSurfaceSizeChanged(1080, 2400)
        assertFalse(sm.needsNativeResize()) // no handle yet

        sm.onNativeCreated(true)
        assertTrue(sm.needsNativeResize()) // initial apply needed

        sm.markNativeSizeApplied(1080, 2400)
        assertFalse(sm.needsNativeResize()) // already applied

        // Same size event does not re-trigger resize.
        assertFalse(sm.onSurfaceSizeChanged(1080, 2400))
        assertFalse(sm.needsNativeResize())

        // Orientation change triggers resize.
        assertTrue(sm.onSurfaceSizeChanged(2400, 1080))
        assertTrue(sm.needsNativeResize())
        sm.markNativeSizeApplied(2400, 1080)
        assertFalse(sm.needsNativeResize())

        // Preset switch resets applied size tracking for the new handle.
        assertTrue(sm.onPresetChanged(VulkanPreset.PARTICLE_OCEAN))
        sm.onNativeDestroyed()
        sm.onNativeCreated(true)
        assertTrue(sm.needsNativeResize())
    }

    @Test
    fun surfaceRecreatedWhilePausedDoesNotInitializeOrSchedule() {
        val sm = VulkanLifecycleStateMachine(
            initialPreset = VulkanPreset.NEBULA_TUNNEL,
            initialActivityResumed = false,
            initialWindowVisible = true,
        )
        sm.onSurfaceCreated()
        sm.onSurfaceSizeChanged(1080, 1920)
        assertFalse(sm.canInitializeNative)
        assertFalse(sm.shouldScheduleFrames)

        sm.onSurfaceDestroyed()
        sm.onSurfaceCreated()
        sm.onSurfaceSizeChanged(1080, 1920)
        assertFalse(sm.canInitializeNative)
        assertFalse(sm.shouldScheduleFrames)

        sm.setActivityResumed(true)
        assertTrue(sm.canInitializeNative)
        sm.onNativeCreated(true)
        assertTrue(sm.shouldScheduleFrames)
    }

    @Test
    fun releaseDuringPendingTransitionsIgnoresLaterEvents() {
        val sm = VulkanLifecycleStateMachine()
        sm.onSurfaceCreated()
        sm.onSurfaceSizeChanged(640, 480)
        sm.onNativeCreated(true)
        assertTrue(sm.tryAcquireFrameSchedule())

        val gen = sm.onRelease()
        assertFalse(sm.setWindowVisible(true))
        assertFalse(sm.setActivityResumed(true))
        assertFalse(sm.onSurfaceSizeChanged(800, 600))
        assertFalse(sm.tryAcquireFrameSchedule())
        assertFalse(sm.onFrameCallbackFired(gen, 50_000_000L))
    }
}
