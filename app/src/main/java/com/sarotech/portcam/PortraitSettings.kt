package com.sarotech.portcam

enum class BokehStyle(val label: String, val modeId: Int) {
    BIOTAR_SWIRL("ZEISS Biotar", 0),
    SONNAR_CREAMY("Sonnar Creamy", 1),
    HEXAGON_CLASSIC("Hexagon", 2)
}

enum class ProcessingQuality(val label: String, val inputSize: Int) {
    FAST("Fast (384px)", 384),
    BALANCED("DA3 + BiRefNet (512px)", 512),
    HIGH_DETAIL("High Detail (640px)", 640)
}

data class PortraitSettings(
    val apertureFStop: Float = 1.4f,
    val bokehStyle: BokehStyle = BokehStyle.SONNAR_CREAMY,
    val highlightBoost: Float = 0.65f,
    val edgeFeathering: Float = 0.35f,
    val skinToneWarmth: Float = 0.25f,
    val zoomLevel: Float = 1.0f,
    val quality: ProcessingQuality = ProcessingQuality.BALANCED,
    val saveOriginalPhoto: Boolean = false
)
