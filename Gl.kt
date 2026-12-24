package cam

import android.graphics.SurfaceTexture
import android.opengl.*
import android.opengl.GLES30 as G
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.camera.core.*
import androidx.core.util.Consumer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor

class Lut(val name: String, val size: Int, val rgb: ByteArray)

fun parseCube(name: String, lines: Sequence<String>): Lut {
    var n = 0; var i = 0; var data = ByteArray(0)
    for (raw in lines) {
        val p = raw.trim().split(Regex("\\s+"))
        if (p[0] == "LUT_3D_SIZE") { n = p[1].toInt(); require(n in 2..65); data = ByteArray(n * n * n * 3) }
        else if (p.size == 3 && p[0].toFloatOrNull() != null) {
            require(i + 3 <= data.size) { "Bad cube size" }
            for (v in p) data[i++] = (v.toFloat().coerceIn(0f, 1f) * 255).toInt().toByte()
        }
    }
    require(n > 0 && i == data.size) { "Incomplete cube" }
    return Lut(name, n, data)
}

fun tealOrange(n: Int = 17): Lut {
    val d = ByteArray(n * n * n * 3); var i = 0
    for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
        val c = floatArrayOf(r / (n - 1f), g / (n - 1f), b / (n - 1f))
        val t = (c[0] * .3f + c[1] * .6f + c[2] * .1f - .5f) * .16f
        c[0] += t; c[2] -= t
        for (v in c) d[i++] = (v.coerceIn(0f, 1f) * 255).toInt().toByte()
    }
    return Lut("Teal/Orange", n, d)
}

object Look {
    @Volatile var flat = false
    @Volatile var lut: Lut? = null
    @Volatile var zebra = false
    @Volatile var peaking = false
}

private const val VS = """#version 300 es
uniform mat4 uTex; out vec2 uv;
void main(){ vec2 p = vec2((gl_VertexID<<1)&2, gl_VertexID&2);
  uv = (uTex*vec4(p,0,1)).xy; gl_Position = vec4(p*2.0-1.0,0,1); }"""

