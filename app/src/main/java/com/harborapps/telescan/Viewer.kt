package com.harborapps.telescan

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/** Copy of a mesh that the renderer owns, so the engine can rebuild its own copy at any time. */
class MeshData(val vertices: ByteBuffer, val indices: ByteBuffer, val lo: FloatArray, val hi: FloatArray, val triangles: Int) {
    companion object {
        private fun copy(b: ByteBuffer): ByteBuffer = ByteBuffer.allocateDirect(b.capacity()).order(ByteOrder.nativeOrder()).also { b.rewind(); it.put(b); it.rewind() }
        fun from(h: Long, e: FloatArray): MeshData? { val v = Native.vertexBuffer(h) ?: return null; val i = Native.indexBuffer(h) ?: return null; return MeshData(copy(v), copy(i), e.copyOfRange(1, 4), e.copyOfRange(4, 7), e[0].toInt()) }
        fun ofPart(p: Long): MeshData? { val e = Native.partInfo(p); val v = Native.partVertices(p) ?: return null; val i = Native.partIndices(p) ?: return null; return MeshData(copy(v), copy(i), e.copyOfRange(1, 4), e.copyOfRange(4, 7), e[0].toInt()) }
    }
}

/** Orbiting 3D view: one finger turns, two fingers move and zoom, a tap picks a point. */
@SuppressLint("ViewConstructor")
class ModelView(ctx: Context) : GLSurfaceView(ctx), GLSurfaceView.Renderer {
    var onTap: ((FloatArray, FloatArray) -> Unit)? = null; var onMoved: (() -> Unit)? = null
    /** 0 plain, 1 colour, 2 weak spots */ @Volatile var look = 1; @Volatile var gridStep = 0f    // model units, 0 = no grid
    private var yaw = -0.9f; private var pitch = 0.55f; private var dist = 3f; private val target = floatArrayOf(0f, 0f, 0f); private var size = 1f
    private var mesh: MeshData? = null; private var prog = 0; private var lineProg = 0; private val buf = IntArray(3); private var count = 0; private var gridCount = 0; private var gridFor = 0f; private var fresh = true; private var framed = false

