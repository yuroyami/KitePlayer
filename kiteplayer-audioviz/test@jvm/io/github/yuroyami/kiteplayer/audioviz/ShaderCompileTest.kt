package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.field.FieldShader
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderLibrary
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderPreset
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderProgram
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.TransitionBlend
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.WarpSpec
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every shader in the library has to compile, and the compiler's own words have to reach a person.
 *
 * A shader that fails to build does not crash anything. It quietly draws nothing, which looks
 * exactly like a drawing that was always going to be dark, so without this the mistake would be
 * found by a user rather than here.
 */
class ShaderCompileTest {

    init { useSkiaGraphics() }

    @Test
    fun theSharedHeaderCompiles() {
        // The header is not a program on its own, so it is given the smallest possible body.
        val program = ShaderProgram(ShaderLibrary.HEADER + "half4 main(float2 p) { return half4(band(0.5)); }")
        assertTrue(program.available, "the shared shader library does not compile:\n${program.error}")
    }

    @Test
    fun everyShaderDrawingCompiles() {
        val shaders = VizCatalog.create().filterIsInstance<ShaderPreset>()
        assertTrue(shaders.isNotEmpty(), "no shader drawings were found in the catalogue")

        val broken = shaders.filter { !it.runs }
        assertTrue(
            broken.isEmpty(),
            "these shaders did not compile:\n" +
                broken.joinToString("\n\n") { "${it.name}:\n${it.compileError}" },
        )
        println("${shaders.size} shader drawings compiled: ${shaders.joinToString { it.name }}")
    }

    @Test
    fun aWarpFieldThatReadsTheMusicCompiles() {
        val field = "float2 warpField(float2 uv) { return uv * (band(0.5) + scopeAt(0.5) + history(0.5, 0.5) + uKick + fbm(uv)); }"
        val runner = WarpSpec(field).runner
        assertTrue(runner.available, "a warp field that reads every strip does not compile:\n${runner.error}")
    }

    @Test
    fun theTransitionBlendCompiles() {
        val blend = TransitionBlend()
        assertTrue(blend.available, "the transition program does not compile:\n${blend.error}")
    }

    @Test
    fun everyUniformTheLibraryPublishesIsReadable() {
        // A shader that reads all of them, which proves the names in the header match the names the
        // preset base class sets. A typo either side is otherwise invisible.
        val readsEverything = """
half4 main(float2 position) {
    float sum = uMusicTime + uBass + uMid + uTreble + uEnergy + uExposure + uKick + uHat
        + uBpm + uBeatPhase + uBeatUsable + uBeatIn + uCyclePhase + uSlowCyclePhase + uKeyHue + uSeed
        + uResolution.x + band(0.5) + scopeAt(0.5) + palette(0.5).r
        + history(0.5, 0.5)
        + impulseA(0).x + impulseB(0).y + uImpulseCount;
    return half4(half3(sum), 1.0);
}
"""
        val program = ShaderProgram(ShaderLibrary.HEADER + readsEverything)
        assertTrue(program.available, "the full uniform block does not compile:\n${program.error}")
    }

    @Test
    fun theFieldHelpersCompile() {
        val reads = """
half4 main(float2 position) {
    float2 f = fieldAt(position);
    float2 slope = fieldSlope(position);
    float sum = f.x + f.y + isoLine(f.x, 0.5, 1.0, slope) + bands(f.x, 6.0) + lit(slope) + fieldCell(position).x;
    return half4(half3(sum), 1.0);
}
"""
        val program = ShaderProgram(ShaderLibrary.HEADER + FieldShader.SOURCE + reads)
        assertTrue(program.available, "the field helpers do not compile:\n${program.error}")
    }

    @Test
    fun theFieldsExtraChannelCompiles() {
        val reads = """
half4 main(float2 position) {
    float sum = fieldExtra(position) + fieldExtraSlope(position).x;
    return half4(half3(sum), 1.0);
}
"""
        val program = ShaderProgram(ShaderLibrary.HEADER + FieldShader.SOURCE + reads)
        assertTrue(program.available, "the extra channel helpers do not compile:\n${program.error}")
    }
}
