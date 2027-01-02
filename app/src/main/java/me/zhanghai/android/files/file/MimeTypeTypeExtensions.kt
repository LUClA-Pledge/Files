/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.file

val MimeType.isApk: Boolean
    get() = this == MimeType.APK

val MimeType.isSupportedArchive: Boolean
    get() = this in supportedArchiveMimeTypes

private val supportedArchiveMimeTypes = mutableListOf(
    "application/gzip",
    "application/java-archive",
    "application/rar",
    "application/zip",
    "application/zstd",
    "application/vnd.android.package-archive",
    "application/vnd.debian.binary-package",
    "application/vnd.ms-cab-compressed",
    "application/vnd.rar",
    "application/x-7z-compressed",
    "application/x-bzip2",
    "application/x-cab",
    "application/x-compress",
    "application/x-cpio",
    "application/x-deb",
    "application/x-debian-package",
    "application/x-gtar",
    "application/x-gtar-compressed",
    "application/x-iso9660-image",
    "application/x-java-archive",
    "application/x-lha",
    "application/x-lzma",
    "application/x-redhat-package-manager",
    "application/x-tar",
    "application/x-ustar",
    "application/x-xz"
).map { it.asMimeType() }.toSet()

val MimeType.isImage: Boolean
    get() = icon == MimeTypeIcon.IMAGE

val MimeType.isAudio: Boolean
    get() = icon == MimeTypeIcon.AUDIO

val MimeType.isVideo: Boolean
    get() = icon == MimeTypeIcon.VIDEO

val MimeType.isMedia: Boolean
    get() = isAudio || isVideo

val MimeType.isPdf: Boolean
    get() = this == MimeType.PDF

val MimeType.isMarkdown: Boolean
    get() = value == "text/markdown" || value == "text/x-markdown"

val MimeType.isHtml: Boolean
    get() = value == "text/html" || value == "application/xhtml+xml"

val MimeType.isEml: Boolean
    get() = value == "message/rfc822"

val MimeType.isMhtml: Boolean
    get() = value == "multipart/related" || value == "application/x-mimearchive"

val MimeType.isIpynb: Boolean
    get() = value == "application/x-ipynb+json"

val MimeType.isCsvOrTsv: Boolean
    get() = value == "text/csv" || value == "text/comma-separated-values" ||
        value == "text/tab-separated-values"

val MimeType.isXlsx: Boolean
    get() = value == "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

val MimeType.isLegacyXls: Boolean
    get() = value == "application/vnd.ms-excel"

val MimeType.isOds: Boolean
    get() = value == "application/vnd.oasis.opendocument.spreadsheet"

val MimeType.isDocx: Boolean
    get() = value == "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

val MimeType.isLegacyDoc: Boolean
    get() = value == "application/msword"

val MimeType.isOdt: Boolean
    get() = value == "application/vnd.oasis.opendocument.text"

val MimeType.isRtf: Boolean
    get() = value == "text/rtf" || value == "application/rtf"

val MimeType.isPptx: Boolean
    get() = value == "application/vnd.openxmlformats-officedocument.presentationml.presentation"

val MimeType.isLegacyPpt: Boolean
    get() = value == "application/vnd.ms-powerpoint"

val MimeType.isOdp: Boolean
    get() = value == "application/vnd.oasis.opendocument.presentation"

val MimeType.isTorrent: Boolean
    get() = value == "application/x-bittorrent"

val MimeType.isVcard: Boolean
    get() = value == "text/x-vcard" || value == "text/vcard"

val MimeType.isIcalendar: Boolean
    get() = value == "text/calendar"

val MimeType.isCertificate: Boolean
    get() = value == "application/x-pem-file" ||
        value == "application/x-x509-ca-cert" ||
        value == "application/pkix-cert" ||
        value == "application/x-x509-user-cert"

val MimeType.isEpub: Boolean
    get() = value == "application/epub+zip"

val MimeType.isMobiOrAzw3: Boolean
    get() = value == "application/x-mobipocket-ebook" ||
        value == "application/vnd.amazon.mobi8-ebook" ||
        value == "application/vnd.amazon.ebook"

val MimeType.isFictionBook: Boolean
    get() = value == "application/x-fictionbook+xml" || value == "application/x-fb2+xml" ||
        value == "application/x-fictionbook+zip" || value == "application/x-zip-compressed-fb2"

val MimeType.isEbook: Boolean
    get() = isEpub || isMobiOrAzw3 || isFictionBook

val MimeType.isOfd: Boolean
    get() = value == "application/ofd" || value == "application/vnd.ofd"

val MimeType.isXmind: Boolean
    get() = value == "application/vnd.xmind.workbook"

val MimeType.isComicArchive: Boolean
    get() = value == "application/vnd.comicbook+zip" ||
        value == "application/vnd.comicbook-rar" ||
        value == "application/vnd.comicbook+7z" ||
        value == "application/vnd.comicbook+tar" ||
        value == "application/x-cbz" ||
        value == "application/x-cbr" ||
        value == "application/x-cb7" ||
        value == "application/x-cbt"

val MimeType.isSqliteDatabase: Boolean
    get() = value == "application/vnd.sqlite3" ||
        value == "application/x-sqlite3" ||
        value == "application/sqlite3"

val MimeType.isFont: Boolean
    get() = icon == MimeTypeIcon.FONT

val MimeType.isTextOrCode: Boolean
    get() = value.startsWith("text/") ||
        value == "application/json" ||
        value == "application/x-ndjson" ||
        value == "application/xml" ||
        value == "application/yaml" ||
        value == "application/x-yaml" ||
        value == "application/toml" ||
        value == "application/sql" ||
        value == "application/javascript" ||
        value == "application/ecmascript" ||
        value == "application/typescript" ||
        value == "application/x-sh" ||
        value == "application/x-shellscript" ||
        value == "application/x-subrip" ||
        value == "application/lrc" ||
        suffix == "json" ||
        suffix == "xml"
