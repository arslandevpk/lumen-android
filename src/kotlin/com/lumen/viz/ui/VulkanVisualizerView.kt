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
 * Lifecycle guarantees:
 * - Recomposition never recreates the native renderer unless [preset] changes
 *   or Android replaces the underlying surface.
 * - Backgrounding, foregrounding, and screen-off transitions pause and resume
 *   frame scheduling via [LocalLifecycleOwner].
 * - Disposal removes observers, detaches the surface holder callback, and
 *   synchronously tears down native resources before returning.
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

    val controller = remember(appContext, audioBridge) {
        VulkanRenderController(
            context = appContext,
            initialPreset = preset,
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
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            controller.onPause()
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> controller.onResume()
                Lifecycle.Event.ON_PAUSE -> controller.onPause()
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
 * visibility events to a [VulkanRenderController].
 *
 * Replaces the previous invalid `GLSurfaceView` / `SurfaceTexture` code.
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
        val currentController = controller ?: return
        if (visibility == View.VISIBLE) {
            currentController.onResume()
        } else {
            currentController.onPause()
        }
    }

    override fun onDetachedFromWindow() {
        val currentController = controller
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
