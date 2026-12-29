package com.quickfiles.app.ui

import com.quickfiles.app.storage.FileEntry

/**
 * A folder's images in display order with O(1) position and neighbour lookup.
 * Built once from a source list; duplicate IDs keep the first-occurrence semantics of indexOfFirst.
 */
class ImageGalleryIndex private constructor(
    private val source: List<FileEntry>,
    val images: List<FileEntry>,
    private val indexById: HashMap<String, Int>,
) {
    val size: Int get() = images.size

    fun indexOf(entryId: String?): Int = if (entryId == null) -1 else indexById[entryId] ?: -1

    /** The images immediately before and after [entryId], or (null, null) when it is not in this gallery. */
    fun neighbors(entryId: String?): Pair<FileEntry?, FileEntry?> {
        val position = indexOf(entryId)
        if (position < 0) return null to null
        return images.getOrNull(position - 1) to images.getOrNull(position + 1)
    }

    /** Images around [entryId] within [radius] on each side, or null when it is not in this gallery. */
    fun window(entryId: String?, radius: Int): List<FileEntry>? {
        val position = indexOf(entryId)
        if (position < 0) return null
        return images.subList((position - radius).coerceAtLeast(0), (position + radius + 1).coerceAtMost(images.size))
    }

    fun matches(source: List<FileEntry>): Boolean = this.source === source

    companion object {
        fun from(source: List<FileEntry>): ImageGalleryIndex {
            val images = source.filter { it.isImage }
            val indexById = HashMap<String, Int>((images.size * 4) / 3 + 1)
            for (i in images.indices) {
                val id = images[i].id
                if (id !in indexById) indexById[id] = i
            }
            return ImageGalleryIndex(source, images, indexById)
        }
    }

    /**
     * One-slot cache keyed by the source list reference identity.
     * A new list reference replaces and releases the old snapshot, so a closed 50k-photo folder is not retained.
     */
    class Cache {
        private var source: List<FileEntry>? = null
        private var gallery: ImageGalleryIndex? = null

        @Synchronized
        fun of(source: List<FileEntry>): ImageGalleryIndex {
            val current = gallery
            if (current != null && current.source === source) return current
            val built = ImageGalleryIndex.from(source)
            this.source = source
            gallery = built
            return built
        }

        @Synchronized
        fun clear() {
            source = null
            gallery = null
        }
    }
}
