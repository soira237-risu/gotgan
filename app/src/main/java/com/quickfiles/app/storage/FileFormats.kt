package com.quickfiles.app.storage

import java.util.Locale

/** One routing table for browser entries, playlists and archive previews. */
object FileFormats {
    /** Camera RAW files the platform decoder reads (DNG fully; the others through their embedded preview). */
    val rawImages = setOf("dng", "cr2", "nef", "nrw", "arw", "rw2", "orf", "raf", "pef", "srw")
    val images = setOf("jpg", "jpeg", "jfif", "png", "webp", "gif", "bmp", "ico", "heic", "heif", "avif", "svg") + rawImages
    val texts = setOf("txt", "md", "markdown", "log", "json", "csv", "tsv", "xml", "yaml", "yml", "ini", "conf", "properties", "srt", "vtt")
    val videos = setOf("mp4", "mkv", "webm", "mov", "m4v", "3gp", "ts", "3gpp", "mpg", "mpeg", "flv",
        "mts", "m2ts", "m2t", "avi", "divx", "vob", "mpe", "f4v")
    val audio = setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav", "m4b", "oga", "amr",
        "ac3", "ec3", "eac3", "mka", "weba", "mp2", "mpa", "awb")
    fun extension(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot == name.lastIndex) return ""
        val start = dot + 1
        for (i in start until name.length) {
            val c = name[i]
            if (c in 'A'..'Z' || c.code >= 128) return name.substring(start).lowercase(Locale.ROOT)
        }
        return name.substring(start)
    }
    private val subtitleExtensions = setOf("srt", "vtt")
    fun isImage(name: String) = extension(name) in images
    fun isRawImage(name: String) = extension(name) in rawImages
    fun isText(name: String) = extension(name) in texts
    fun isEditableText(name: String) = extension(name) == "txt"
    fun isSubtitle(name: String) = extension(name) in subtitleExtensions
}
