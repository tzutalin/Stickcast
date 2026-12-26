package com.tzuta.firetvmirror.media

/** Minimal H.264 Annex-B helpers: NAL splitting and SPS picture-size parsing. Pure JVM, no Android deps. */
object H264 {
    const val NAL_SLICE = 1
    const val NAL_IDR = 5
    const val NAL_SPS = 7
    const val NAL_PPS = 8

    /** One NAL located inside a buffer: [start] is the header byte, [end] exclusive; no copy is made. */
    class NalRef(val start: Int, val end: Int, val type: Int)

    /**
     * Locates the NAL units of an Annex-B buffer without copying any payload. Handles 3- and 4-byte start
     * codes; trailing zero bytes before the next start code are excluded. Bytes before the first start code
     * are ignored.
     */
    fun scan(buf: ByteArray): List<NalRef> {
        val starts = ArrayList<Int>() // index of first byte after each start code
        var i = 0
        while (i + 2 < buf.size) {
            if (buf[i].toInt() == 0 && buf[i + 1].toInt() == 0 && buf[i + 2].toInt() == 1) {
                starts.add(i + 3)
                i += 3
            } else {
                i++
            }
        }
        val out = ArrayList<NalRef>(starts.size)
        for ((n, s) in starts.withIndex()) {
            var end = if (n + 1 < starts.size) starts[n + 1] - 3 else buf.size
            while (end > s && buf[end - 1].toInt() == 0) end-- // 4-byte start code's leading zero / trailing_zero_8bits
            if (end > s) out.add(NalRef(s, end, buf[s].toInt() and 0x1F))
        }
        return out
    }

    /** Splits an Annex-B buffer into NAL units (start codes removed, header byte kept); copies each NAL. */
    fun splitAnnexB(buf: ByteArray): List<ByteArray> = scan(buf).map { buf.copyOfRange(it.start, it.end) }

    /**
     * Displayed picture size from decoder output-format values: the inclusive crop rect if all four edges
     * are present, else the plain width/height; null if no positive size results.
     */
    fun pictureSize(
        cropLeft: Int?, cropRight: Int?, cropTop: Int?, cropBottom: Int?,
        width: Int?, height: Int?,
    ): Pair<Int, Int>? {
        val hasCrop = cropLeft != null && cropRight != null && cropTop != null && cropBottom != null
        val w = if (hasCrop) cropRight!! - cropLeft!! + 1 else width ?: 0
        val h = if (hasCrop) cropBottom!! - cropTop!! + 1 else height ?: 0
        return if (w > 0 && h > 0) w to h else null
    }

    /** nal_unit_type of a NAL (with header byte, no start code). */
    fun nalType(nal: ByteArray): Int = nal[0].toInt() and 0x1F

    /**
     * Displayed (cropped) picture size from an SPS NAL (header byte included; a leading start code is
     * tolerated). Throws [IllegalArgumentException] if it is not a complete, parseable SPS.
     */
    fun spsDimensions(sps: ByteArray): Pair<Int, Int> {
        val nal = splitAnnexB(sps).firstOrNull() ?: sps
        require(nal.isNotEmpty() && nalType(nal) == NAL_SPS) { "not an SPS" }
        val r = BitReader(unescape(nal, 1))
        try {
            val profile = r.bits(8)
            r.bits(8) // constraint flags + reserved
            r.bits(8) // level_idc
            r.ue() // seq_parameter_set_id
            var chromaFormat = 1
            var separatePlanes = false
            if (profile in HIGH_PROFILES) {
                chromaFormat = r.ue()
                if (chromaFormat == 3) separatePlanes = r.bit() == 1
                r.ue(); r.ue() // bit depth luma/chroma minus 8
                r.bit() // qpprime_y_zero_transform_bypass_flag
                if (r.bit() == 1) { // seq_scaling_matrix_present_flag
                    repeat(if (chromaFormat != 3) 8 else 12) { n ->
                        if (r.bit() == 1) skipScalingList(r, if (n < 6) 16 else 64)
                    }
                }
            }
            r.ue() // log2_max_frame_num_minus4
            when (r.ue()) { // pic_order_cnt_type
                0 -> r.ue()
                1 -> {
                    r.bit(); r.se(); r.se()
                    repeat(r.ue()) { r.se() }
                }
            }
            r.ue() // max_num_ref_frames
            r.bit() // gaps_in_frame_num_value_allowed_flag
            val widthMbs = r.ue() + 1
            val heightMapUnits = r.ue() + 1
            val frameMbsOnly = r.bit() == 1
            if (!frameMbsOnly) r.bit() // mb_adaptive_frame_field_flag
            r.bit() // direct_8x8_inference_flag
            var cropL = 0; var cropR = 0; var cropT = 0; var cropB = 0
            if (r.bit() == 1) {
                cropL = r.ue(); cropR = r.ue(); cropT = r.ue(); cropB = r.ue()
            }
            val chromaArrayType = if (separatePlanes) 0 else chromaFormat
            val subW = if (chromaArrayType == 1 || chromaArrayType == 2) 2 else 1
            val subH = if (chromaArrayType == 1) 2 else 1
            val cropUnitX = if (chromaArrayType == 0) 1 else subW
            val cropUnitY = (if (chromaArrayType == 0) 1 else subH) * (if (frameMbsOnly) 1 else 2)
            val w = widthMbs * 16 - cropUnitX * (cropL + cropR)
            val h = (if (frameMbsOnly) 1 else 2) * heightMapUnits * 16 - cropUnitY * (cropT + cropB)
            require(w > 0 && h > 0) { "bad SPS size ${w}x$h" }
            return w to h
        } catch (e: IndexOutOfBoundsException) {
            throw IllegalArgumentException("truncated SPS", e)
        }
    }

    private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

    private fun skipScalingList(r: BitReader, size: Int) {
        var last = 8
        var next = 8
        for (j in 0 until size) {
            if (next != 0) {
                next = (last + r.se() + 256) % 256
            }
            last = if (next == 0) last else next
        }
    }

    /** Removes emulation-prevention bytes (00 00 03 -> 00 00) from [nal] starting at [from]. */
    private fun unescape(nal: ByteArray, from: Int): ByteArray {
        val out = ByteArray(nal.size - from)
        var n = 0
        var zeros = 0
        for (i in from until nal.size) {
            val b = nal[i].toInt() and 0xFF
            if (zeros >= 2 && b == 3) {
                zeros = 0
                continue
            }
            out[n++] = b.toByte()
            zeros = if (b == 0) zeros + 1 else 0
        }
        return out.copyOf(n)
    }

    private class BitReader(private val data: ByteArray) {
        private var pos = 0 // bit position

        fun bit(): Int {
            val byte = pos ushr 3
            if (byte >= data.size) throw IndexOutOfBoundsException("past end of SPS")
            val v = (data[byte].toInt() ushr (7 - (pos and 7))) and 1
            pos++
            return v
        }

        fun bits(n: Int): Int {
            var v = 0
            repeat(n) { v = (v shl 1) or bit() }
            return v
        }

        /** Unsigned Exp-Golomb. */
        fun ue(): Int {
            var zeros = 0
            while (bit() == 0) {
                if (++zeros > 31) throw IndexOutOfBoundsException("bad exp-golomb")
            }
            return if (zeros == 0) 0 else ((1 shl zeros) - 1 + bits(zeros))
        }

        /** Signed Exp-Golomb. */
        fun se(): Int {
            val k = ue()
            return if (k and 1 == 1) (k + 1) / 2 else -(k / 2)
        }
    }
}
