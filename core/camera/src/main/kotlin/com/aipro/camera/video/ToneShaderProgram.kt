package com.aipro.camera.video

import android.graphics.Bitmap
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import com.aipro.common.AiproLog
import kotlinx.serialization.Serializable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** Colour/tone knobs of the video path. Serializable so a post job can be resumed later. */
@Serializable
data class VideoTone(
    val stretchLow: Int = 4,
    val stretchHigh: Int = 250,
    val contrast: Float = 1.06f,
    val saturation: Float = 1.0f,
    val sharpen: Float = 0.30f,
    val denoise: Float = 0.0f,
    val brightness: Float = 0.0f,
    val temperature: Float = 0.0f,
    val tint: Float = 0.0f,
    val shadows: Float = 0.0f,
    val highlights: Float = 0.0f,
    val gamma: Float = 1.0f,
    /** Exposure in stops; RGB wheels are independent lift/gamma/gain offsets. */
    val exposureEv: Float = 0.0f,
    val blackPoint: Float = 0.0f,
    val whitePoint: Float = 1.0f,
    val hueShift: Float = 0.0f,
    val vibrance: Float = 0.0f,
    val liftRed: Float = 0.0f,
    val liftGreen: Float = 0.0f,
    val liftBlue: Float = 0.0f,
    val gammaRed: Float = 1.0f,
    val gammaGreen: Float = 1.0f,
    val gammaBlue: Float = 1.0f,
    val gainRed: Float = 1.0f,
    val gainGreen: Float = 1.0f,
    val gainBlue: Float = 1.0f,
)

/**
 * GLES2 program that draws an external (camera/decoder) texture into a surface while applying the
 * tone chain used by both the live preview and the post-processing transcode.
 *
 * The same fragment code runs in both paths, so what the user sees live is the same math that is
 * baked into the saved enhanced video; only the inputs differ (surface size, presentation time).
 */
class ToneShaderProgram {

    private var program = 0
    private var texMatrixLocation = 0
    private var rollLocation = 0
    private var zoomLocation = 0
    private var aspectLocation = 0
    private var stretchLocation = 0
    private var contrastLocation = 0
    private var saturationLocation = 0
    private var sharpenLocation = 0
    private var texelLocation = 0
    private var brightnessLocation = 0
    private var temperatureLocation = 0
    private var tintLocation = 0
    private var shadowsLocation = 0
    private var highlightsLocation = 0
    private var gammaLocation = 0
    private var exposureLocation = 0
    private var levelsLocation = 0
    private var hueLocation = 0
    private var vibranceLocation = 0
    private var liftLocation = 0
    private var gammaRgbLocation = 0
    private var gainLocation = 0
    private var externalTextureLocation = 0
    private var bitmapTextureLocation = 0
    private var useBitmapLocation = 0
    private var aPosition = 0
    private var aTexCoord = 0

    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(FULL_RECT_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(FULL_RECT_COORDS); position(0) }

    val isCompiled: Boolean get() = program != 0