    init {
        setEGLContextClientVersion(3); setEGLConfigChooser(8, 8, 8, 8, 24, 0); setRenderer(this); renderMode = RENDERMODE_WHEN_DIRTY; preserveEGLContextOnPause = true
        val tap = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean { ray(e.x, e.y)?.let { (o, d) -> onTap?.invoke(o, d) }; return true } })
        val zoom = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() { override fun onScale(d: ScaleGestureDetector): Boolean { dist = (dist / d.scaleFactor).coerceIn(size * .15f, size * 8); moved(); return true } })
        var lx = 0f; var ly = 0f; var fingers = 0
        setOnTouchListener { v, e ->
            tap.onTouchEvent(e); zoom.onTouchEvent(e); var x = 0f; var y = 0f; val up = e.actionMasked == MotionEvent.ACTION_POINTER_UP; var n = 0; for (i in 0 until e.pointerCount) if (!(up && i == e.actionIndex)) { x += e.getX(i); y += e.getY(i); n++ }; if (n > 0) { x /= n; y /= n }
            if (e.actionMasked == MotionEvent.ACTION_MOVE && n == fingers) { val dx = x - lx; val dy = y - ly
                if (n == 1) { yaw -= dx * .008f; pitch = (pitch + dy * .008f).coerceIn(-1.5f, 1.5f) } else { val k = dist * .9f / max(1, height); val (r, u) = axes(); for (i in 0..2) target[i] += (-dx * r[i] + dy * u[i]) * k }; moved() }
            lx = x; ly = y; fingers = n; if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick(); true }
    }
    private fun moved() { onMoved?.invoke(); requestRender() }
    private fun axes(): Pair<FloatArray, FloatArray> { val r = floatArrayOf(-sin(yaw), cos(yaw), 0f); val f = floatArrayOf(-cos(pitch) * cos(yaw), -cos(pitch) * sin(yaw), -sin(pitch)); return r to floatArrayOf(r[1] * f[2] - r[2] * f[1], r[2] * f[0] - r[0] * f[2], r[0] * f[1] - r[1] * f[0]) }
    private fun eye() = floatArrayOf(target[0] + dist * cos(pitch) * cos(yaw), target[1] + dist * cos(pitch) * sin(yaw), target[2] + dist * sin(pitch))

    fun setMesh(m: MeshData?) { mesh = m; if (m != null && !framed) { framed = true; for (i in 0..2) target[i] = (m.lo[i] + m.hi[i]) / 2; size = maxOf(m.hi[0] - m.lo[0], m.hi[1] - m.lo[1], m.hi[2] - m.lo[2], 1e-6f); dist = size * 2.4f }; queueEvent { fresh = true }; moved() }
    fun showFresh(m: MeshData?) { framed = false; setMesh(m) }
    fun reframe() { framed = false; yaw = -0.9f; pitch = 0.55f; setMesh(mesh) }

    private fun mvp(): FloatArray { val p = FloatArray(16); val v = FloatArray(16); val o = FloatArray(16); val a = width / max(1, height).toFloat(); val t = .42f * dist * .02f; val w = if (a < 1) t else t * a; val h = if (a < 1) t / a else t
        Matrix.frustumM(p, 0, -w, w, -h, h, dist * .02f, dist + size * 12); val e = eye(); Matrix.setLookAtM(v, 0, e[0], e[1], e[2], target[0], target[1], target[2], 0f, 0f, 1f); Matrix.multiplyMM(o, 0, p, 0, v, 0); return o }
    fun project(x: FloatArray): Pair<Float, Float>? { if (width == 0) return null; val r = FloatArray(4); Matrix.multiplyMV(r, 0, mvp(), 0, floatArrayOf(x[0], x[1], x[2], 1f), 0); if (r[3] <= 0) return null; return (r[0] / r[3] + 1) / 2 * width to (1 - r[1] / r[3]) / 2 * height }
    private fun ray(x: Float, y: Float): Pair<FloatArray, FloatArray>? { val inv = FloatArray(16); if (!Matrix.invertM(inv, 0, mvp(), 0)) return null; val r = FloatArray(4); Matrix.multiplyMV(r, 0, inv, 0, floatArrayOf(2 * x / width - 1, 1 - 2 * y / height, .5f, 1f), 0); val e = eye(); val d = FloatArray(3) { r[it] / r[3] - e[it] }; val l = Matrix.length(d[0], d[1], d[2]); return e to FloatArray(3) { d[it] / l } }

    private fun program(v: String, f: String): Int { fun sh(t: Int, s: String) = glCreateShader(t).also { glShaderSource(it, "#version 300 es\n$s"); glCompileShader(it); val ok = IntArray(1); glGetShaderiv(it, GL_COMPILE_STATUS, ok, 0); if (ok[0] == 0) android.util.Log.e("TeleScan", "shader: " + glGetShaderInfoLog(it)) }
        return glCreateProgram().also { glAttachShader(it, sh(GL_VERTEX_SHADER, v)); glAttachShader(it, sh(GL_FRAGMENT_SHADER, f)); glLinkProgram(it) } }
    override fun onSurfaceCreated(g: GL10?, c: EGLConfig?) {
        prog = program("layout(location=0) in vec3 p; layout(location=1) in vec3 n; layout(location=2) in vec4 c; uniform mat4 m; out vec3 N; out vec4 C; void main(){ gl_Position=m*vec4(p,1.0); N=n; C=c; }",
            "precision mediump float; in vec3 N; in vec4 C; uniform vec3 e; uniform float k; out vec4 o; void main(){ vec3 n=normalize(N); if(!gl_FrontFacing) n=-n; float h=max(dot(n,normalize(e+vec3(0.0,0.0,0.6))),0.0); float a=0.5+0.5*n.z; vec3 clay=vec3(0.80,0.85,0.88)*(0.28*a+0.12+0.68*h); vec3 col=C.rgb*(0.75+0.35*h); vec3 weak=mix(vec3(0.85,0.25,0.18),mix(vec3(0.97,0.76,0.15),clay,smoothstep(0.22,0.42,C.a)),smoothstep(0.04,0.2,C.a))*(0.5+0.6*h); o=vec4(gl_FrontFacing?(k>1.5?weak:mix(clay,col,k)):vec3(0.45,0.22,0.2),1.0); }")
        lineProg = program("layout(location=0) in vec3 p; uniform mat4 m; void main(){ gl_Position=m*vec4(p,1.0); }", "precision mediump float; out vec4 o; void main(){ o=vec4(0.20,0.36,0.44,1.0); }"); glGenBuffers(3, buf, 0); fresh = true; gridFor = 0f; glEnable(GL_DEPTH_TEST)
    }
    override fun onSurfaceChanged(g: GL10?, w: Int, h: Int) { glViewport(0, 0, w, h); post { onMoved?.invoke() } }
    override fun onDrawFrame(g: GL10?) {
        glClearColor(0.09f, 0.19f, 0.24f, 1f); glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT); val m = mesh ?: return
        if (fresh) { fresh = false; glBindBuffer(GL_ARRAY_BUFFER, buf[0]); glBufferData(GL_ARRAY_BUFFER, m.vertices.capacity(), m.vertices, GL_STATIC_DRAW); glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buf[1]); glBufferData(GL_ELEMENT_ARRAY_BUFFER, m.indices.capacity(), m.indices, GL_STATIC_DRAW); count = m.indices.capacity() / 4 }
        val t = mvp(); drawGrid(t); glUseProgram(prog); glUniformMatrix4fv(glGetUniformLocation(prog, "m"), 1, false, t, 0); val e = eye(); glUniform3f(glGetUniformLocation(prog, "e"), (e[0] - target[0]) / dist, (e[1] - target[1]) / dist, (e[2] - target[2]) / dist); glUniform1f(glGetUniformLocation(prog, "k"), look.toFloat())
        glBindBuffer(GL_ARRAY_BUFFER, buf[0]); glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buf[1]); for (i in 0..2) glEnableVertexAttribArray(i); glVertexAttribPointer(0, 3, GL_FLOAT, false, 28, 0); glVertexAttribPointer(1, 3, GL_FLOAT, false, 28, 12); glVertexAttribPointer(2, 4, GL_UNSIGNED_BYTE, true, 28, 24); glDrawElements(GL_TRIANGLES, count, GL_UNSIGNED_INT, 0)
        glBindBuffer(GL_ARRAY_BUFFER, 0); glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0); glDisableVertexAttribArray(1); glDisableVertexAttribArray(2)
    }
    private fun drawGrid(t: FloatArray) { val s = gridStep; if (s <= 0) return
        if (gridFor != s) { gridFor = s; val n = 12; val f = ByteBuffer.allocateDirect((2 * n + 1) * 4 * 12).order(ByteOrder.nativeOrder()); val r = n * s; for (i in -n..n) { val q = i * s; for (v in floatArrayOf(q, -r, 0f, q, r, 0f, -r, q, 0f, r, q, 0f)) f.putFloat(v) }; f.rewind(); glBindBuffer(GL_ARRAY_BUFFER, buf[2]); glBufferData(GL_ARRAY_BUFFER, f.capacity(), f, GL_STATIC_DRAW); gridCount = (2 * n + 1) * 4 }
        glUseProgram(lineProg); glUniformMatrix4fv(glGetUniformLocation(lineProg, "m"), 1, false, t, 0); glEnableVertexAttribArray(0); glBindBuffer(GL_ARRAY_BUFFER, buf[2]); glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, 0); glDrawArrays(GL_LINES, 0, gridCount); glBindBuffer(GL_ARRAY_BUFFER, 0) }
}
