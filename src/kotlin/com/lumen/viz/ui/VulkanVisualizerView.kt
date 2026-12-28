package com.lumen.viz.ui

import android.content.Context
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * Jetpack Compose entry point for the standalone Vulkan preset visualizer.
 *
 * Uses a dedicated [SurfaceView] hosted via [AndroidView] and driven by
 * [VulkanRenderController] on a serialized background render thread.
 *
 * Ownership and lifecycle guarantees:
 * - [VulkanRenderController] is keyed on `(appContext, audioBridge, lifecycleOwner)`
 *   so replacing `lifecycleOwner` or `audioBridge` always allocates a fresh
 *   controller; a permanently released controller is never reused.
 * - Ordinary recomposition and callback lambda updates never recreate the
 *   controller or native renderer.
 * - Activity lifecycle (`ON_RESUME`/`ON_PAUSE`) and window visibility
 *   (`View.VISIBLE` vs non-visible) are forwarded independently so neither can
 *   override the other.
 * - Disposal removes observers, detaches the surface holder callback, and
 *   synchronously requests teardown before returning.
 */
@Composable
fun VulkanVisualizerView(
    modifier: Modifier = Modifier,
    preset: VulkanPreset = VulkanPreset.NEBULA_TUNNEL,
    audioBridge: VulkanAudioBridge = remember { VulkanAudioBridge() },
    onRenderStateChanged: ((VulkanRenderState) -> Unit)? = null,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestOnStateChanged by rememberUpdatedState(onRenderStateChanged)
    val latestPreset by rememberUpdatedState(preset)

    val controller = remember(appContext, audioBridge, lifecycleOwner) {
        VulkanRenderController(
            context = appContext,
            initialPreset = latestPreset,
            audioBridge = audioBridge,
            onStateChanged = { state -> latestOnStateChanged?.invoke(state) },
        )
    }

    LaunchedEffect(controller, preset) {
        controller.setPreset(preset)
    }

    DisposableEffect(controller, lifecycleOwner) {
        controller.start()
        val lifecycle = lifecycleOwner.lifecycle
        controller.setActivityResumed(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> controller.setActivityResumed(true)
                Lifecycle.Event.ON_PAUSE -> controller.setActivityResumed(false)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)

        onDispose {
            lifecycle.removeObserver(observer)
            controller.release()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { viewContext ->
            VulkanVisualizerSurfaceView(viewContext).apply {
                attachController(controller)
            }
        },
        update = { surfaceView ->
            surfaceView.attachController(controller)
        },
        onRelease = { surfaceView ->
            surfaceView.detachController()
        },
    )
}

/**
 * Convenience overload accepting a string preset identifier mapped via
 * [VulkanPreset.fromId].
 */
@Composable
fun VulkanVisualizerView(
    presetId: String,
    modifier: Modifier = Modifier,
    audioBridge: VulkanAudioBridge = remember { VulkanAudioBridge() },
    onRenderStateChanged: ((VulkanRenderState) -> Unit)? = null,
) {
    val resolvedPreset = remember(presetId) {
        VulkanPreset.fromId(presetId) ?: VulkanPreset.NEBULA_TUNNEL
    }
    VulkanVisualizerView(
        modifier = modifier,
        preset = resolvedPreset,
        audioBridge = audioBridge,
        onRenderStateChanged = onRenderStateChanged,
    )
}

/**
 * Dedicated [SurfaceView] that forwards [SurfaceHolder.Callback] and window
 * visibility events independently to a [VulkanRenderController].
 */
class VulkanVisualizerSurfaceView(
    context: Context,
) : SurfaceView(context), SurfaceHolder.Callback {

    private var controller: VulkanRenderController? = null
    private var callbackRegistered: Boolean = false
    private var surfaceActive: Boolean = false

    fun attachController(newController: VulkanRenderController) {
        if (controller === newController) return
        detachController()
        controller = newController
        registerCallbackIfNeeded()
        newController.setWindowVisible(windowVisibility == View.VISIBLE)

        val currentSurface = holder.surface
        if (currentSurface != null && currentSurface.isValid) {
            surfaceActive = true
            newController.onSurfaceCreated(currentSurface)
            val frame = holder.surfaceFrame
            val width = frame?.width() ?: 0
            val height = frame?.height() ?: 0
            if (width > 0 && height > 0) {
                newController.onSurfaceChanged(width, height)
            }
        }
    }

    fun detachController() {
        val existing = controller
        controller = null
        unregisterCallbackIfNeeded()
        if (surfaceActive) {
            surfaceActive = false
            existing?.onSurfaceDestroyed()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val surface = holder.surface ?: return
        if (!surface.isValid) return
        surfaceActive = true
        controller?.onSurfaceCreated(surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (!surfaceActive) {
            val surface = holder.surface
            if (surface != null && surface.isValid) {
                surfaceActive = true
                controller?.onSurfaceCreated(surface)
            }
        }
        controller?.onSurfaceChanged(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceActive = false
        controller?.onSurfaceDestroyed()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        controller?.setWindowVisible(visibility == View.VISIBLE)
    }

    override fun onDetachedFromWindow() {
        val currentController = controller
        currentController?.setWindowVisible(false)
        if (surfaceActive) {
            surfaceActive = false
            currentController?.onSurfaceDestroyed()
        }
        super.onDetachedFromWindow()
    }

    private fun registerCallbackIfNeeded() {
        if (!callbackRegistered) {
            holder.addCallback(this)
            callbackRegistered = true
        }
    }

    private fun unregisterCallbackIfNeeded() {
        if (callbackRegistered) {
            holder.removeCallback(this)
            callbackRegistered = false
        }
    }
}
