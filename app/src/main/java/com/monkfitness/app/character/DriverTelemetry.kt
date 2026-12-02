package com.monkfitness.app.character

import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20

/**
 * What the engine is drawing through, as the platform will tell it: the backend Filament selected,
 * the GPU behind the active GL context, and the Vulkan version the package manager advertises.
 *
 * Deliberately not a driver *choice*: this build draws on the platform driver only, and the fields
 * here are the readings a comparison would have to be filed under. The Vulkan driver's own
 * `VkPhysicalDeviceDriverProperties` has no Java binding, so `gpu=` is the GL renderer string — the
 * closest identity the platform exposes without native code.
 */
object DriverRuntime {

    @Volatile private var gpu: String? = null
    @Volatile private var vulkanApi: String? = null
    @Volatile private var vulkanLevel: Int? = null

    @Synchronized
    fun record(capabilities: GraphicsCapabilities) {
        gpu = GlRendererProbe.read()
        vulkanApi = capabilities.vulkanVersion
        vulkanLevel = capabilities.vulkanHardwareLevel
    }

    /** `driver=system gpu=Adreno_(TM)_735 vk_api=1.3.0 vk_level=1`; the caller prints the backend. */
    fun telemetry(): String = format(gpu, vulkanApi, vulkanLevel)

    /** One log record, so the renderer string's spaces become separators the line can carry. */
    internal fun format(gpu: String?, vkApi: String?, vkLevel: Int?): String = buildString {
        append("driver=system")
        gpu?.let { append(" gpu=").append(it.replace(' ', '_')) }
        vkApi?.let { append(" vk_api=").append(it) }
        vkLevel?.let { append(" vk_level=").append(it) }
    }

    /** The same reading for the diagnostics panel, with the values spelled out. */
    fun summary(): String = buildString {
        append("driver system")
        gpu?.let { append(" · ").append(it) }
        vulkanApi?.let { append(" · Vulkan ").append(it) }
        vulkanLevel?.let { append(" (level ").append(it).append(')') }
    }
}

/**
 * Reads the GL renderer string without creating a Filament engine, so the GPU behind the active
 * driver can be named even when Vulkan is the backend in use.
 */
object GlRendererProbe {

    /** The renderer string, or null when no GL context could be made current. */
    fun read(): String? {
        var display: EGLDisplay? = null
        var surface: EGLSurface? = null
        var context: EGLContext? = null
        return try {
            val eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return null
            display = eglDisplay
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return null

            val attributes = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, attributes, 0, configs, 0, 1, count, 0) || count[0] == 0) {
                return null
            }
            val config = configs[0] ?: return null
            surface = EGL14.eglCreatePbufferSurface(
                eglDisplay,
                config,
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
                0
            )
            if (surface == EGL14.EGL_NO_SURFACE) return null
            context = EGL14.eglCreateContext(
                eglDisplay,
                config,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                0
            )
            if (context == EGL14.EGL_NO_CONTEXT) return null
            if (!EGL14.eglMakeCurrent(eglDisplay, surface, surface, context)) return null
            GLES20.glGetString(GLES20.GL_RENDERER)
        } catch (error: Throwable) {
            null
        } finally {
            display?.let { eglDisplay ->
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
                (context ?: EGL14.EGL_NO_CONTEXT).let { live ->
                    if (live != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, live)
                }
                (surface ?: EGL14.EGL_NO_SURFACE).let { live ->
                    if (live != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, live)
                }
                EGL14.eglTerminate(eglDisplay)
            }
        }
    }
}
