package com.nextfile.manager.util

import com.nextfile.manager.R

/**
 * High-level file categories.
 *
 * The declaration order IS the order of the category grid (the screen iterates
 * `FileCategory.entries`), so it is chosen by usefulness: recent first, then
 * documents (the most-opened bucket for a file manager), then media, then the
 * specialist buckets.
 */
enum class FileCategory(val labelRes: Int, val subtitleRes: Int) {
    RECENT(R.string.cat_recent, R.string.cat_recent_desc),
    DOCUMENT(R.string.cat_documents, R.string.cat_documents_desc),
    IMAGE(R.string.cat_images, R.string.cat_images_desc),
    AUDIO(R.string.cat_audio, R.string.cat_audio_desc),
    VIDEO(R.string.cat_videos, R.string.cat_videos_desc),
    CODE(R.string.cat_code, R.string.cat_code_desc),
    EBOOK(R.string.cat_ebook, R.string.cat_ebook_desc),
    ARCHIVE(R.string.cat_archive, R.string.cat_archive_desc),
    APK(R.string.cat_apk, R.string.cat_apk_desc),
}
