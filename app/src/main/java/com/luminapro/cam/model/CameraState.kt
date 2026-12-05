package com.luminapro.cam.model

enum class GridMode { OFF, RULE_OF_THIRDS, GOLDEN_RATIO }
enum class AspectMode(val label: String, val ratio: Float) {
    RATIO_4_3("4:3", 4f / 3f),
    RATIO_16_9("16:9", 16f / 9f),
    RATIO_1_1("1:1", 1f)
}
enum class BracketingMode(val label: String) {
    OFF("BKT: OFF"),
    EXPOSURE("BKT: HDR±2"),
    FOCUS("BKT: FOCUS")
}
enum class PeakingColor(val r: Float, val g: Float, val b: Float) {
    GREEN(0.18f, 0.85f, 0.35f),
    RED(1.0f, 0.25f, 0.22f),
    YELLOW(1.0f, 0.84f, 0.04f)
}

data class HslBand(
    var hue: Float = 0f,        // -1.0 .. 1.0
    var saturation: Float = 0f, // -1.0 .. 1.0
    var luminance: Float = 0f   // -1.0 .. 1.0
) {
    fun copyBand() = HslBand(hue, saturation, luminance)
}

/**
 * All-in-one Master Preset storing Hardware + Snapseed Ambiance + 8-Color HSL + Apple Tone Curve
 */
data class MasterPreset(
    val id: String,
    val name: String,
    val isBuiltIn: Boolean = false,
    // Hardware Camera Settings (null = Auto)
    var iso: Int? = null,
    var shutterNs: Long? = null,
    var evSteps: Int = 0,
    var wbKelvin: Int = 5500,
    var wbManual: Boolean = false,
    var focusDistance: Float? = null,
    // Apple Color Science / Tone Curve
    var warmth: Float = 0.08f,
    var tint: Float = 0.02f,
    var contrast: Float = 0.14f,
    var highlightRoll: Float = 0.25f,
    var shadowLift: Float = 0.12f,
    var monoMode: Boolean = false,
    // Snapseed Ambiance (-1.0 .. 1.0)
    var ambiance: Float = 0f,
    // 8-Color HSL: 0=Red, 1=Orange, 2=Yellow, 3=Green, 4=Aqua, 5=Blue, 6=Purple, 7=Magenta
    var hslBands: MutableList<HslBand> = MutableList(8) { HslBand() },
    // Split Toning
    var splitHiHue: Float = 0.10f,
    var splitHiSat: Float = 0f,
    var splitShHue: Float = 0.58f,
    var splitShSat: Float = 0f,
    // Film Grain & Vignette
    var grain: Float = 0f,
    var vignette: Float = 0f,
    // Optional .cube LUT URI
    var lutUri: String? = null,
    var lutIntensity: Float = 0.85f
) {
    fun deepCopy(newId: String = id, newName: String = name, builtIn: Boolean = isBuiltIn): MasterPreset {
        return MasterPreset(
            id = newId,
            name = newName,
            isBuiltIn = builtIn,
            iso = iso,
            shutterNs = shutterNs,
            evSteps = evSteps,
            wbKelvin = wbKelvin,
            wbManual = wbManual,
            focusDistance = focusDistance,
            warmth = warmth,
            tint = tint,
            contrast = contrast,
            highlightRoll = highlightRoll,
            shadowLift = shadowLift,
            monoMode = monoMode,
            ambiance = ambiance,
            hslBands = hslBands.map { it.copyBand() }.toMutableList(),
            splitHiHue = splitHiHue,
            splitHiSat = splitHiSat,
            splitShHue = splitShHue,
            splitShSat = splitShSat,
            grain = grain,
            vignette = vignette,
            lutUri = lutUri,
            lutIntensity = lutIntensity
        )
    }
}

data class AppSettings(
    var gridMode: GridMode = GridMode.RULE_OF_THIRDS,
    var horizonLevel: Boolean = true,
    var shutterSound: Boolean = true,
    var mirrorFrontCamera: Boolean = true,
    var peakingColor: PeakingColor = PeakingColor.GREEN,
    var sensorWarmthOffset: Float = 0f, // -0.5 .. 0.5
    var sensorTintOffset: Float = 0f    // -0.5 .. 0.5
)
