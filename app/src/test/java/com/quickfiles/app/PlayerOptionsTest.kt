package com.quickfiles.app

import com.quickfiles.app.playback.*
import com.quickfiles.app.storage.*
import org.junit.Assert.*
import org.junit.Test

class PlayerOptionsTest {
    @Test fun seekStaysInCurrentItemAndSupportsShortVideos() {
        assertEquals(0, seekTarget(3000, -10000, 30000))
        assertEquals(30000, seekTarget(26000, 10000, 30000))
        assertEquals(12000, seekTarget(2000, 10000, 30000))
        assertEquals(4000, seekTarget(0, 10000, 4000))
        assertEquals(0, seekTarget(0, 10000, -1))
    }
    @Test fun orientationUsesDisplayedPixelsAndOnlyUnappliedRotation() {
        assertNull(displayAspect(0, 1080))
        assertEquals(16f / 9, displayAspect(1920, 1080)!!, .0001f)
        assertEquals(9f / 16, displayAspect(1920, 1080, 1f, 90)!!, .0001f)
        assertEquals(1f, displayAspect(1080, 1080)!!, .0001f)
        assertEquals(16f / 9, displayAspect(720, 576, 64f / 45)!!, .0001f)
    }
    @Test fun formatRoutesAreConsistentAndDoNotEnableNewEditing() {
        fun file(name: String, dir: Boolean = false) = FileEntry(StorageLocation(LOCAL_SOURCE, name), name, dir)
        listOf("BMP", "heic", "heif", "avif", "jfif", "ICO", "svg", "dng", "CR2", "nef", "nrw", "arw", "rw2", "orf", "raf", "pef", "srw").forEach { assertTrue(file("sample.$it").isImage); assertFalse(file("folder.$it", true).isImage) }
        listOf("md", "json", "csv", "vtt", "properties").forEach { assertTrue(file("sample.$it").isText); assertFalse(file("sample.$it").isEditableText) }
        assertTrue(file("sample.TXT").isEditableText)
        assertTrue(file("transport.ts").isVideo); assertFalse(file("transport.ts").isText)
        listOf("3gpp", "mpg", "mpeg", "flv").forEach { assertTrue(file("video.$it").isVideo) }
        listOf("m4b", "oga", "amr").forEach { assertTrue(file("audio.$it").isAudio) }
        listOf("MTS", "m2ts", "m2t", "avi", "divx", "vob", "mpe", "f4v").forEach { assertTrue(file("camcorder.$it").isVideo); assertFalse(file("camcorder.$it").isAudio) }
        listOf("ac3", "EC3", "eac3", "mka", "weba", "mp2", "mpa", "awb").forEach { assertTrue(file("track.$it").isAudio); assertFalse(file("track.$it").isVideo) }
        assertFalse(file("book.epub").isText); assertFalse(file("bad.avif.exe").isImage)
        assertTrue(FileFormats.isRawImage("IMG_0001.DNG")); assertFalse(FileFormats.isRawImage("photo.jpg")); assertFalse(file("drawing.svgz").isImage)
    }
    @Test fun subtitleEncodingIsStrictAndKeepsKorean() {
        val sample = "1\n00:00:01,000 --> 00:00:04,000\n한글 자막\n"
        assertEquals(sample, subtitleText(sample.toByteArray(), false))
        assertEquals(sample, subtitleText(byteArrayOf(0xff.toByte(), 0xfe.toByte()) + sample.toByteArray(Charsets.UTF_16LE), false))
        assertEquals(sample, subtitleText(sample.toByteArray(charset("MS949")), true))
        assertThrows(java.nio.charset.CharacterCodingException::class.java) { subtitleText(sample.toByteArray(charset("MS949")), false) }
    }
    @Test fun timestampsRemainUsefulForLongVideo() {
        assertEquals("0:00", clockText(-1)); assertEquals("1:05", clockText(65000)); assertEquals("2:01:09", clockText(7269000))
    }
    @Test fun upNextTitleFollowsQueueAndRepeatMode() {
        val queue = listOf(QueueEntry("a", "첫 곡.mp3"), QueueEntry("b", "둘째 곡.mp3"), QueueEntry("c", "셋째 곡.mp3"))
        assertEquals("둘째 곡.mp3", PlaybackDetails(queue = queue, currentIndex = 0).nextTitle)
        assertEquals("셋째 곡.mp3", PlaybackDetails(queue = queue, currentIndex = 1).nextTitle)
        assertNull(PlaybackDetails(queue = queue, currentIndex = 2, repeat = androidx.media3.common.Player.REPEAT_MODE_OFF).nextTitle)
        assertEquals("첫 곡.mp3", PlaybackDetails(queue = queue, currentIndex = 2, repeat = androidx.media3.common.Player.REPEAT_MODE_ALL).nextTitle)
        assertNull(PlaybackDetails(queue = listOf(QueueEntry("a", "단독.mp3")), currentIndex = 0, repeat = androidx.media3.common.Player.REPEAT_MODE_ALL).nextTitle)
    }
}
