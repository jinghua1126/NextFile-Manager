package com.nextfile.manager.ui

import com.nextfile.manager.R
import com.nextfile.manager.util.FileItem
import com.nextfile.manager.util.FileType

/**
 * Search result type filter: 0=all, 1=folder, 2=doc, 3=image, 4=audio,
 * 5=video, 6=ebook, 7=apk, 8=archive, 9=other, 10=code.
 *
 * Ebooks use the same extension list as the category page minus pdf (pdf
 * belongs to documents). Code is its own entry so a search for "config" can be
 * narrowed to source files without wading through documents.
 *
 * The filter lives in the view model rather than in the screen because it has
 * to reach the query: narrowing a page of 400 hits *after* it was cut is not
 * the same as asking for the first 400 hits of that type, and only the second
 * one is what the chip promises. [types] and [suffixes] are what the index and
 * the filesystem walk take; [matches] stays for anything that filters an
 * already-fetched list (a page of results held in memory).
 */
object SearchFilter {

    val ebookExt = listOf("epub", "mobi", "azw3", "azw", "djvu", "fb2")

    fun labelRes(filter: Int): Int = when (filter) {
        1 -> R.string.type_folder
        2 -> R.string.cat_documents
        3 -> R.string.cat_images
        4 -> R.string.cat_audio
        5 -> R.string.cat_videos
        6 -> R.string.cat_ebook
        7 -> R.string.cat_apk
        8 -> R.string.cat_archive
        9 -> R.string.search_filter_other
        10 -> R.string.cat_code
        else -> R.string.search_filter_all
    }

    /** Types the index should keep, or null for "any". */
    fun types(filter: Int): List<FileType>? = when (filter) {
        1 -> listOf(FileType.FOLDER)
        2 -> listOf(FileType.DOCUMENT)
        3 -> listOf(FileType.IMAGE)
        4 -> listOf(FileType.AUDIO)
        5 -> listOf(FileType.VIDEO)
        7 -> listOf(FileType.APK)
        8 -> listOf(FileType.ARCHIVE)
        9 -> listOf(FileType.TEXT, FileType.OTHER)
        10 -> listOf(FileType.CODE)
        else -> null
    }

    /** Extension narrowing, OR'd with [types]; only ebooks are extension-based. */
    fun suffixes(filter: Int): List<String>? = if (filter == 6) ebookExt else null

    fun matches(item: FileItem, filter: Int): Boolean = when (filter) {
        0 -> true
        1 -> item.type == FileType.FOLDER
        2 -> item.type == FileType.DOCUMENT
        3 -> item.type == FileType.IMAGE
        4 -> item.type == FileType.AUDIO
        5 -> item.type == FileType.VIDEO
        6 -> !item.isDir && item.ext.lowercase() in ebookExt
        7 -> item.type == FileType.APK
        8 -> item.type == FileType.ARCHIVE
        9 -> item.type == FileType.TEXT || item.type == FileType.OTHER
        10 -> item.type == FileType.CODE
        else -> true
    }
}
