package com.quickfiles.app.ui

import com.quickfiles.app.storage.FileEntry
import com.quickfiles.app.storage.FileFormats
import com.quickfiles.app.viewer.ArchiveFormat

/** Search type filter. Folders never match, so filtered results list only files of that kind. */
enum class FileKind(val label: String) {
    IMAGE("사진"), VIDEO("영상"), AUDIO("음악"), DOCUMENT("문서"), ARCHIVE("압축");

    fun matches(entry: FileEntry): Boolean {
        if (entry.isDirectory) return false
        if (this == ARCHIVE) return ArchiveFormat.detect(entry.name) != null
        val ext = FileFormats.extension(entry.name)
        return when (this) {
            IMAGE -> ext in FileFormats.images
            VIDEO -> ext in FileFormats.videos
            AUDIO -> ext in FileFormats.audio
            DOCUMENT -> ext == "pdf" || ext in FileFormats.texts
            ARCHIVE -> false
        }
    }
}
