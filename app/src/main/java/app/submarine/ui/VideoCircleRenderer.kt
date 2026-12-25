package app.submarine.ui

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20 as GL
import android.opengl.Matrix
import android.os.Handler
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

// The UV matrix samples the input before reflecting the selfie preview.
internal fun videoCircleTextureRotation(sensorRotation:Int,displayRotation:Int,bufferRotated:Boolean):Int =
    Math.floorMod((if(bufferRotated) 0 else sensorRotation)-displayRotation,360)

/** Render the camera into a square preview and MP4, with per-camera rotation. */
internal class VideoCircleRenderer(preview: SurfaceTexture, output: Surface, private val side: Int) : AutoCloseable {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var context=EGL14.EGL_NO_CONTEXT
    private var previewWindow=EGL14.EGL_NO_SURFACE
    private var recordWindow=EGL14.EGL_NO_SURFACE
    private var frameTexture: SurfaceTexture? = null
    private var frameInput: Surface? = null
    private var program=0
    private var name=0
    private val textureMatrix = FloatArray(16)
    private val cameraMatrix = FloatArray(16)
    private val vertices = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f,-1f, 0f,0f, 1f,-1f, 1f,0f, -1f,1f, 0f,1f, 1f,1f, 1f,1f))
        position(0)
    }
    private var startTimestamp = 0L
    private var latestTimestamp = 0L
    private var cameraEpoch = 0L
    private var firstCameraFrame = 0L
    var saving = false
    var lensZoom = 1f
    var error: ((Throwable) -> Unit)? = null

    init {
        try {
            check(EGL14.eglInitialize(display,IntArray(2),0,IntArray(2),0)) { "Не удалось открыть EGL" }
            val configs=arrayOfNulls<EGLConfig>(1)
            val count=IntArray(1)
            check(EGL14.eglChooseConfig(display,intArrayOf(EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,
                EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE,EGL14.EGL_WINDOW_BIT,0x3142,1,EGL14.EGL_NONE),0,configs,0,1,count,0) && count[0]>0)
            val config=requireNotNull(configs[0])
            context=EGL14.eglCreateContext(display,config,EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE),0)
            check(context!=EGL14.EGL_NO_CONTEXT)
            val attributes=intArrayOf(EGL14.EGL_NONE)
            previewWindow=EGL14.eglCreateWindowSurface(display,config,preview,attributes,0)
            recordWindow=EGL14.eglCreateWindowSurface(display,config,output,attributes,0)
            check(previewWindow!=EGL14.EGL_NO_SURFACE && recordWindow!=EGL14.EGL_NO_SURFACE)
            current(previewWindow)
            program=GL.glCreateProgram()
            GL.glAttachShader(program,compile(GL.GL_VERTEX_SHADER,"""
                attribute vec2 position;
                attribute vec2 uv;
                uniform mat4 cameraMatrix;
                uniform mat4 textureMatrix;
                varying vec2 sampleUV;
                void main() {
                    gl_Position = vec4(position, 0.0, 1.0);
                    sampleUV = (textureMatrix * cameraMatrix * vec4(uv, 0.0, 1.0)).xy;
                }
            """.trimIndent()))
            GL.glAttachShader(program,compile(GL.GL_FRAGMENT_SHADER,"""
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                uniform samplerExternalOES image;
                varying vec2 sampleUV;
                void main() { gl_FragColor = texture2D(image, sampleUV); }
            """.trimIndent()))
            GL.glLinkProgram(program)
            check(IntArray(1).also { GL.glGetProgramiv(program,GL.GL_LINK_STATUS,it,0) }[0]==GL.GL_TRUE)
        } catch(e:Exception) { close(); throw e }
    }

    fun cameraSurface(width: Int,height: Int,sensorRotation: Int,displayRotation: Int,front: Boolean,handler: Handler): Surface {
        current(previewWindow)
        frameInput?.release()
        frameTexture?.release()
        if(name!=0) GL.glDeleteTextures(1,intArrayOf(name),0)
        name=IntArray(1).also { GL.glGenTextures(1,it,0) }[0]
        GL.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,name)
        GL.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GL.GL_TEXTURE_MIN_FILTER,GL.GL_LINEAR)
        GL.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GL.GL_TEXTURE_MAG_FILTER,GL.GL_LINEAR)
        GL.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GL.GL_TEXTURE_WRAP_S,GL.GL_CLAMP_TO_EDGE)
        GL.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GL.GL_TEXTURE_WRAP_T,GL.GL_CLAMP_TO_EDGE)
        firstCameraFrame=0L
        val texture=SurfaceTexture(name)
        frameTexture=texture
        texture.setDefaultBufferSize(width,height)
        texture.setOnFrameAvailableListener({ frame ->
            if(frame===frameTexture) try { render(frame,width,height,sensorRotation,displayRotation,front) } catch(e:Exception) { error?.invoke(e) }
        },handler)
        return Surface(texture).also { frameInput=it }
    }

    private fun render(frame: SurfaceTexture,bufferWidth:Int,bufferHeight:Int,sensor:Int,rotation:Int,front:Boolean) {
        current(previewWindow)
        frame.updateTexImage()
        frame.getTransformMatrix(textureMatrix)
        // A camera SurfaceTexture may already carry its sensor rotation in the buffer transform.
        val axesSwapped=kotlin.math.abs(textureMatrix[1])+kotlin.math.abs(textureMatrix[4])>
            kotlin.math.abs(textureMatrix[0])+kotlin.math.abs(textureMatrix[5])
        val nativeRotation=axesSwapped || textureMatrix[0]<0f && textureMatrix[5]>0f
        val sourceWidth=if(axesSwapped) bufferHeight else bufferWidth
        val sourceHeight=if(axesSwapped) bufferWidth else bufferHeight
        val angle=videoCircleTextureRotation(sensor,rotation,nativeRotation)
        Matrix.setIdentityM(cameraMatrix,0)
        Matrix.translateM(cameraMatrix,0,.5f,.5f,0f)
        Matrix.scaleM(cameraMatrix,0,minOf(1f,sourceHeight.toFloat()/sourceWidth),minOf(1f,sourceWidth.toFloat()/sourceHeight),1f)
        // The physical camera stream stays fixed. Crop the same texture for preview and MP4.
        val sampleScale=1f/lensZoom
        Matrix.scaleM(cameraMatrix,0,sampleScale,sampleScale,1f)
        Matrix.rotateM(cameraMatrix,0,angle.toFloat(),0f,0f,1f)
        val alreadyMirrored=textureMatrix[0]*textureMatrix[5]-textureMatrix[4]*textureMatrix[1]>0f
        if(front != alreadyMirrored) Matrix.scaleM(cameraMatrix,0,-1f,1f,1f)
        Matrix.translateM(cameraMatrix,0,-.5f,-.5f,0f)
        val width=query(previewWindow,EGL14.EGL_WIDTH)
        val height=query(previewWindow,EGL14.EGL_HEIGHT)
        draw(width,height)
        check(EGL14.eglSwapBuffers(display,previewWindow))
        if(!saving) return
        val time=frame.timestamp
        if(startTimestamp==0L) startTimestamp=System.nanoTime()
        if(firstCameraFrame==0L) {
            firstCameraFrame=time
            cameraEpoch=maxOf(latestTimestamp+1,System.nanoTime()-startTimestamp)
        }
        latestTimestamp=maxOf(latestTimestamp+1,cameraEpoch+time-firstCameraFrame)
        current(recordWindow)
        if(front) {
            // Mirror the selfie preview across its vertical axis, preserving natural text in the recording.
            Matrix.translateM(cameraMatrix,0,1f,0f,0f)
            Matrix.scaleM(cameraMatrix,0,-1f,1f,1f)
        }
        draw(side,side)
        EGLExt.eglPresentationTimeANDROID(display,recordWindow,startTimestamp+latestTimestamp)
        check(EGL14.eglSwapBuffers(display,recordWindow))
    }

    private fun draw(width:Int,height:Int) {
        GL.glViewport(0,0,width,height)
        GL.glUseProgram(program)
        GL.glActiveTexture(GL.GL_TEXTURE0)
        GL.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,name)
        GL.glUniform1i(GL.glGetUniformLocation(program,"image"),0)
        GL.glUniformMatrix4fv(GL.glGetUniformLocation(program,"cameraMatrix"),1,false,cameraMatrix,0)
        GL.glUniformMatrix4fv(GL.glGetUniformLocation(program,"textureMatrix"),1,false,textureMatrix,0)
        val position=GL.glGetAttribLocation(program,"position")
        val uv=GL.glGetAttribLocation(program,"uv")
        vertices.position(0)
        GL.glVertexAttribPointer(position,2,GL.GL_FLOAT,false,16,vertices)
        vertices.position(2)
        GL.glVertexAttribPointer(uv,2,GL.GL_FLOAT,false,16,vertices)
        GL.glEnableVertexAttribArray(position)
        GL.glEnableVertexAttribArray(uv)
        GL.glDrawArrays(GL.GL_TRIANGLE_STRIP,0,4)
    }

    private fun current(surface:EGLSurface) {
        check(EGL14.eglMakeCurrent(display,surface,surface,context)) { "Графическая поверхность недоступна" }
    }

    private fun query(surface:EGLSurface,attribute:Int):Int =
        IntArray(1).also { EGL14.eglQuerySurface(display,surface,attribute,it,0) }[0].coerceAtLeast(1)

    private fun compile(type:Int,source:String):Int = GL.glCreateShader(type).also {
        GL.glShaderSource(it,source)
        GL.glCompileShader(it)
        check(IntArray(1).also { flags -> GL.glGetShaderiv(it,GL.GL_COMPILE_STATUS,flags,0) }[0]==GL.GL_TRUE) {
            GL.glGetShaderInfoLog(it)
        }
    }

    override fun close() {
        frameInput?.release()
        frameTexture?.release()
        frameTexture=null
        EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)
        if(recordWindow!=EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display,recordWindow)
        if(previewWindow!=EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display,previewWindow)
        if(context!=EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display,context)
        EGL14.eglTerminate(display)
    }
}
