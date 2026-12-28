package org.jetbrains.skiko.gpu

import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Surface
import org.jetbrains.skiko.Version

/**
 * Active GPU frame metadata passed to [GpuScenePlaybackHook] during direct GPU rendering.
 */
data class GpuFrameContext(
    val hostContext: GpuHostContext,
    val canvas: Canvas,
    val surface: Surface,
    val widthPx: Int,
    val heightPx: Int,
    val nanoTime: Long,
    val frameNumber: Long,
)

/**
 * Callback hook allowing a host application (e.g. Compose Desktop video player) to bypass
 * CPU `PictureRecorder` deferral and draw directly onto the live GPU [Canvas] with active
 * [org.jetbrains.skia.DirectContext] and explicit GPU synchronization around submit.
 */
interface GpuScenePlaybackHook {
    /** Invoked on the GPU render thread right before the scene renders into [frame.canvas]. */
    fun onBeforeSceneDraw(frame: GpuFrameContext) {}

    /**
     * Renders the scene directly onto the real GPU [GpuFrameContext.canvas].
     * Implementations should call [renderScene]`(frame.canvas)` to draw the Compose/Skiko scene.
     */
    fun onDirectSceneRender(frame: GpuFrameContext, renderScene: (Canvas) -> Unit) {
        renderScene(frame.canvas)
    }

    /**
     * Invoked after scene drawing completes and before native queue submission for [frame].
     * External renderers can flush surface barriers, hand back borrowed texture ownership, and
     * register release signal semaphores to coalesce into a single native queue submit.
     */
    fun onBeforeSceneSubmit(frame: GpuFrameContext) {}

    /** Invoked right after Skia finishes submitting commands for [frame]. */
    fun onAfterSceneSubmit(frame: GpuFrameContext) {}

    /**
     * Invoked if direct scene drawing or submission fails. Release borrowed wrappers and
     * retire the frame without making its producer slot reusable. Runs before host disposal.
     */
    fun onSceneSubmitFailed(frame: GpuFrameContext) {}
}

/** Runs the GPU scene and guarantees that a failed frame reaches its release callback. */
inline fun runDirectGpuScene(
    hook: GpuScenePlaybackHook?,
    frame: GpuFrameContext,
    draw: () -> Unit,
    submit: () -> Unit,
) {
    try {
        draw()
        hook?.onBeforeSceneSubmit(frame)
        submit()
    } catch (failure: Throwable) {
        try {
            hook?.onSceneSubmitFailed(frame)
        } catch (releaseFailure: Throwable) {
            if (releaseFailure !== failure) failure.addSuppressed(releaseFailure)
        }
        throw failure
    }

    // Submission has succeeded. A failure while the consumer processes the submitted frame must
    // not also be reported as a failed submission, since that could recycle its producer slot.
    hook?.onAfterSceneSubmit(frame)
}

/**
 * Lifecycle listener notified when the host [GpuHostContext] becomes ready or is about to be disposed
 * (including window recreation or device loss).
 */
interface GpuHostLifecycleListener {
    fun onHostContextReady(context: GpuHostContext)
    fun onHostContextDisposing(deviceGeneration: Long)
}

/**
 * Strong-typed capability probe replacing version/reflection heuristics in host applications.
 */
object SkikoZeroCopyCapabilities {
    val skikoVersion: String get() = Version.skiko
    const val SUPPORTS_D3D12_HOST_CONTEXT = true
    const val SUPPORTS_BORROWED_TEXTURES = true
    const val SUPPORTS_DIRECT_GPU_SCENE_PLAYBACK = true
    const val SUPPORTS_VULKAN_MULTI_SIGNAL_SUBMIT = true
}