private const val FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float; precision mediump sampler3D;
uniform samplerExternalOES uCam; uniform sampler3D uLut;
uniform int uFlat,uZebra,uPeak; uniform float uN; uniform vec2 uPx;
in vec2 uv; out vec4 o;
float luma(vec3 c){ return dot(c,vec3(.2126,.7152,.0722)); }
void main(){
  vec3 src = texture(uCam,uv).rgb, c = src;
  if(uFlat==1) c = .08 + .84*log(1.0+5.0*c)/log(6.0);
  if(uN>0.0) c = texture(uLut, c*((uN-1.0)/uN) + .5/uN).rgb;
  if(uPeak==1){ float l=luma(src);
    float e=abs(l-luma(texture(uCam,uv+vec2(uPx.x,0)).rgb))+abs(l-luma(texture(uCam,uv+vec2(0,uPx.y)).rgb));
    if(e>.14) c=vec3(1,.1,.1); }
  if(uZebra==1 && luma(src)>.95 && mod(gl_FragCoord.x+gl_FragCoord.y,16.0)<8.0) c=vec3(0);
  o = vec4(c,1);
}"""

/** One GL thread per target, so assist overlays reach the preview and never the recording. */
class GlProcessor(private val assists: Boolean, private val onHist: (FloatArray) -> Unit = {}) : SurfaceProcessor {
    private val thread = HandlerThread("gl-$assists").apply { start() }
    private val handler = Handler(thread.looper)
    val executor = Executor { handler.post(it) }
    private val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private lateinit var cfg: EGLConfig
    private lateinit var ctx: EGLContext
    private lateinit var pbuf: EGLSurface
    private var prog = 0
    private var lutTex = 0
    private var loaded: Lut? = null
    private var frame = 0
    private val outs = mutableMapOf<SurfaceOutput, EGLSurface>()
    private val st = FloatArray(16)
    private val m = FloatArray(16)
    private val small = ByteBuffer.allocateDirect(64 * 36 * 4).order(ByteOrder.nativeOrder())

    init { handler.post { initGl() } }

    private fun initGl() {
        val v = IntArray(2); EGL14.eglInitialize(dpy, v, 0, v, 1)
        val cfgs = arrayOfNulls<EGLConfig>(1)
        EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x40, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            0x3142, 1, EGL14.EGL_NONE), 0, cfgs, 0, 1, v, 0)
        cfg = cfgs[0]!!
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        pbuf = EGL14.eglCreatePbufferSurface(dpy, cfg, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        current(pbuf)
        prog = G.glCreateProgram()
        for ((type, src) in listOf(G.GL_VERTEX_SHADER to VS, G.GL_FRAGMENT_SHADER to FS)) {
            val s = G.glCreateShader(type); G.glShaderSource(s, src); G.glCompileShader(s); G.glAttachShader(prog, s)
        }
        G.glLinkProgram(prog)
        val ok = IntArray(1); G.glGetProgramiv(prog, G.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { G.glGetProgramInfoLog(prog) }
    }

    private fun current(s: EGLSurface) { EGL14.eglMakeCurrent(dpy, s, s, ctx) }
    private fun uni(n: String) = G.glGetUniformLocation(prog, n)

    override fun onInputSurface(request: SurfaceRequest) {
        current(pbuf)
        val id = IntArray(1); G.glGenTextures(1, id, 0)
        G.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id[0])
        G.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, G.GL_TEXTURE_MIN_FILTER, G.GL_LINEAR)
        val size = request.resolution
        val tex = SurfaceTexture(id[0]).apply { setDefaultBufferSize(size.width, size.height) }
        val surface = Surface(tex)
        request.provideSurface(surface, executor) {
            tex.setOnFrameAvailableListener(null); tex.release(); surface.release(); G.glDeleteTextures(1, id, 0)
        }
        tex.setOnFrameAvailableListener({ draw(it, id[0], 1f / size.width, 1f / size.height) }, handler)
    }

    override fun onOutputSurface(output: SurfaceOutput) {
        val s = output.getSurface(executor) {
            outs.remove(output)?.let { e -> current(pbuf); EGL14.eglDestroySurface(dpy, e) }
            output.close()
        }
        outs[output] = EGL14.eglCreateWindowSurface(dpy, cfg, s, intArrayOf(EGL14.EGL_NONE), 0)
    }

    private fun draw(tex: SurfaceTexture, id: Int, px: Float, py: Float) {
        if (!thread.isAlive) return
        current(pbuf)
        try { tex.updateTexImage() } catch (e: RuntimeException) { return }
        tex.getTransformMatrix(st)
        val lut = Look.lut
        if (lut !== loaded) upload(lut)
        for ((out, egl) in outs) {
            current(egl)
            out.updateTransformMatrix(m, st)
            G.glUseProgram(prog)
            G.glActiveTexture(G.GL_TEXTURE0); G.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
            G.glActiveTexture(G.GL_TEXTURE1); G.glBindTexture(G.GL_TEXTURE_3D, lutTex)
            G.glUniform1i(uni("uCam"), 0); G.glUniform1i(uni("uLut"), 1)
            G.glUniform1f(uni("uN"), loaded?.size?.toFloat() ?: 0f)
            G.glUniform1i(uni("uFlat"), if (Look.flat) 1 else 0)
            G.glUniform2f(uni("uPx"), px, py)
            G.glUniformMatrix4fv(uni("uTex"), 1, false, m, 0)
            if (assists && ++frame % 10 == 0) histogram()
            G.glUniform1i(uni("uZebra"), if (assists && Look.zebra) 1 else 0)
            G.glUniform1i(uni("uPeak"), if (assists && Look.peaking) 1 else 0)
            G.glViewport(0, 0, out.size.width, out.size.height)
            G.glDrawArrays(G.GL_TRIANGLES, 0, 3)
            EGLExt.eglPresentationTimeANDROID(dpy, egl, tex.timestamp)
            EGL14.eglSwapBuffers(dpy, egl)
        }
    }

    private fun histogram() {
        G.glUniform1i(uni("uZebra"), 0); G.glUniform1i(uni("uPeak"), 0)
        G.glViewport(0, 0, 64, 36); G.glDrawArrays(G.GL_TRIANGLES, 0, 3)
        small.clear(); G.glReadPixels(0, 0, 64, 36, G.GL_RGBA, G.GL_UNSIGNED_BYTE, small)
        val h = FloatArray(32)
        for (i in 0 until 64 * 36) {
            fun c(k: Int) = small.get(i * 4 + k).toInt() and 255
            h[(c(0) * 2 + c(1) * 7 + c(2)) / 10 / 8] += 1f
        }
        val max = h.max()
        onHist(FloatArray(32) { h[it] / max })
    }

    private fun upload(l: Lut?) {
        if (lutTex != 0) G.glDeleteTextures(1, intArrayOf(lutTex), 0)
        lutTex = 0; loaded = l
        if (l == null) return
        val id = IntArray(1); G.glGenTextures(1, id, 0); lutTex = id[0]
        G.glBindTexture(G.GL_TEXTURE_3D, lutTex)
        for (p in intArrayOf(G.GL_TEXTURE_MIN_FILTER, G.GL_TEXTURE_MAG_FILTER)) G.glTexParameteri(G.GL_TEXTURE_3D, p, G.GL_LINEAR)
        for (p in intArrayOf(G.GL_TEXTURE_WRAP_S, G.GL_TEXTURE_WRAP_T, G.GL_TEXTURE_WRAP_R)) G.glTexParameteri(G.GL_TEXTURE_3D, p, G.GL_CLAMP_TO_EDGE)
        G.glPixelStorei(G.GL_UNPACK_ALIGNMENT, 1)
        val b = ByteBuffer.allocateDirect(l.rgb.size).put(l.rgb).apply { position(0) }
        G.glTexImage3D(G.GL_TEXTURE_3D, 0, G.GL_RGB8, l.size, l.size, l.size, 0, G.GL_RGB, G.GL_UNSIGNED_BYTE, b)
    }

    fun release() { handler.post {
        outs.forEach { (o, e) -> EGL14.eglDestroySurface(dpy, e); o.close() }; outs.clear()
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(dpy, pbuf); EGL14.eglDestroyContext(dpy, ctx)
        thread.quitSafely()
    } }
}

class GlEffect(target: Int, p: GlProcessor) : CameraEffect(target, p.executor, p, Consumer { it.printStackTrace() })
