package com.aipro.camera.video

import java.io.File

/** Parsed 3D .cube LUT. Values are stored with red varying fastest, then green, then blue. */
data class CubeLut(
    val size: Int,
    val values: FloatArray,
    val domainMin: FloatArray,
    val domainMax: FloatArray,
)

object CubeLutParser {

    /** Parses common IRIDAS/Adobe .cube 3D LUT files; 1D LUTs and malformed files are rejected. */
    fun parse(file: File): CubeLut {
        require(file.isFile) { "LUT 파일이 없습니다" }
        require(file.length() in 1L..(16L * 1024L * 1024L)) { "LUT 파일 크기가 너무 크거나 비어 있습니다" }

        var size = 0
        val domainMin = floatArrayOf(0f, 0f, 0f)
        val domainMax = floatArrayOf(1f, 1f, 1f)
        val values = ArrayList<Float>(33 * 33 * 33 * 3)

        file.forEachLine(Charsets.UTF_8) { raw ->
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) return@forEachLine
            when {
                line.startsWith("TITLE", ignoreCase = true) -> Unit
                line.startsWith("LUT_1D_SIZE", ignoreCase = true) ->
                    error("1D LUT는 지원하지 않습니다. 3D LUT .cube 파일을 선택해 주세요.")
                line.startsWith("LUT_3D_SIZE", ignoreCase = true) -> {
                    size = line.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull()
                        ?: error("LUT_3D_SIZE 값이 잘못됐습니다")
                    require(size in 2..65) { "3D LUT 크기는 2~65만 지원합니다" }
                }
                line.startsWith("DOMAIN_MIN", ignoreCase = true) -> {
                    val parts = line.split(Regex("\\s+"))
                    require(parts.size == 4) { "DOMAIN_MIN 값이 잘못됐습니다" }
                    parseTriple(parts.drop(1).joinToString(" ")).copyInto(domainMin)
                }
                line.startsWith("DOMAIN_MAX", ignoreCase = true) -> {
                    val parts = line.split(Regex("\\s+"))
                    require(parts.size == 4) { "DOMAIN_MAX 값이 잘못됐습니다" }
                    parseTriple(parts.drop(1).joinToString(" ")).copyInto(domainMax)
                }
                line.startsWith("LUT_3D_INPUT_RANGE", ignoreCase = true) -> {
                    val parts = line.split(Regex("\\s+"))
                    // Standard .cube syntax is: LUT_3D_INPUT_RANGE min max.
                    // Accept the 7-token per-channel extension as well.
                    when (parts.size) {
                        3 -> {
                            val min = parts[1].toFloatOrNull()?.takeIf { it.isFinite() }
                                ?: error("LUT_3D_INPUT_RANGE 최소값이 잘못됐습니다")
                            val max = parts[2].toFloatOrNull()?.takeIf { it.isFinite() }
                                ?: error("LUT_3D_INPUT_RANGE 최대값이 잘못됐습니다")
                            require(max > min) { "LUT_3D_INPUT_RANGE 범위가 잘못됐습니다" }
                            for (channel in 0..2) {
                                domainMin[channel] = min
                                domainMax[channel] = max
                            }
                        }
                        7 -> {
                            for (channel in 0..2) {
                                domainMin[channel] = parts[channel + 1].toFloat()
                                domainMax[channel] = parts[channel + 4].toFloat()
                            }
                        }
                        else -> error("LUT_3D_INPUT_RANGE 값이 잘못됐습니다")
                    }
                }
                line.startsWith("LUT_1D_INPUT_RANGE", ignoreCase = true) -> Unit
                else -> {
                    val triple = parseTriple(line)
                    values.add(triple[0])
                    values.add(triple[1])
                    values.add(triple[2])
                }
            }
        }

        require(size >= 2) { "LUT_3D_SIZE 선언이 없습니다" }
        require(domainMin.indices.all { domainMax[it] > domainMin[it] }) { "LUT 도메인 범위가 잘못됐습니다" }
        require(values.size == size * size * size * 3) {
            "LUT 데이터 개수가 맞지 않습니다: expected=${size * size * size * 3}, actual=${values.size}"
        }
        require(values.all { it.isFinite() }) { "LUT에 유효하지 않은 숫자가 있습니다" }
        return CubeLut(size, values.toFloatArray(), domainMin, domainMax)
    }

    private fun parseTriple(line: String): FloatArray {
        val parts = line.trim().split(Regex("\\s+"))
        require(parts.size == 3) { "RGB 값 3개가 필요한 LUT 행이 잘못됐습니다: $line" }
        return FloatArray(3) { index ->
            parts[index].toFloatOrNull()?.takeIf { it.isFinite() }
                ?: error("LUT RGB 값이 숫자가 아닙니다")
        }
    }
}
