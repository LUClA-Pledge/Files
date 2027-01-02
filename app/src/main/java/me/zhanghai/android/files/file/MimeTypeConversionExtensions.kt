/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.file

import android.webkit.MimeTypeMap
import me.zhanghai.android.files.compat.getMimeTypeFromExtensionCompat
import me.zhanghai.android.files.provider.common.PosixFileType
import me.zhanghai.android.files.util.asFileName
import me.zhanghai.android.files.util.asPathName

fun MimeType.Companion.guessFromPath(path: String): MimeType {
    val fileName = path.asPathName().fileName ?: return DIRECTORY
    val fileNameLower = fileName.lowercase()
    if (fileNameLower.endsWith(".fb2.zip")) return guessFromExtension("fbz")
    if (fileNameLower in knownTextFileNames) {
        return TEXT_PLAIN
    }
    return guessFromExtension(fileName.asFileName().singleExtension)
}

private val knownTextFileNames = setOf(
    "readme", "license", "copying", "notice", "authors", "contributors", "changelog", "changes",
    "history", "todo", "makefile", "gnumakefile", "cmakelists.txt", "dockerfile", "containerfile",
    "vagrantfile", "procfile", "gemfile", "rakefile", "podfile", "brewfile", "justfile",
    "hosts", "fstab", "resolv", "passwd", "group", "shadow", "sudoers", "profile",
    ".bashrc", ".zshrc", ".profile", ".bash_profile", ".zprofile", ".vimrc", ".gitconfig",
    ".gitignore", ".gitattributes", ".editorconfig", ".npmrc", ".yarnrc", ".env"
)

fun MimeType.Companion.guessFromExtension(extension: String): MimeType {
    val extension = extension.lowercase()
    return extensionToMimeTypeOverrideMap[extension]
        ?: MimeTypeMap.getSingleton().getMimeTypeFromExtensionCompat(extension)?.asMimeTypeOrNull()
        ?: GENERIC
}

// @see https://android.googlesource.com/platform/external/mime-support/+/master/mime.types
// @see https://android.googlesource.com/platform/frameworks/base/+/master/mime/java-res/android.mime.types
// @see http://www.iana.org/assignments/media-types/media-types.xhtml
// @see https://salsa.debian.org/debian/media-types/-/blob/master/mime.types
// @see /usr/share/mime/packages/freedesktop.org.xml
private val extensionToMimeTypeOverrideMap = mapOf(
    // Fixes
    "csv" to "text/csv", // Was "text/comma-separated-values"
    "sh" to "application/x-sh", // Was "text/x-sh"
    // Addition
    "bz" to "application/x-bzip",
    "bz2" to "application/x-bzip2",
    "z" to "application/x-compress",
    "lzma" to "application/x-lzma",
    "p7b" to "application/x-pkcs7-certificates",
    "spc" to "application/x-pkcs7-certificates", // Clashes with "chemical/x-galactic-spc"
    "ts" to "application/typescript", // Clashes with "video/mp2ts"
    "py3" to "text/x-python",
    "py3x" to "text/x-python",
    "pyx" to "text/x-python",
    "wsgi" to "text/x-python",
    "yml" to "application/yaml",
    "asm" to "text/x-asm",
    "s" to "text/x-asm",
    "cs" to "text/x-csharp",
    "azw" to "application/vnd.amazon.ebook",
    "fb2" to "application/x-fictionbook+xml",
    "fbz" to "application/x-fictionbook+zip",
    "ibooks" to "application/x-ibooks+zip",
    "msg" to "application/vnd.ms-outlook",
    "mkd" to "text/markdown",
    "md" to "text/markdown",
    "markdown" to "text/markdown",
    "tsv" to "text/tab-separated-values",
    "mht" to "message/rfc822",
    "mhtml" to "message/rfc822",
    "kt" to "text/x-kotlin",
    "kts" to "text/x-kotlin",
    "gradle" to "text/x-groovy",
    "toml" to "application/toml",
    "rs" to "text/x-rust",
    "go" to "text/x-go",
    "sql" to "application/sql",
    "dockerfile" to "text/plain",
    "env" to "text/plain",
    "gitignore" to "text/plain",
    "db" to "application/vnd.sqlite3",
    "sqlite" to "application/vnd.sqlite3",
    "sqlite3" to "application/vnd.sqlite3",
    "db3" to "application/vnd.sqlite3",
    "cbz" to "application/vnd.comicbook+zip",
    "cbr" to "application/vnd.comicbook-rar",
    "cb7" to "application/x-cb7",
    "cbt" to "application/x-cbt",
    "ofd" to "application/ofd",
    "xmind" to "application/vnd.xmind.workbook",
    "cr3" to "image/x-canon-cr3",
    "epub" to "application/epub+zip",
    "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "ttf" to "font/ttf",
    "otf" to "font/otf",
    "ttc" to "font/collection",
    "conf" to "text/plain",
    "cfg" to "text/plain",
    "ini" to "text/plain",
    "list" to "text/plain",
    "log" to "text/plain",
    "prop" to "text/plain",
    "props" to "text/plain",
    "properties" to "text/plain",
    "rc" to "text/plain",
    "service" to "text/plain",
    "socket" to "text/plain",
    "timer" to "text/plain",
    "rules" to "text/plain",
    "repo" to "text/plain",
    "desktop" to "text/plain",
    "plist" to "text/plain",
    "reg" to "text/plain",
    "inf" to "text/plain",
    "nix" to "text/plain",
    "hcl" to "text/plain",
    "tf" to "text/plain",
    "tfvars" to "text/plain",
    "lock" to "text/plain",
    "sum" to "text/plain",
    "mod" to "text/plain",
    "cue" to "text/plain",
    "m3u" to "text/plain",
    "m3u8" to "text/plain",
    "nfo" to "text/plain",
    "diz" to "text/plain",
    "srt" to "text/plain",
    "ass" to "text/plain",
    "ssa" to "text/plain",
    "vtt" to "text/plain",
    "lrc" to "text/plain",
    "patch" to "text/x-diff",
    "diff" to "text/x-diff"
).mapValues { it.value.asMimeType() }