    fun compile(): Boolean {
        val vertex = loadShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = loadShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        if (vertex == 0 || fragment == 0) return false
        val created = GLES20.glCreateProgram()
        GLES20.glAttachShader(created, vertex)
        GLES20.glAttachShader(created, fragment)
        GLES20.glLinkProgram(created)
        val status = IntArray(1)
        GLES20.glGetProgramiv(created, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        if (status[0] != GLES20.GL_TRUE) {
            AiproLog.e(TAG, "link failed: ${GLES20.glGetProgramInfoLog(created)}")
            GLES20.glDeleteProgram(created)
            return false
        }
        program = created
        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
        texMatrixLocation = GLES20.glGetUniformLocation(program, "uTexMatrix")
        rollLocation = GLES20.glGetUniformLocation(program, "uRollRadians")
        zoomLocation = GLES20.glGetUniformLocation(program, "uZoom")
        aspectLocation = GLES20.glGetUniformLocation(program, "uAspect")
        stretchLocation = GLES20.glGetUniformLocation(program, "uStretch")
        contrastLocation = GLES20.glGetUniformLocation(program, "uContrast")
        saturationLocation = GLES20.glGetUniformLocation(program, "uSaturation")
        sharpenLocation = GLES20.glGetUniformLocation(program, "uSharpen")
        texelLocation = GLES20.glGetUniformLocation(program, "uTexelSize")
        brightnessLocation = GLES20.glGetUniformLocation(program, "uBrightness")
        temperatureLocation = GLES20.glGetUniformLocation(program, "uTemperature")
        tintLocation = GLES20.glGetUniformLocation(program, "uTint")
        shadowsLocation = GLES20.glGetUniformLocation(program, "uShadows")
        highlightsLocation = GLES20.glGetUniformLocation(program, "uHighlights")
        gammaLocation = GLES20.glGetUniformLocation(program, "uGamma")
        exposureLocation = GLES20.glGetUniformLocation(program, "uExposure")
        levelsLocation = GLES20.glGetUniformLocation(program, "uLevels")
        hueLocation = GLES20.glGetUniformLocation(program, "uHue")
        vibranceLocation = GLES20.glGetUniformLocation(program, "uVibrance")
        liftLocation = GLES20.glGetUniformLocation(program, "uLift")
        gammaRgbLocation = GLES20.glGetUniformLocation(program, "uGammaRgb")
        gainLocation = GLES20.glGetUniformLocation(program, "uGain")
        externalTextureLocation = GLES20.glGetUniformLocation(program, "uTexture")
        bitmapTextureLocation = GLES20.glGetUniformLocation(program, "uBitmapTexture")
        useBitmapLocation = GLES20.glGetUniformLocation(program, "uUseBitmap")
        return true
    }

    /** Draws an external decoder/camera texture. [texMatrix] comes from SurfaceTexture. */
    fun draw(
        textureId: Int,
        texMatrix: FloatArray,
        tone: VideoTone,
        rollRadians: Float = 0f,
        zoom: Float = 1f,
        texelWidth: Float = 0f,
        texelHeight: Float = 0f,
        aspect: Float = 1f,
    ) {
        drawInternal(
            textureId = textureId,
            externalTexture = true,
            texMatrix = texMatrix,
            tone = tone,
            rollRadians = rollRadians,
            zoom = zoom,
            texelWidth = texelWidth,
            texelHeight = texelHeight,
            aspect = aspect,
        )
    }

    /** Draws a model-generated bitmap into the same fixed-size encoder surface. */
    fun drawBitmap(
        bitmap: Bitmap,
        tone: VideoTone,
        rollRadians: Float = 0f,
        zoom: Float = 1f,
        texelWidth: Float = 0f,
        texelHeight: Float = 0f,
        aspect: Float = 1f,
    ): Boolean {
        if (program == 0 || bitmap.isRecycled) return false
        val texture = IntArray(1)
        GLES20.glGenTextures(1, texture, 0)
        val textureId = texture[0]
        if (textureId == 0) return false
        return try {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            drawInternal(
                textureId = textureId,
                externalTexture = false,
                texMatrix = BITMAP_FLIP_MATRIX,
                tone = tone,
                rollRadians = rollRadians,
                zoom = zoom,
                texelWidth = texelWidth,
                texelHeight = texelHeight,
                aspect = aspect,
            )
            GLES20.glGetError() == GLES20.GL_NO_ERROR
        } finally {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            GLES20.glDeleteTextures(1, texture, 0)
        }
    }

    private fun drawInternal(
        textureId: Int,
        externalTexture: Boolean,
        texMatrix: FloatArray,
        tone: VideoTone,
        rollRadians: Float,
        zoom: Float,
        texelWidth: Float,
        texelHeight: Float,
        aspect: Float,
    ) {
        if (program == 0) return
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(
            if (externalTexture) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D,
            if (externalTexture) textureId else 0,
        )
        GLES20.glUniform1i(externalTextureLocation, 0)
        GLES20.glUniform1i(bitmapTextureLocation, 1)
        GLES20.glUniform1f(useBitmapLocation, if (externalTexture) 0f else 1f)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(
            if (externalTexture) GLES20.GL_TEXTURE_2D else GLES20.GL_TEXTURE_2D,
            if (externalTexture) 0 else textureId,
        )
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniformMatrix4fv(texMatrixLocation, 1, false, texMatrix, 0)
        GLES20.glUniform1f(rollLocation, rollRadians)
        GLES20.glUniform1f(zoomLocation, zoom.coerceIn(1f, 2.5f))
        GLES20.glUniform1f(aspectLocation, aspect.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.1f, 10f) ?: 1f)
        GLES20.glUniform2f(
            stretchLocation,
            tone.stretchLow.coerceIn(0, 254).toFloat() / 255f,
            tone.stretchHigh.coerceIn(1, 255).toFloat() / 255f,
        )
        GLES20.glUniform1f(contrastLocation, tone.contrast.coerceIn(0.5f, 1.8f))
        GLES20.glUniform1f(saturationLocation, tone.saturation.coerceIn(0f, 2f))
        GLES20.glUniform1f(sharpenLocation, tone.sharpen.coerceIn(0f, 1.5f))
        GLES20.glUniform2f(texelLocation, texelWidth, texelHeight)
        GLES20.glUniform1f(brightnessLocation, tone.brightness.coerceIn(-0.5f, 0.5f))
        GLES20.glUniform1f(temperatureLocation, tone.temperature.coerceIn(-1f, 1f))
        GLES20.glUniform1f(tintLocation, tone.tint.coerceIn(-1f, 1f))
        GLES20.glUniform1f(shadowsLocation, tone.shadows.coerceIn(-1f, 1f))
        GLES20.glUniform1f(highlightsLocation, tone.highlights.coerceIn(-1f, 1f))
        GLES20.glUniform1f(gammaLocation, tone.gamma.coerceIn(0.5f, 2f))
        GLES20.glUniform1f(exposureLocation, tone.exposureEv.coerceIn(-4f, 4f))
        GLES20.glUniform2f(
            levelsLocation,
            tone.blackPoint.coerceIn(0f, 0.45f),
            tone.whitePoint.coerceIn(0.55f, 1f),
        )
        GLES20.glUniform1f(hueLocation, tone.hueShift.coerceIn(-180f, 180f) * (Math.PI.toFloat() / 180f))
        GLES20.glUniform1f(vibranceLocation, tone.vibrance.coerceIn(-1f, 1f))
        GLES20.glUniform3f(
            liftLocation,
            tone.liftRed.coerceIn(-0.25f, 0.25f),
            tone.liftGreen.coerceIn(-0.25f, 0.25f),
            tone.liftBlue.coerceIn(-0.25f, 0.25f),
        )
        GLES20.glUniform3f(
            gammaRgbLocation,
            tone.gammaRed.coerceIn(0.5f, 2f),
            tone.gammaGreen.coerceIn(0.5f, 2f),
            tone.gammaBlue.coerceIn(0.5f, 2f),
        )
        GLES20.glUniform3f(
            gainLocation,
            tone.gainRed.coerceIn(0.5f, 1.8f),
            tone.gainGreen.coerceIn(0.5f, 1.8f),
            tone.gainBlue.coerceIn(0.5f, 1.8f),
        )

        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        vertexBuffer.position(2)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(
            if (externalTexture) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D,
            0,
        )
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    fun release() {
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
    }

    private fun loadShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            AiproLog.e(TAG, "compile failed: " + GLES20.glGetShaderInfoLog(shader))
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private companion object {
        const val TAG = "ToneShader"

        /** x,y, u,v for two triangles covering the viewport (triangle strip). */
        // Android Bitmap row 0 is the top edge; OpenGL texture coordinates are bottom-up.
        val BITMAP_FLIP_MATRIX = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f,
        )
        val FULL_RECT_COORDS = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
        )

