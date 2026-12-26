package com.tzuta.firetvmirror.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class H264Test {
    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    fun splitsFourByteStartCodes() {
        val buf = hex("00000001" + "6764001f" + "00000001" + "68ebe3cb")
        val nals = H264.splitAnnexB(buf)
        assertEquals(2, nals.size)
        assertEquals(7, H264.nalType(nals[0]))
        assertEquals(8, H264.nalType(nals[1]))
        assertArrayEquals(hex("6764001f"), nals[0])
        assertArrayEquals(hex("68ebe3cb"), nals[1])
    }

    @Test
    fun splitsThreeByteStartCodes() {
        val buf = hex("000001" + "6764001f" + "000001" + "68ebe3cb" + "000001" + "65888401")
        val nals = H264.splitAnnexB(buf)
        assertEquals(listOf(7, 8, 5), nals.map { H264.nalType(it) })
        assertArrayEquals(hex("65888401"), nals[2])
    }

    @Test
    fun splitsMixedStartCodesAndDropsTrailingZeros() {
        val buf = hex("00000001" + "6764001f" + "00" + "000001" + "68ebe3cb" + "0000")
        val nals = H264.splitAnnexB(buf)
        assertEquals(2, nals.size)
        assertArrayEquals(hex("6764001f"), nals[0])
        assertArrayEquals(hex("68ebe3cb"), nals[1])
    }

    @Test
    fun splitHandlesNoStartCodeAndEmpty() {
        assertEquals(0, H264.splitAnnexB(ByteArray(0)).size)
        assertEquals(0, H264.splitAnnexB(hex("11223344")).size)
    }

    // Fixtures: x264 (libx264 via ffmpeg) SPS NALs; expected sizes confirmed with ffprobe on the same stream.
    @Test fun spsDimensions1080p() = assertEquals(1920 to 1080, H264.spsDimensions(hex("67640028acd940780227e5c044000003000400000300f03c60c658")))
    @Test fun spsDimensionsPortrait500x1080() = assertEquals(500 to 1080, H264.spsDimensions(hex("6764001facd94080089e7970110000030001000003003c0f183196")))
    @Test fun spsDimensionsLandscape1920x888() = assertEquals(1920 to 888, H264.spsDimensions(hex("67640028acd94078071f970110000003001000000303c0f183196")))
    @Test fun spsDimensions720p() = assertEquals(1280 to 720, H264.spsDimensions(hex("6764001facd9405005bb0110000003001000000303c0f183196")))
    @Test fun spsDimensionsOddSize1366x768() = assertEquals(1366 to 768, H264.spsDimensions(hex("67640020acd94056061e6f0110000003001000000303c0f1831960")))
    @Test fun spsDimensionsBaselineNoChromaFields() = assertEquals(640 to 360, H264.spsDimensions(hex("6742c01ed900a02ff970110000030001000003003c0f162e48")))
    @Test fun spsDimensionsHigh444() = assertEquals(1280 to 720, H264.spsDimensions(hex("67f4001f919b280a00b76022000003000200000300781e30632c")))
    @Test fun spsDimensionsInterlacedFrameMbsOnlyZero() = assertEquals(1920 to 1080, H264.spsDimensions(hex("67640028acd94078044fde0220000003002000000783e2c5b2c0")))

    // The real iPhone SPS from the spike (docs/spike-result.md): High profile, level 3.2; ffprobe reports 500x1080.
    @Test fun spsDimensionsRealDevicePortrait() = assertEquals(500 to 1080, H264.spsDimensions(hex("27640020ac1314502002279e59b808680810")))

    @Test
    fun spsDimensionsToleratesStartCodePrefix() =
        assertEquals(500 to 1080, H264.spsDimensions(hex("00000001" + "27640020ac1314502002279e59b808680810")))

    @Test(expected = IllegalArgumentException::class)
    fun spsDimensionsRejectsTruncated() { H264.spsDimensions(hex("6764001f")) }

    @Test(expected = IllegalArgumentException::class)
    fun spsDimensionsRejectsNonSps() { H264.spsDimensions(hex("68ebe3cb22c0")) }

    @Test
    fun pictureSizeUsesCropRectElseSize() {
        assertEquals(1920 to 1080, H264.pictureSize(0, 1919, 0, 1079, 1920, 1088))
        assertEquals(1920 to 1080, H264.pictureSize(null, null, null, null, 1920, 1080))
        assertEquals(1280 to 720, H264.pictureSize(0, 1279, null, 719, 1280, 720)) // partial crop ignored
        assertEquals(null, H264.pictureSize(null, null, null, null, null, null))
        assertEquals(null, H264.pictureSize(null, null, null, null, 0, 720))
    }

    @Test
    fun scanReportsOffsetsWithoutCopying() {
        val buf = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x65, 9)
        val refs = H264.scan(buf)
        assertEquals(listOf(7, 5), refs.map { it.type })
        assertEquals(listOf(4 to 7, 10 to 12), refs.map { it.start to it.end })
    }
}
