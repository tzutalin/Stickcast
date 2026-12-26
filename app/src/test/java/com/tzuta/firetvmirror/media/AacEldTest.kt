package com.tzuta.firetvmirror.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AacEldTest {
    @Test
    fun csdMatchesUxPlay() {
        val expected = byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x50, 0x00)
        assertTrue(AacEld.CSD_44100_STEREO contentEquals expected)
    }

    @Test
    fun muteIsZero() = assertEquals(0f, AacEld.gainFromDb(-144f), 0f)

    @Test
    fun belowMuteIsZero() = assertEquals(0f, AacEld.gainFromDb(-200f), 0f)

    @Test
    fun zeroDbIsUnity() = assertEquals(1f, AacEld.gainFromDb(0f), 0f)

    @Test
    fun minus30Db() = assertEquals(0.0316f, AacEld.gainFromDb(-30f), 0.001f)

    @Test
    fun clampsAboveZero() = assertEquals(1f, AacEld.gainFromDb(6f), 0f)
}