        const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uTexMatrix;
            uniform float uRollRadians;
            uniform float uZoom;
            uniform float uAspect;
            varying vec2 vTexCoord;
            void main() {
                // Rotate in pixel space; normalized UV rotation distorts wide video frames.
                vec2 p = vec2((aTexCoord.x - 0.5) * uAspect, aTexCoord.y - 0.5) / uZoom;
                float c = cos(uRollRadians);
                float s = sin(uRollRadians);
                p = vec2(p.x * c - p.y * s, p.x * s + p.y * c);
                vec2 uv = vec2(p.x / uAspect, p.y) + vec2(0.5, 0.5);
                vTexCoord = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
                gl_Position = aPosition;
            }
        """

        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            uniform sampler2D uBitmapTexture;
            uniform float uUseBitmap;
            uniform vec2 uStretch;
            uniform float uContrast;
            uniform float uSaturation;
            uniform float uSharpen;
            uniform vec2 uTexelSize;
            uniform float uBrightness;
            uniform float uTemperature;
            uniform float uTint;
            uniform float uShadows;
            uniform float uHighlights;
            uniform float uGamma;
            uniform float uExposure;
            uniform vec2 uLevels;
            uniform float uHue;
            uniform float uVibrance;
            uniform vec3 uLift;
            uniform vec3 uGammaRgb;
            uniform vec3 uGain;
            varying vec2 vTexCoord;

            vec3 rgbAt(vec2 uv) {
                return uUseBitmap > 0.5
                    ? texture2D(uBitmapTexture, uv).rgb
                    : texture2D(uTexture, uv).rgb;
            }

            void main() {
                vec3 c = rgbAt(vTexCoord);
                c *= exp2(uExposure);
                c += uLift;
                c *= uGain;
                c += vec3(uBrightness);
                c.r += uTemperature * 0.08;
                c.b -= uTemperature * 0.08;
                c.g += uTint * 0.04;

                // Shadows and highlights are shaped separately before the global contrast curve.
                float initialLuma = dot(c, vec3(0.299, 0.587, 0.114));
                float shadowMask = pow(1.0 - clamp(initialLuma, 0.0, 1.0), 2.0);
                float highlightMask = pow(clamp(initialLuma, 0.0, 1.0), 2.0);
                c += uShadows * shadowMask * 0.22;
                c += uHighlights * highlightMask * 0.18;

                // Contrast stretch: remap the [low, high] window onto [0, 1].
                float low = max(uStretch.x, uLevels.x);
                float high = max(min(uStretch.y, uLevels.y), low + 0.004);
                c = clamp((c - low) / (high - low), 0.0, 1.0);

                // Unsharp mask on the centre pixel; tap size comes from the real frame size.
                if (uSharpen > 0.001) {
                    vec3 blur = (
                        rgbAt(vTexCoord + vec2(uTexelSize.x, 0.0)) +
                        rgbAt(vTexCoord - vec2(uTexelSize.x, 0.0)) +
                        rgbAt(vTexCoord + vec2(0.0, uTexelSize.y)) +
                        rgbAt(vTexCoord - vec2(0.0, uTexelSize.y))
                    ) * 0.25;
                    c = clamp(c + uSharpen * (c - blur), 0.0, 1.0);
                }

                // Contrast around mid grey and a neutral-point gamma curve.
                c = clamp((c - 0.5) * uContrast + 0.5, 0.0, 1.0);
                c = pow(max(c, vec3(0.0)), vec3(1.0) / (vec3(uGamma) * uGammaRgb));

                // Rotate hue in YIQ chroma space for a compact three-channel hue control.
                float y = dot(c, vec3(0.299, 0.587, 0.114));
                float i = dot(c, vec3(0.596, -0.274, -0.322));
                float q = dot(c, vec3(0.211, -0.523, 0.312));
                float hueCos = cos(uHue);
                float hueSin = sin(uHue);
                float rotatedI = i * hueCos - q * hueSin;
                float rotatedQ = i * hueSin + q * hueCos;
                c = vec3(
                    y + 0.956 * rotatedI + 0.621 * rotatedQ,
                    y - 0.272 * rotatedI - 0.647 * rotatedQ,
                    y - 1.106 * rotatedI + 1.703 * rotatedQ
                );

                // Vibrance boosts under-saturated colours more than already saturated ones.
                float luma = dot(c, vec3(0.299, 0.587, 0.114));
                float chroma = max(max(c.r, c.g), c.b) - min(min(c.r, c.g), c.b);
                float vibranceScale = 1.0 + uVibrance * (1.0 - clamp(chroma * 1.6, 0.0, 1.0));
                c = clamp(mix(vec3(luma), c, uSaturation * vibranceScale), 0.0, 1.0);

                gl_FragColor = vec4(c, 1.0);
            }
        """
    }
}
