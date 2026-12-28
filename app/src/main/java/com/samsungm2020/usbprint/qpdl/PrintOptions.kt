package com.samsungm2020.usbprint.qpdl

enum class DitherMode(val displayName: String) {
    FLOYD_STEINBERG("Floyd-Steinberg (Photos & Text)"),
    THRESHOLD("Sharp Threshold (Crisp Text)")
}

enum class FitMode(val displayName: String) {
    FIT_TO_MARGINS("Fit to Printable Area"),
    ACTUAL_SIZE("Actual Size (100%)")
}

data class PrintOptions(
    val paperSize: PaperSize = PaperSize.LETTER,
    val copies: Int = 1,
    val ditherMode: DitherMode = DitherMode.FLOYD_STEINBERG,
    val fitMode: FitMode = FitMode.FIT_TO_MARGINS,
    val autoRotateLandscape: Boolean = true,
    val econoMode: Boolean = false,
    val density: Int = 3, // 1..5
    val jobName: String = "Android PDF",
)
