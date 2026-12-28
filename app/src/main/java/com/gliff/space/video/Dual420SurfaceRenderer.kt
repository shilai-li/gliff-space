package com.gliff.space.video

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Process
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-copy OpenGL ES 3.0 GPU recombine renderer for `gliff-proto`'s `ChromaMode::Dual420`
 * (AVC444 full-chroma 4:4:4).
 *
 * Receives two hardware-decoded NV12 surfaces (`main` and `aux`) via `SurfaceTexture`s and
 * samples raw un-converted YUV texels directly with `GL_EXT_YUV_target` (`__samplerExternal2DY2YEXT`)
 * to reconstruct bit-exact BT.709 limited-range 4:4:4 RGB directly into the display [Surface].
 */
class Dual420SurfaceRenderer(
    private val outputSurface: Surface,
    @Volatile private var streamWidth: Int,
    @Volatile private var streamHeight: Int
) {
    private val running = AtomicBoolean(false)
    private val frameLock = Object()
    private var mainPending = 0
    private var auxPending = 0
    private var sizeDirty = false

    @Volatile
    var mainInputSurface: Surface? = null
        private set

    @Volatile
    var auxInputSurface: Surface? = null
        private set

    @Volatile
    var isReady: Boolean = false
        private set

    private var renderThread: Thread? = null

    fun start(): Boolean {
        if (running.getAndSet(true)) return isReady
        val readyLatch = CountDownLatch(1)
        val t = Thread(
            {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
                runRenderLoop(readyLatch)
            },
            "gliff-dual420-gl"
        )
        t.priority = Thread.MAX_PRIORITY
        t.isDaemon = true
        renderThread = t
        t.start()
        val ok = runCatching { readyLatch.await(1500, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!ok || !isReady) {
            release()
            return false
        }
        return true
    }

    fun updateStreamSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        synchronized(frameLock) {
            if (streamWidth != width || streamHeight != height) {
                streamWidth = width
                streamHeight = height
                sizeDirty = true
                frameLock.notifyAll()
            }
        }
    }

    fun release() {
        running.set(false)
        synchronized(frameLock) {
            frameLock.notifyAll()
        }
        val t = renderThread
        renderThread = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(500) }
        }
        isReady = false
    }

    private fun runRenderLoop(readyLatch: CountDownLatch) {
        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var program = 0
        val texIds = IntArray(2)
        var mainTex: SurfaceTexture? = null
        var auxTex: SurfaceTexture? = null
        var mainSurf: Surface? = null
        var auxSurf: Surface? = null

        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) error("eglGetDisplay failed")
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) error("eglInitialize failed")

            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0 || configs[0] == null
            ) {
                error("eglChooseConfig failed")
            }
            val config = configs[0]!!

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (context == EGL14.EGL_NO_CONTEXT) error("eglCreateContext failed")

            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(display, config, outputSurface, surfAttribs, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) error("eglCreateWindowSurface failed")

            if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
                error("eglMakeCurrent failed")
            }
            EGL14.eglSwapInterval(display, 0)

            val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty()
            if (!extensions.contains("GL_EXT_YUV_target")) {
                error("GL_EXT_YUV_target not supported by GPU")
            }

            program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            if (program == 0) error("Dual420 shader program compilation failed")

            GLES30.glGenTextures(2, texIds, 0)
            for (id in texIds) {
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
                GLES30.glTexParameteri(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES30.GL_TEXTURE_MIN_FILTER,
                    GLES30.GL_NEAREST
                )
                GLES30.glTexParameteri(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES30.GL_TEXTURE_MAG_FILTER,
                    GLES30.GL_NEAREST
                )
                GLES30.glTexParameteri(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES30.GL_TEXTURE_WRAP_S,
                    GLES30.GL_CLAMP_TO_EDGE
                )
                GLES30.glTexParameteri(
                    GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES30.GL_TEXTURE_WRAP_T,
                    GLES30.GL_CLAMP_TO_EDGE
                )
            }

            mainTex = SurfaceTexture(texIds[0]).apply {
                setDefaultBufferSize(streamWidth.coerceAtLeast(2), streamHeight.coerceAtLeast(2))
                setOnFrameAvailableListener {
                    synchronized(frameLock) {
                        mainPending++
                        frameLock.notifyAll()
                    }
                }
            }
            auxTex = SurfaceTexture(texIds[1]).apply {
                setDefaultBufferSize(streamWidth.coerceAtLeast(2), streamHeight.coerceAtLeast(2))
                setOnFrameAvailableListener {
                    synchronized(frameLock) {
                        auxPending++
                        frameLock.notifyAll()
                    }
                }
            }
            mainSurf = Surface(mainTex)
            auxSurf = Surface(auxTex)
            mainInputSurface = mainSurf
            auxInputSurface = auxSurf

            val uMainYuv = GLES30.glGetUniformLocation(program, "uMainYuv")
            val uAuxYuv = GLES30.glGetUniformLocation(program, "uAuxYuv")
            val uMainMat = GLES30.glGetUniformLocation(program, "uMainMat")
            val uAuxMat = GLES30.glGetUniformLocation(program, "uAuxMat")
            val uSize = GLES30.glGetUniformLocation(program, "uSize")

            val mainMat = FloatArray(16)
            val auxMat = FloatArray(16)
            val quadBuf = createQuadBuffer()
            val surfDims = IntArray(2)

            isReady = true
            readyLatch.countDown()
            Log.i(TAG, "Dual420 4:4:4 GPU recombine renderer started (${streamWidth}x${streamHeight})")

            var hasMain = false
            var hasAux = false
            var mainTs = -1L
            var auxTs = -1L
            var lastRenderedTs = -1L

            while (running.get()) {
                var pullMain = false
                var pullAux = false
                var resizeNeeded = false

                synchronized(frameLock) {
                    if (mainPending == 0 && auxPending == 0 && !sizeDirty && running.get()) {
                        runCatching { frameLock.wait(50) }
                    }
                    if (!running.get()) return@synchronized
                    if (mainPending > 0) {
                        pullMain = true
                        mainPending = 0
                    }
                    if (auxPending > 0) {
                        pullAux = true
                        auxPending = 0
                    }
                    if (sizeDirty) {
                        resizeNeeded = true
                        sizeDirty = false
                    }
                }
                if (!running.get()) break

                if (resizeNeeded) {
                    val w = streamWidth.coerceAtLeast(2)
                    val h = streamHeight.coerceAtLeast(2)
                    mainTex.setDefaultBufferSize(w, h)
                    auxTex.setDefaultBufferSize(w, h)
                }

                if (pullMain) {
                    mainTex.updateTexImage()
                    mainTex.getTransformMatrix(mainMat)
                    mainTs = mainTex.timestamp
                    hasMain = true
                }
                if (pullAux) {
                    auxTex.updateTexImage()
                    auxTex.getTransformMatrix(auxMat)
                    auxTs = auxTex.timestamp
                    hasAux = true
                }

                if (!hasMain || !hasAux) continue

                // Prefer rendering exact timestamp-matched main+aux pairs; if one half is slightly
                // ahead of the other, wait briefly (up to 6 ms) for its partner before rendering.
                if (mainTs != auxTs && (pullMain || pullAux)) {
                    synchronized(frameLock) {
                        if (mainPending == 0 && auxPending == 0 && running.get()) {
                            runCatching { frameLock.wait(6) }
                        }
                        if (mainPending > 0) {
                            mainPending = 0
                            mainTex.updateTexImage()
                            mainTex.getTransformMatrix(mainMat)
                            mainTs = mainTex.timestamp
                        }
                        if (auxPending > 0) {
                            auxPending = 0
                            auxTex.updateTexImage()
                            auxTex.getTransformMatrix(auxMat)
                            auxTs = auxTex.timestamp
                        }
                    }
                }

                val pairTs = maxOf(mainTs, auxTs)
                if (pairTs == lastRenderedTs && !resizeNeeded) continue
                lastRenderedTs = pairTs

                EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, surfDims, 0)
                EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, surfDims, 1)
                val outW = surfDims[0].coerceAtLeast(1)
                val outH = surfDims[1].coerceAtLeast(1)

                GLES30.glViewport(0, 0, outW, outH)
                GLES30.glUseProgram(program)

                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texIds[0])
                GLES30.glUniform1i(uMainYuv, 0)

                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texIds[1])
                GLES30.glUniform1i(uAuxYuv, 1)

                GLES30.glUniformMatrix4fv(uMainMat, 1, false, mainMat, 0)
                GLES30.glUniformMatrix4fv(uAuxMat, 1, false, auxMat, 0)
                GLES30.glUniform2f(uSize, streamWidth.toFloat(), streamHeight.toFloat())

                quadBuf.position(0)
                GLES30.glEnableVertexAttribArray(0)
                GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadBuf)
                quadBuf.position(2)
                GLES30.glEnableVertexAttribArray(1)
                GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadBuf)

                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

                GLES30.glDisableVertexAttribArray(0)
                GLES30.glDisableVertexAttribArray(1)

                EGL14.eglSwapBuffers(display, eglSurface)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Dual420 GPU renderer failed: ${e.message}", e)
            isReady = false
            readyLatch.countDown()
        } finally {
            mainInputSurface = null
            auxInputSurface = null
            runCatching { mainSurf?.release() }
            runCatching { auxSurf?.release() }
            runCatching { mainTex?.release() }
            runCatching { auxTex?.release() }
            if (program != 0) runCatching { GLES30.glDeleteProgram(program) }
            if (texIds[0] != 0 || texIds[1] != 0) runCatching { GLES30.glDeleteTextures(2, texIds, 0) }
            if (display != EGL14.EGL_NO_DISPLAY) {
                runCatching {
                    EGL14.eglMakeCurrent(
                        display,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT
                    )
                }
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    runCatching { EGL14.eglDestroySurface(display, eglSurface) }
                }
                if (context != EGL14.EGL_NO_CONTEXT) {
                    runCatching { EGL14.eglDestroyContext(display, context) }
                }
                runCatching { EGL14.eglTerminate(display) }
            }
            Log.i(TAG, "Dual420 GPU renderer stopped")
        }
    }

    companion object {
        private const val TAG = "Dual420Renderer"
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040

        @Volatile
        private var cachedSupport: Boolean? = null

        /**
         * Probe whether the current GPU supports OpenGL ES 3.0 + `GL_EXT_YUV_target` (required
         * for zero-copy hardware NV12 Dual420 -> 4:4:4 recombination). Cached after first check.
         */
        fun isHardware444Supported(): Boolean {
            cachedSupport?.let { return it }
            val supported = probeYuvTargetExtension()
            cachedSupport = supported
            Log.i(TAG, "Hardware Dual420 4:4:4 support (GL_EXT_YUV_target)=$supported")
            return supported
        }

        private fun probeYuvTargetExtension(): Boolean {
            var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
            var context: EGLContext = EGL14.EGL_NO_CONTEXT
            var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
            return try {
                display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                if (display == EGL14.EGL_NO_DISPLAY) return false
                val version = IntArray(2)
                if (!EGL14.eglInitialize(display, version, 0, version, 1)) return false
                val attribs = intArrayOf(
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_NONE
                )
                val configs = arrayOfNulls<EGLConfig>(1)
                val count = IntArray(1)
                if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) ||
                    count[0] <= 0 || configs[0] == null
                ) return false
                val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
                context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
                if (context == EGL14.EGL_NO_CONTEXT) return false
                val pbAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
                pbuffer = EGL14.eglCreatePbufferSurface(display, configs[0], pbAttribs, 0)
                if (pbuffer == EGL14.EGL_NO_SURFACE) return false
                if (!EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) return false
                val exts = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty()
                exts.contains("GL_EXT_YUV_target") && exts.contains("GL_OES_EGL_image_external_essl3")
            } catch (e: Throwable) {
                Log.w(TAG, "GL_EXT_YUV_target probe failed: ${e.message}")
                false
            } finally {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    runCatching {
                        EGL14.eglMakeCurrent(
                            display,
                            EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_CONTEXT
                        )
                    }
                    if (pbuffer != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(display, pbuffer) }
                    if (context != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(display, context) }
                    runCatching { EGL14.eglTerminate(display) }
                }
            }
        }

        private fun createQuadBuffer(): FloatBuffer {
            // (x, y, topDownU, topDownV)
            val verts = floatArrayOf(
                -1f, -1f, 0f, 1f,
                 1f, -1f, 1f, 1f,
                -1f,  1f, 0f, 0f,
                 1f,  1f, 1f, 0f
            )
            return ByteBuffer.allocateDirect(verts.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .put(verts)
                .apply { position(0) }
        }

        private fun compileShader(type: Int, src: String): Int {
            val shader = GLES30.glCreateShader(type)
            if (shader == 0) return 0
            GLES30.glShaderSource(shader, src)
            GLES30.glCompileShader(shader)
            val status = IntArray(1)
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                Log.e(TAG, "Shader compile error ($type): ${GLES30.glGetShaderInfoLog(shader)}")
                GLES30.glDeleteShader(shader)
                return 0
            }
            return shader
        }

        private fun buildProgram(vsSrc: String, fsSrc: String): Int {
            val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
            val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
            if (vs == 0 || fs == 0) {
                if (vs != 0) GLES30.glDeleteShader(vs)
                if (fs != 0) GLES30.glDeleteShader(fs)
                return 0
            }
            val prog = GLES30.glCreateProgram()
            GLES30.glAttachShader(prog, vs)
            GLES30.glAttachShader(prog, fs)
            GLES30.glLinkProgram(prog)
            GLES30.glDeleteShader(vs)
            GLES30.glDeleteShader(fs)
            val status = IntArray(1)
            GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                Log.e(TAG, "Program link error: ${GLES30.glGetProgramInfoLog(prog)}")
                GLES30.glDeleteProgram(prog)
                return 0
            }
            return prog
        }

        private const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vUv = aUv;
}
"""

        // Exact inverse of gliff-proto::chroma::split_yuv444 + gliff-vk/shaders/recombine.comp
        // using GL_EXT_YUV_target raw YUV texel sampling (BT.709 limited range -> RGB).
        private const val FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
#extension GL_EXT_YUV_target : require
precision highp float;

uniform __samplerExternal2DY2YEXT uMainYuv;
uniform __samplerExternal2DY2YEXT uAuxYuv;
uniform mat4 uMainMat;
uniform mat4 uAuxMat;
uniform vec2 uSize;

in vec2 vUv;
out vec4 fragColor;

vec2 mapTex(mat4 m, vec2 topDownUv) {
    return (m * vec4(topDownUv.x, 1.0 - topDownUv.y, 0.0, 1.0)).xy;
}

vec3 bt709LimitedToRgb(float y8, float u8, float v8) {
    float y = y8 * 255.0 - 16.0;
    float cb = u8 * 255.0 - 128.0;
    float cr = v8 * 255.0 - 128.0;
    return clamp(vec3(
        1.1644 * y + 1.7927 * cr,
        1.1644 * y - 0.2132 * cb - 0.5329 * cr,
        1.1644 * y + 2.1124 * cb
    ) / 255.0, 0.0, 1.0);
}

void main() {
    vec2 px = clamp(floor(vUv * uSize), vec2(0.0), uSize - vec2(1.0));
    float ix = px.x;
    float iy = px.y;
    float oddX = mod(ix, 2.0);
    float oddY = mod(iy, 2.0);
    float bx = floor(ix * 0.5);
    float by = floor(iy * 0.5);
    float halfH = uSize.y * 0.5;

    vec2 uvPixel = (vec2(ix, iy) + vec2(0.5)) / uSize;
    vec3 mainSample = texture(uMainYuv, mapTex(uMainMat, uvPixel)).rgb;
    float y = mainSample.r;

    float u;
    float v;
    if (oddY < 0.5) {
        vec2 uvEven = (vec2(2.0 * bx, 2.0 * by) + vec2(0.5)) / uSize;
        if (oddX < 0.5) {
            vec3 m = texture(uMainYuv, mapTex(uMainMat, uvEven)).rgb;
            u = m.g;
            v = m.b;
        } else {
            vec3 a = texture(uAuxYuv, mapTex(uAuxMat, uvEven)).rgb;
            u = a.g;
            v = a.b;
        }
    } else {
        vec2 uvAuxU = (vec2(ix, by) + vec2(0.5)) / uSize;
        vec2 uvAuxV = (vec2(ix, halfH + by) + vec2(0.5)) / uSize;
        u = texture(uAuxYuv, mapTex(uAuxMat, uvAuxU)).r;
        v = texture(uAuxYuv, mapTex(uAuxMat, uvAuxV)).r;
    }

    fragColor = vec4(bt709LimitedToRgb(y, u, v), 1.0);
}
"""
    }
}