fun MimeType.Companion.forSpecialPosixFileType(type: PosixFileType): MimeType? =
    specialPosixFileTypeToMimeTypeMap[type]

// See also https://developer.gnome.org/shared-mime-info-spec/
/** @see specialPosixFileTypeToNameResMap */
private val specialPosixFileTypeToMimeTypeMap = mapOf(
    PosixFileType.CHARACTER_DEVICE to "inode/chardevice",
    PosixFileType.BLOCK_DEVICE to "inode/blockdevice",
    PosixFileType.FIFO to "inode/fifo",
    PosixFileType.SYMBOLIC_LINK to "inode/symlink",
    PosixFileType.SOCKET to "inode/socket"
).mapValues { it.value.asMimeType() }

val MimeType.extension: String?
    // TODO: Add compat implementation as well.
    get() = MimeTypeMap.getSingleton().getExtensionFromMimeType(value)

val MimeType.intentType: String
    get() = intentMimeType.value

private val MimeType.intentMimeType: MimeType
    get() = mimeTypeToIntentMimeTypeMap[this] ?: this

private val mimeTypeToIntentMimeTypeMap = listOf(
    // Allows matching "text/*"
    "application/ecmascript" to "text/ecmascript",
    "application/javascript" to "text/javascript",
    "application/json" to "text/json",
    "application/typescript" to "text/typescript",
    "application/yaml" to "text/x-yaml",
    "application/x-sh" to "text/x-shellscript",
    "application/x-shellscript" to "text/x-shellscript",
    // Allows matching generic
    MimeType.GENERIC.value to MimeType.ANY.value
).associate { it.first.asMimeType() to it.second.asMimeType() }

val Collection<MimeType>.intentType: String
    get() {
        if (isEmpty()) {
            return MimeType.ANY.value
        }
        val intentMimeTypes = map { it.intentMimeType }
        val firstIntentMimeType = intentMimeTypes.first()
        if (intentMimeTypes.all { firstIntentMimeType.match(it) }) {
            return firstIntentMimeType.value
        }
        val wildcardIntentMimeType = MimeType.of(firstIntentMimeType.type, "*", null)
        if (intentMimeTypes.all { wildcardIntentMimeType.match(it) }) {
            return wildcardIntentMimeType.value
        }
        return MimeType.ANY.value
    }
