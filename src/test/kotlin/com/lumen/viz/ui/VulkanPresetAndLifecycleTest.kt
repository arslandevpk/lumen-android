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
        assertEquals(4, VulkanPreset.ALL.size)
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
}
