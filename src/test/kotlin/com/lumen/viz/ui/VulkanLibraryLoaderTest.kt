package com.lumen.viz.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VulkanLibraryLoaderTest {

    @Test
    fun loadsSuccessfullyOnceAndCachesState() {
        val calls = AtomicInteger(0)
        val loader = VulkanLibraryLoader("lumen_vulkan") {
            calls.incrementAndGet()
        }

        assertFalse(loader.isLoaded)
        assertNull(loader.loadError)
        assertTrue(loader.ensureLoaded())
        assertTrue(loader.ensureLoaded())
        assertEquals(1, calls.get())
        assertTrue(loader.isLoaded)
        assertNull(loader.loadError)
    }

    @Test
    fun capturesUnsatisfiedLinkErrorAndNeverRetries() {
        val calls = AtomicInteger(0)
        val expected = UnsatisfiedLinkError("missing liblumen_vulkan.so")
        val loader = VulkanLibraryLoader("lumen_vulkan") {
            calls.incrementAndGet()
            throw expected
        }

        assertFalse(loader.ensureLoaded())
        assertFalse(loader.ensureLoaded())
        assertEquals(1, calls.get())
        assertFalse(loader.isLoaded)
        assertSame(expected, loader.loadError)
    }

    @Test
    fun capturesSecurityException() {
        val expected = SecurityException("blocked")
        val loader = VulkanLibraryLoader("lumen_vulkan") { throw expected }

        assertFalse(loader.ensureLoaded())
        assertFalse(loader.isLoaded)
        assertSame(expected, loader.loadError)
    }

    @Test
    fun concurrentCallersWaitForSingleAtomicCompletion() {
        val calls = AtomicInteger(0)
        val enteredLoad = CountDownLatch(1)
        val releaseLoad = CountDownLatch(1)
        val loader = VulkanLibraryLoader("lumen_vulkan") {
            calls.incrementAndGet()
            enteredLoad.countDown()
            releaseLoad.await(5, TimeUnit.SECONDS)
        }

        val pool = Executors.newFixedThreadPool(4)
        try {
            val start = CountDownLatch(4)
            val results = (0 until 4).map {
                pool.submit<Boolean> {
                    start.countDown()
                    start.await(5, TimeUnit.SECONDS)
                    loader.ensureLoaded()
                }
            }
            assertTrue(enteredLoad.await(5, TimeUnit.SECONDS))
            // While load is in progress, state must still be Unloaded (never a premature failure).
            assertSame(VulkanLibraryLoader.LoadState.Unloaded, loader.state)
            assertNull(loader.loadError)

            releaseLoad.countDown()
            for (future in results) {
                assertTrue(future.get(5, TimeUnit.SECONDS))
            }
            assertEquals(1, calls.get())
            assertTrue(loader.isLoaded)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun concurrentCallersAllObserveSameFailure() {
        val calls = AtomicInteger(0)
        val expected = UnsatisfiedLinkError("concurrent failure")
        val loader = VulkanLibraryLoader("lumen_vulkan") {
            calls.incrementAndGet()
            Thread.sleep(20)
            throw expected
        }

        val pool = Executors.newFixedThreadPool(4)
        try {
            val results = (0 until 4).map {
                pool.submit<Boolean> { loader.ensureLoaded() }
            }
            for (future in results) {
                assertFalse(future.get(5, TimeUnit.SECONDS))
            }
            assertEquals(1, calls.get())
            assertSame(expected, loader.loadError)
        } finally {
            pool.shutdownNow()
        }
    }
}
