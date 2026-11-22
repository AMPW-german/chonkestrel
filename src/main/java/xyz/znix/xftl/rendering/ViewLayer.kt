package xyz.znix.xftl.rendering

import org.lwjgl.opengl.GL30.*
import kotlin.math.ceil

/**
 * Something drawn in its own, smaller, coordinate space, then scaled up to
 * fill the screen: in game, the ships (see InGameState.viewScale), so on a
 * screen bigger than 1920x1080 they stay as big, and where they are, as on
 * one that size, while the interface is drawn at the screen's resolution.
 *
 * It's drawn into a texture a game pixel to a texture pixel, exactly as it
 * would be on a smaller screen, then drawn to the screen with sharp
 * bilinear filtering: each of its pixels is a square of screen pixels, all
 * the same size, only blending them where two meet, so the pixel art stays
 * sharp at any scale (with plain nearest filtering, at 4/3, some would be
 * one screen pixel wide and others two).
 */
class ViewLayer : AutoCloseable {
    private var framebuffer = 0
    private var colourTexture = 0
    private var stencilBuffer = 0
    private var textureWidth = 0
    private var textureHeight = 0

    private var vao = 0
    private var vbo = 0

    private val savedViewport = IntArray(4)
    private var savedScreenWidth = 0
    private var savedScreenHeight = 0

    /**
     * Draw [draw] in a [width] by [height] space (in game pixels, not
     * necessarily whole), filling the screen (the viewport), over whatever's
     * drawn there already.
     */
    fun draw(width: Float, height: Float, draw: () -> Unit) {
        begin(ceil(width).toInt(), ceil(height).toInt())
        try {
            draw()
        } finally {
            end()
        }
        composite(width, height)
    }

    private fun begin(width: Int, height: Int) {
        resize(width, height)

        glGetIntegerv(GL_VIEWPORT, savedViewport)
        savedScreenWidth = ShaderProgramme.SHADER_SCREEN_SIZE.x
        savedScreenHeight = ShaderProgramme.SHADER_SCREEN_SIZE.y

        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer)
        glViewport(0, 0, width, height)
        ShaderProgramme.SHADER_SCREEN_SIZE.set(width, height)
        glClearColor(0f, 0f, 0f, 0f)
        glClear(GL_COLOR_BUFFER_BIT or GL_STENCIL_BUFFER_BIT)

        // Its colours are kept multiplied by their alpha, so where something
        // half-transparent is drawn over nothing, it's drawn over the screen
        // the same as it would've been directly (see composite)
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
    }

    private fun end() {
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glViewport(savedViewport[0], savedViewport[1], savedViewport[2], savedViewport[3])
        ShaderProgramme.SHADER_SCREEN_SIZE.set(savedScreenWidth, savedScreenHeight)
    }

    private fun composite(width: Float, height: Float) {
        if (vao == 0) {
            vao = glGenVertexArrays()
            vbo = glGenBuffers()
        }

        // The whole screen (the viewport), from the top left of the texture,
        // which is at the top of it, as OpenGL's textures go upwards
        val u = width / textureWidth
        val v = 1f - height / textureHeight
        val verts = floatArrayOf(
            -1f, 1f, 0f, 1f,
            1f, 1f, u, 1f,
            1f, -1f, u, v,
            -1f, 1f, 0f, 1f,
            1f, -1f, u, v,
            -1f, -1f, 0f, v,
        )

        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        glBindVertexArray(vao)
        glBindBuffer(GL_ARRAY_BUFFER, vbo)
        glBufferData(GL_ARRAY_BUFFER, verts, GL_STREAM_DRAW)
        glEnableVertexAttribArray(posAttrib)
        glEnableVertexAttribArray(uvAttrib)
        glVertexAttribPointer(posAttrib, 2, GL_FLOAT, false, 16, 0)
        glVertexAttribPointer(uvAttrib, 2, GL_FLOAT, false, 16, 8)

        glUseProgram(shader.handle)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, colourTexture)
        glDrawArrays(GL_TRIANGLES, 0, 6)
        RenderStats.drawCalls++

        glUseProgram(0)
        glBindTexture(GL_TEXTURE_2D, 0)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glBindVertexArray(0)
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
    }

    private fun resize(width: Int, height: Int) {
        if (framebuffer != 0 && width == textureWidth && height == textureHeight)
            return
        close()
        textureWidth = width
        textureHeight = height

        colourTexture = glGenTextures()
        glBindTexture(GL_TEXTURE_2D, colourTexture)
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, 0L)
        // Linear, for the sharp bilinear filtering (see view_layer_frag.glsl)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        glBindTexture(GL_TEXTURE_2D, 0)

        // The enemy ships' windows are drawn with a stencil (see Utils.drawStenciled)
        stencilBuffer = glGenRenderbuffers()
        glBindRenderbuffer(GL_RENDERBUFFER, stencilBuffer)
        glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH24_STENCIL8, width, height)
        glBindRenderbuffer(GL_RENDERBUFFER, 0)

        framebuffer = glGenFramebuffers()
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, colourTexture, 0)
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_RENDERBUFFER, stencilBuffer)
        val status = glCheckFramebufferStatus(GL_FRAMEBUFFER)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        check(status == GL_FRAMEBUFFER_COMPLETE) { "Couldn't make the view layer's framebuffer: $status" }
    }

    override fun close() {
        if (framebuffer != 0) glDeleteFramebuffers(framebuffer)
        if (colourTexture != 0) glDeleteTextures(colourTexture)
        if (stencilBuffer != 0) glDeleteRenderbuffers(stencilBuffer)
        framebuffer = 0
        colourTexture = 0
        stencilBuffer = 0
    }

    companion object {
        private val shader by lazy {
            ShaderProgramme("shaders/view_layer_vert.glsl", "shaders/view_layer_frag.glsl")
        }
        private val posAttrib: Int by lazy { shader.getAttributeLocation("pos") }
        private val uvAttrib: Int by lazy { shader.getAttributeLocation("uv") }
    }
}
