package dev.capturekit.sample.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.Log
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Orbit viewer for a [RoomModel]: one finger turns, two fingers pinch and move. Back faces are hidden, so from outside
 * the near walls disappear and the room opens like a doll's house. Draws only when something changes (no battery use at
 * rest); a gentle turn plays until the first touch.
 */
@SuppressLint("ViewConstructor")
class RoomViewer(ctx: Context, private val background: Int) : GLSurfaceView(ctx), GLSurfaceView.Renderer {
    @Volatile private var model: RoomModel? = null
    @Volatile private var dirty = false
    @Volatile private var yaw = 0.7f
    @Volatile private var pitch = 0.75f
    @Volatile private var zoom = 1f
    @Volatile private var panX = 0f
    @Volatile private var panY = 0f
    @Volatile private var idleTurn = true

    private var program = 0
    private var vbo = 0
    private var ibo = 0
    private var vao = 0
    private var drawCount = 0
    private var mesh = true
    private var radius = 2f
    private var height = 2.5f
    private var aspect = 1f
    private var lastFrame = 0L

    private val proj = FloatArray(16); private val view = FloatArray(16); private val mvp = FloatArray(16)

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { zoom = (zoom / d.scaleFactor).coerceIn(0.25f, 3f); requestRender(); return true }
    })
    private var lastX = 0f
    private var lastY = 0f
    private var lastCount = 0

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        preserveEGLContextOnPause = true
        setRenderer(this)
        renderMode = RENDERMODE_CONTINUOUSLY
        contentDescription = "3D model. Drag with one finger to turn, pinch to zoom."
    }

    fun show(m: RoomModel) { model = m; dirty = true; requestRender() }

    fun reset() { yaw = 0.7f; pitch = 0.75f; zoom = 1f; panX = 0f; panY = 0f; requestRender() }

    @SuppressLint("ClickableViewAccessibility")   // a drag surface: there is nothing to click
    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        scaler.onTouchEvent(e)
        if (idleTurn) { idleTurn = false; renderMode = RENDERMODE_WHEN_DIRTY }
        var x = 0f; var y = 0f
        val up = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
        var n = 0
        for (i in 0 until e.pointerCount) if (i != up) { x += e.getX(i); y += e.getY(i); n++ }
        if (n == 0) return true
        x /= n; y /= n
        if (e.actionMasked == MotionEvent.ACTION_MOVE && n == lastCount) {
            val dx = (x - lastX) / width; val dy = (y - lastY) / width
            if (n == 1) {
                yaw -= dx * 4.2f
                pitch = (pitch + dy * 3f).coerceIn(-0.25f, 1.5f)
            } else {
                panX -= dx * 2.2f * zoom; panY += dy * 2.2f * zoom
                panX = panX.coerceIn(-1.5f, 1.5f); panY = panY.coerceIn(-1.5f, 1.5f)
            }
            requestRender()
        }
        lastX = x; lastY = y; lastCount = n
        if (e.actionMasked == MotionEvent.ACTION_DOWN) lastCount = 1
        return true
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        program = link(VERT, FRAG)
        vbo = 0; ibo = 0; vao = 0; drawCount = 0
        dirty = model != null
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glCullFace(GLES30.GL_BACK)
        GLES30.glClearColor((background shr 16 and 255) / 255f, (background shr 8 and 255) / 255f, (background and 255) / 255f, 1f)
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        GLES30.glViewport(0, 0, w, h)
        aspect = w.toFloat() / h.coerceAtLeast(1)
    }

    override fun onDrawFrame(gl: GL10?) {
        val m = model
        if (dirty && m != null) { dirty = false; upload(m) }
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        val now = System.nanoTime()
        if (idleTurn && lastFrame != 0L) yaw += ((now - lastFrame) / 1e9f).coerceAtMost(0.1f) * 0.18f
        lastFrame = now
        if (drawCount == 0 || program == 0) return
        val dist = hypot(radius, height) * 2.1f * zoom * (if (aspect < 1f) 1f / aspect.coerceAtLeast(0.6f) else 1f)
        val cy = height * 0.42f
        val ex = dist * cos(pitch) * sin(yaw); val ey = cy + dist * sin(pitch); val ez = dist * cos(pitch) * cos(yaw)
        val rx = cos(yaw); val rz = -sin(yaw)
        val px = panX * radius * rx; val pz = panX * radius * rz; val py = panY * radius
        Matrix.perspectiveM(proj, 0, 42f, aspect, 0.05f, dist + radius * 6f + 10f)
        Matrix.setLookAtM(view, 0, ex + px, ey + py, ez + pz, px, cy + py, pz, 0f, 1f, 0f)
        Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)
        GLES30.glUseProgram(program)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uMvp"), 1, false, mvp, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uPoint"), (9f / zoom).coerceIn(3f, 22f))
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uLit"), if (mesh) 1f else 0f)
        GLES30.glBindVertexArray(vao)
        if (mesh) {
            GLES30.glEnable(GLES30.GL_CULL_FACE)
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, drawCount, GLES30.GL_UNSIGNED_INT, 0)
        } else {
            GLES30.glDisable(GLES30.GL_CULL_FACE)
            GLES30.glDrawArrays(GLES30.GL_POINTS, 0, drawCount)
        }
        GLES30.glBindVertexArray(0)
    }

    private fun upload(m: RoomModel) {
        if (vao != 0) { GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0); GLES30.glDeleteBuffers(2, intArrayOf(vbo, ibo), 0) }
        val ids = IntArray(2)
        GLES30.glGenBuffers(2, ids, 0); vbo = ids[0]; ibo = ids[1]
        GLES30.glGenVertexArrays(1, ids, 0); vao = ids[0]
        GLES30.glBindVertexArray(vao)
        val stride = if (m.isMesh) RoomModel.MESH_STRIDE else RoomModel.CLOUD_STRIDE
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        m.vertices.rewind()
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, m.vertices.capacity(), m.vertices, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, stride, 0)
        if (m.isMesh) {
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, stride, 12)
        } else GLES30.glDisableVertexAttribArray(1)
        GLES30.glEnableVertexAttribArray(2)
        GLES30.glVertexAttribPointer(2, 4, GLES30.GL_UNSIGNED_BYTE, true, stride, if (m.isMesh) 24 else 12)
        m.indices?.let {
            it.rewind()
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ibo)
            GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, it.capacity(), it, GLES30.GL_STATIC_DRAW)
        }
        GLES30.glBindVertexArray(0)
        mesh = m.isMesh; radius = m.radius; height = m.height
        drawCount = if (m.isMesh) m.indexCount else m.count
    }

    private fun link(vs: String, fs: String): Int {
        fun shader(type: Int, src: String) = GLES30.glCreateShader(type).also { GLES30.glShaderSource(it, src); GLES30.glCompileShader(it) }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, shader(GLES30.GL_VERTEX_SHADER, vs))
        GLES30.glAttachShader(p, shader(GLES30.GL_FRAGMENT_SHADER, fs))
        GLES30.glLinkProgram(p)
        val ok = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).asIntBuffer()
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok)
        if (ok.get(0) == 0) { Log.e("CKViewer", "shader: ${GLES30.glGetProgramInfoLog(p)}"); return 0 }
        return p
    }

    private companion object {
        const val VERT = """#version 300 es
layout(location=0) in vec3 aPos; layout(location=1) in vec3 aNor; layout(location=2) in vec4 aCol;
uniform mat4 uMvp; uniform float uPoint; uniform float uLit;
out vec3 vCol;
void main() {
  gl_Position = uMvp * vec4(aPos, 1.0);
  gl_PointSize = clamp(uPoint * 3.0 / max(gl_Position.w, 0.1), 1.5, 14.0);
  float l = 0.82 + 0.18 * clamp(dot(aNor, normalize(vec3(0.35, 0.85, 0.4))), -1.0, 1.0);
  vCol = aCol.rgb * mix(1.0, l, uLit);
}"""
        const val FRAG = """#version 300 es
precision mediump float;
in vec3 vCol; out vec4 o;
void main() { o = vec4(pow(vCol, vec3(0.92)), 1.0); }"""
    }
}
