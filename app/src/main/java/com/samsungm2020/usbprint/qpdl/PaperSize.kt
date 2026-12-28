package com.samsungm2020.usbprint.qpdl

import kotlin.math.ceil

/**
 * Paper sizes supported by the Samsung Xpress M2020 Series.
 *
 * Band widths match SpliX's `_get2020BandWidthInB` table from Samsung ULD,
 * which the M2020 firmware requires verbatim.
 */
enum class PaperSize(
    val displayName: String,
    val paperType: Int,
    val widthPt: Double,
    val heightPt: Double,
    val bandWidthBytes600: Int,
) {
    LETTER("US Letter (8.5 × 11 in)", 0, 612.0, 792.0, 640),
    A4("A4 (210 × 297 mm)", 2, 595.0, 842.0, 608),
    LEGAL("US Legal (8.5 × 14 in)", 1, 612.0, 1008.0, 640),
    EXECUTIVE("Executive (7.25 × 10.5 in)", 3, 522.0, 756.0, 544),
    B5("B5 JIS (182 × 257 mm)", 11, 516.0, 729.0, 544),
    A5("A5 (148 × 210 mm)", 16, 420.0, 595.0, 416);

    companion object {
        const val DPI = 600
        const val BAND_HEIGHT = 128
        const val HW_MARGIN_PT = 12.5
    }

    /** Printable area width in 300-DPI units for the QPDL page header. */
    val headerWidth300: Int
        get() = ceil(300.0 * (widthPt / 72.0)).toInt()

    /** Printable area height in 300-DPI units for the QPDL page header. */
    val headerHeight300: Int
        get() = ceil(300.0 * (heightPt / 72.0)).toInt()

    /** Full physical page width in 600-DPI pixels (rounded up to multiple of 8). */
    val pageWidthPx: Int
        get() = (ceil(DPI * (widthPt / 72.0)).toInt() + 7) and 7.inv()

    /** Full physical page height in 600-DPI pixels. */
    val pageHeightPx: Int
        get() = ceil(DPI * (heightPt / 72.0)).toInt()

    /** Left/right hardware margin in 600-DPI pixels (rounded up to multiple of 8, matching SpliX). */
    val hardMarginXPx: Int
        get() = (ceil(DPI * (HW_MARGIN_PT / 72.0)).toInt() + 7) and 7.inv()

    /** Top/bottom hardware margin in 600-DPI pixels. */
    val hardMarginYPx: Int
        get() = ceil(DPI * (HW_MARGIN_PT / 72.0)).toInt()

    /** Band width in pixels required by M2020 firmware at 600 DPI. */
    val bandWidthPx: Int
        get() = bandWidthBytes600 * 8

    /** Printable height sent in bands (physical height minus top hardware margin). */
    val printableHeightPx: Int
        get() = pageHeightPx - hardMarginYPx

    /** Safe printable width between left and right hardware margins. */
    val safePrintableWidthPx: Int
        get() = pageWidthPx - (2 * hardMarginXPx)

    /** Safe printable height between top and bottom hardware margins. */
    val safePrintableHeightPx: Int
        get() = pageHeightPx - (2 * hardMarginYPx)
}
