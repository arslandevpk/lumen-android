package com.lumen.viz.ui

import android.opengl.GLES30.*
import com.lumen.viz.model.VizTheme

// Immutable palette snapshots shared with the active surface thread.
internal object RenderMix {
    @Volatile var current: VizTheme? = null
}

// GL context owned by the Milk renderer. Multiply destination light so black stays black.
internal class MilkGradient {
    private var program = 0
    private var low = 0
    private var high = 0
    private val previous = IntArray(9)
    private val keys = intArrayOf(GL_CURRENT_PROGRAM, GL_BLEND_SRC_RGB, GL_BLEND_DST_RGB,
        GL_BLEND_SRC_ALPHA, GL_BLEND_DST_ALPHA, GL_BLEND_EQUATION_RGB, GL_BLEND_EQUATION_ALPHA,
        GL_FRAMEBUFFER_BINDING, GL_VERTEX_ARRAY_BINDING)
    private val viewport = IntArray(4)
    private fun shader(kind: Int, source: String) = glCreateShader(kind).also {
        glShaderSource(it, source)
        glCompileShader(it)
    }
    private fun prepare() {
        val v = shader(GL_VERTEX_SHADER, """#version 300 es
            out highp float x;
            void main(){
                vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
                x=p.x;
                gl_Position=vec4(p*2.-1.,0.,1.);
            }""")
        val f = shader(GL_FRAGMENT_SHADER, """#version 300 es
            precision highp float;
            in highp float x;
            uniform vec3 lo, hi;
            out vec4 result;
            void main(){
                result=vec4(mix(lo,hi,smoothstep(0.,1.,x)),1.);
            }""")
        program=glCreateProgram()
        glAttachShader(program,v)
        glAttachShader(program,f)
        glLinkProgram(program)
        glDeleteShader(v)
        glDeleteShader(f)
        glGetProgramiv(program,GL_LINK_STATUS,previous,0)
        if (previous[0] == 0) {
            glDeleteProgram(program)
            program = -1
            android.util.Log.w("LumenMilkdrop","Palette shader link failed")
            return
        }
        low=glGetUniformLocation(program,"lo")
        high=glGetUniformLocation(program,"hi")
    }
    fun draw(width: Int, height: Int) {
        val palette = RenderMix.current ?: return
        if (program == 0) prepare()
        if (program <= 0) return
        keys.forEachIndexed { i, key -> glGetIntegerv(key,previous,i) }
        glGetIntegerv(GL_VIEWPORT,viewport,0)
        val blend=glIsEnabled(GL_BLEND)
        val depth=glIsEnabled(GL_DEPTH_TEST)
        val cull=glIsEnabled(GL_CULL_FACE)
        val scissor=glIsEnabled(GL_SCISSOR_TEST)
        glBindFramebuffer(GL_FRAMEBUFFER,0)
        glViewport(0,0,width,height)
        glDisable(GL_DEPTH_TEST)
        glDisable(GL_CULL_FACE)
        glDisable(GL_SCISSOR_TEST)
        glEnable(GL_BLEND)
        glBlendEquation(GL_FUNC_ADD)
        glBlendFuncSeparate(GL_DST_COLOR,GL_ZERO,GL_ZERO,GL_ONE)
        glUseProgram(program)
        glBindVertexArray(0)
        val a = palette.stops.first()
        val b = palette.stops.last()
        glUniform3f(low,a.red,a.green,a.blue)
        glUniform3f(high,b.red,b.green,b.blue)
        glDrawArrays(GL_TRIANGLES,0,3)
        glBindVertexArray(previous[8])
        glUseProgram(previous[0])
        glBlendFuncSeparate(previous[1],previous[2],previous[3],previous[4])
        glBlendEquationSeparate(previous[5],previous[6])
        if (!blend) glDisable(GL_BLEND)
        if (depth) glEnable(GL_DEPTH_TEST)
        if (cull) glEnable(GL_CULL_FACE)
        if (scissor) glEnable(GL_SCISSOR_TEST)
        glBindFramebuffer(GL_FRAMEBUFFER,previous[7])
        glViewport(viewport[0],viewport[1],viewport[2],viewport[3])
    }
}
