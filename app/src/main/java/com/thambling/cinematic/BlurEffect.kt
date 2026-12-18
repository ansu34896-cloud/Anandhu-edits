package com.thambling.cinematic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.opengl.GLES20
import androidx.media3.common.GlObjectsProvider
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
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.mlkit.vision.segmentation.Segmentation
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/** mode 1 = person focus (blur background), 2 = blurred fill 16:9, 3 = blurred fill 21:9 */
fun blurOutSize(mode: Int, w: Int, h: Int): Pair<Int, Int> {
    if (mode < 2) return Pair(w, h)
    val aspect = if (mode == 2) 16f / 9f else 2.39f
    if (aspect <= w.toFloat() / h) return Pair(w, h)
    val oh = (min(h, 1080) / 2) * 2
    val ow = ((oh * aspect).toInt() / 2) * 2
    return Pair(ow, oh)
}

@androidx.annotation.OptIn(UnstableApi::class)
class BlurEffect(private val mode: Int, private val strength: Float) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        try { BlurProgram(mode, strength, useHdr) } catch (e: Exception) { throw VideoFrameProcessingException(e) }
}

@androidx.annotation.OptIn(UnstableApi::class)
private class BlurProgram(val mode: Int, val strength: Float, hdr: Boolean) : BaseGlShaderProgram(hdr, 1) {

    private val program = GlProgram(VERT, FRAG)
    private var inW = 0; private var inH = 0; private var outW = 0; private var outH = 0
    private var readBuf: ByteBuffer? = null
    private var full: Bitmap? = null
    private var fbo = 0
    private var maskTex = 0
    private var frame = 0
    private val segmenter = if (mode == 1)
        Segmentation.getClient(SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build()) else null

    init {
        program.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(),
            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        inW = inputWidth; inH = inputHeight
        val o = blurOutSize(mode, inW, inH)
        outW = o.first; outH = o.second
        if (mode == 1) readBuf = ByteBuffer.allocateDirect(inW * inH * 4)
        return Size(outW, outH)
    }

    private fun ensureMaskTex() {
        if (maskTex != 0) return
        val a = IntArray(1)
        GLES20.glGenTextures(1, a, 0)
        maskTex = a[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        uploadMask(1, 1, byteArrayOf(-1)) // all white = everything is "person" until first mask arrives
    }

    private fun uploadMask(w: Int, h: Int, data: ByteArray) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(data))
    }

    private fun updateMask(tex: Int) {
        val seg = segmenter ?: return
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
        val sc = 256f / max(inW, inH)
        val m = Matrix().apply { setScale(sc, -sc) } // GL rows are bottom-up, flip to upright
        val small = Bitmap.createBitmap(fb, 0, 0, inW, inH, m, true)
        val mask = Tasks.await(seg.process(InputImage.fromBitmap(small, 0)))
        val mb = mask.buffer
        mb.rewind()
        val n = mask.width * mask.height
        val bytes = ByteArray(n)
        for (i in 0 until n) bytes[i] = (mb.float.coerceIn(0f, 1f) * 255f).toInt().toByte()
        uploadMask(mask.width, mask.height, bytes)
        small.recycle()
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            ensureMaskTex()
            if (mode == 1 && frame++ % 2 == 0) {
                try { updateMask(inputTexId) } catch (_: Exception) {}
            }
            val srcAsp = inW.toFloat() / inH
            val fill = mode >= 2 && outW != inW
            val fw = if (fill) srcAsp / (outW.toFloat() / outH) else 1f
            val radius = if (mode == 1) 0.004f + strength * 0.03f else 0.006f + strength * 0.045f
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setSamplerTexIdUniform("uMask", maskTex, 1)
            program.setFloatUniform("uMode", mode.toFloat())
            program.setFloatUniform("uFw", fw)
            program.setFloatUniform("uRadius", radius)
            program.setFloatUniform("uAsp", srcAsp)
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
        segmenter?.close()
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
uniform sampler2D uMask;
uniform float uMode;
uniform float uFw;
uniform float uRadius;
uniform float uAsp;
varying vec2 vTexSamplingCoord;

vec3 blurAt(vec2 c, float r) {
  vec3 acc = texture2D(uTexSampler, c).rgb;
  float tot = 1.0;
  for (int i = 1; i < 32; i++) {
    float fi = float(i);
    float a = fi * 2.39996;
    float d = sqrt(fi / 32.0) * r;
    vec2 o = vec2(cos(a) / uAsp, sin(a)) * d;
    acc += texture2D(uTexSampler, clamp(c + o, 0.001, 0.999)).rgb;
    tot += 1.0;
  }
  return acc / tot;
}

void main() {
  vec2 uv = vTexSamplingCoord;
  if (uMode < 1.5) {
    vec3 sharp = texture2D(uTexSampler, uv).rgb;
    vec3 bl = blurAt(uv, uRadius);
    float m = texture2D(uMask, vec2(uv.x, 1.0 - uv.y)).r;
    m = smoothstep(0.3, 0.7, m);
    gl_FragColor = vec4(mix(bl, sharp, m), 1.0);
  } else {
    float x0 = (1.0 - uFw) * 0.5;
    if (uv.x >= x0 && uv.x <= x0 + uFw) {
      gl_FragColor = vec4(texture2D(uTexSampler, vec2((uv.x - x0) / uFw, uv.y)).rgb, 1.0);
    } else {
      vec2 s = vec2(uv.x, 0.5 + (uv.y - 0.5) * uFw);
      gl_FragColor = vec4(blurAt(s, uRadius) * 0.7, 1.0);
    }
  }
}"""
    }
}
