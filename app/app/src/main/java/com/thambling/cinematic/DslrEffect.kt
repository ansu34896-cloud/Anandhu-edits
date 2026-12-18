package com.thambling.cinematic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.DetectedObject
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import java.nio.ByteBuffer
import kotlin.math.hypot
import kotlin.math.max

/** DSLR-style bokeh. Subject = object under (tapU, tapV) (0..1, top-left origin); it is tracked frame by frame. */
@androidx.annotation.OptIn(UnstableApi::class)
class DslrEffect(private val tapU: Float, private val tapV: Float, private val aperture: Float) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        try { DslrProgram(tapU, tapV, aperture, useHdr) } catch (e: Exception) { throw VideoFrameProcessingException(e) }
}

@androidx.annotation.OptIn(UnstableApi::class)
private class DslrProgram(val tapU: Float, val tapV: Float, val aperture: Float, hdr: Boolean) :
    BaseGlShaderProgram(hdr, 1) {

    private val program = GlProgram(VERT, FRAG)
    private var inW = 0
    private var inH = 0
    private var readBuf: ByteBuffer? = null
    private var full: Bitmap? = null
    private var fbo = 0
    private var frame = 0
    private var lost = 0
    private var trackId: Int? = null
    private var cx = tapU
    private var cy = tapV
    private var hw = 0.18f
    private var hh = 0.22f

    private val detector = ObjectDetection.getClient(
        ObjectDetectorOptions.Builder()
            .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
            .enableMultipleObjects()
            .build()
    )

    init {
        program.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(),
            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        inW = inputWidth
        inH = inputHeight
        readBuf = ByteBuffer.allocateDirect(inW * inH * 4)
        return Size(inW, inH)
    }

    private fun updateTrack(tex: Int) {
        val buf = readBuf ?: return
        val prev = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prev, 0)
        try {
            if (fbo == 0) { val a = IntArray(1); GLES20.glGenFramebuffers(1, a, 0); fbo = a[0] }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, tex, 0)
            buf.rewind()
            GLES20.glReadPixels(0, 0, inW, inH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prev[0])
        }
        val fb = full ?: Bitmap.createBitmap(inW, inH, Bitmap.Config.ARGB_8888).also { full = it }
        buf.rewind()
        fb.copyPixelsFromBuffer(buf)
        val sc = 320f / max(inW, inH)
        val m = Matrix().apply { setScale(sc, -sc) } // GL rows are bottom-up: flip to upright
        val small = Bitmap.createBitmap(fb, 0, 0, inW, inH, m, true)
        val objs: List<DetectedObject> = Tasks.await(detector.process(InputImage.fromBitmap(small, 0)))
        val sw = small.width.toFloat()
        val sh = small.height.toFloat()

        var chosen: DetectedObject? = null
        val id = trackId
        if (id != null) chosen = objs.firstOrNull { it.trackingId == id }
        if (chosen == null && (id == null || lost > 15)) {
            val tx = (tapU * sw).toInt()
            val ty = (tapV * sh).toInt()
            chosen = objs.firstOrNull { o ->
                val b = o.boundingBox
                tx >= b.left && tx <= b.right && ty >= b.top && ty <= b.bottom
            } ?: objs.minByOrNull { o ->
                hypot(o.boundingBox.exactCenterX() / sw - tapU, o.boundingBox.exactCenterY() / sh - tapV)
            }
            if (chosen != null) trackId = chosen.trackingId
        }
        if (chosen != null) {
            lost = 0
            val b = chosen.boundingBox
            val tcx = b.exactCenterX() / sw
            val tcy = b.exactCenterY() / sh
            val thw = b.width() / sw / 2f
            val thh = b.height() / sh / 2f
            cx += (tcx - cx) * 0.6f
            cy += (tcy - cy) * 0.6f
            hw += (thw - hw) * 0.5f
            hh += (thh - hh) * 0.5f
        } else {
            lost++
        }
        small.recycle()
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            if (frame++ % 2 == 0) {
                try { updateTrack(inputTexId) } catch (_: Exception) {}
            }
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setFloatUniform("uAsp", inW.toFloat() / inH)
            program.setFloatUniform("uCx", cx)
            program.setFloatUniform("uCy", 1f - cy) // GL v axis is bottom-up
            program.setFloatUniform("uHw", hw)
            program.setFloatUniform("uHh", hh)
            program.setFloatUniform("uRadius", 0.01f + aperture * 0.05f)
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try { program.delete() } catch (_: Exception) {}
        detector.close()
    }

    companion object {
        const val VERT = """
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}"""
        const val FRAG = """
precision highp float;
uniform sampler2D uTexSampler;
uniform float uAsp;
uniform float uCx;
uniform float uCy;
uniform float uHw;
uniform float uHh;
uniform float uRadius;
varying vec2 vTexSamplingCoord;

vec3 bokeh(vec2 c, float r) {
  vec3 acc = vec3(0.0);
  float tot = 0.0;
  for (int i = 0; i < 40; i++) {
    float fi = float(i);
    float a = fi * 2.39996;
    float d = sqrt((fi + 0.5) / 40.0) * r;
    vec2 o = vec2(cos(a) / uAsp, sin(a)) * d;
    vec3 s = texture2D(uTexSampler, clamp(c + o, 0.001, 0.999)).rgb;
    float l = dot(s, vec3(0.299, 0.587, 0.114));
    float w = 1.0 + 5.0 * smoothstep(0.75, 1.0, l);
    acc += s * w;
    tot += w;
  }
  return acc / tot;
}

void main() {
  vec2 uv = vTexSamplingCoord;
  vec3 sharp = texture2D(uTexSampler, uv).rgb;
  vec2 q = (uv - vec2(uCx, uCy)) / vec2(max(uHw * 1.15, 0.04), max(uHh * 1.15, 0.04));
  float amt = smoothstep(1.0, 2.2, length(q));
  vec3 bl = bokeh(uv, uRadius * amt);
  gl_FragColor = vec4(mix(sharp, bl, smoothstep(0.0, 0.35, amt)), 1.0);
}"""
    }
}
