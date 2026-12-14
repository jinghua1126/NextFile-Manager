package com.nextfile.manager.util

/** MIME type guessing based on file extension. */
object MimeUtils {

    fun guess(ext: String): String = when (ext) {
        // The canonical types, not "image/$ext": a share, an "open with" or a
        // remote listing that advertised image/jfif or image/tif was turned
        // away, and .jfif/.tif pictures fell through to octet-stream — which
        // also meant the network row never showed a thumbnail and a tap went
        // to "download" instead of the viewer.
        "jpg", "jpeg", "jfif" -> "image/jpeg"
        "tif", "tiff" -> "image/tiff"
        "png", "gif", "webp", "bmp", "heic", "heif", "svg", "ico", "avif", "jxl" -> "image/$ext"
        "mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "3gp", "3g2", "m4v", "ts", "mpg",
        "mpeg", "rmvb", "rm", "f4v", "m2ts" -> "video/$ext"
        "mp3", "wav", "flac", "aac", "ogg", "oga", "m4a", "wma", "opus", "mid", "midi",
        "amr", "aiff", "ape" -> "audio/$ext"
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "jar", "iso" -> "application/x-compressed"
        "apk" -> "application/vnd.android.package-archive"
        "pdf" -> "application/pdf"
        "doc" -> "application/msword"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xls" -> "application/vnd.ms-excel"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "ppt" -> "application/vnd.ms-powerpoint"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "txt", "log", "md", "json", "xml", "csv", "html", "htm", "js", "kt", "java", "py",
        "c", "cpp", "h", "sql", "ini", "conf", "yml", "yaml", "sh", "bat", "css", "ts",
        "go", "rs", "rb", "php", "properties" -> "text/plain"
        // Every other source/config extension (kt, toml, proto, tex, ...) is
        // still text: without this, sharing or "open with" on a .kts file
        // offered nothing because the MIME was octet-stream.
        in FileUtils.codeExt -> "text/plain"
        else -> "application/octet-stream"
    }
}
