/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.common

/**
 * Optional mix-in implemented by remote [java8.nio.file.attribute.BasicFileAttributes]
 * implementations that can expose server-provided content hashes or entity tags without
 * downloading the file body.
 */
interface ContentDigestAttributes {
    /** Lowercase 32-char hexadecimal MD5 digest of the file content, when available. */
    val contentMd5: String?
        get() = null

    /** Server-provided opaque entity tag (ETag) with surrounding quotes stripped, when available. */
    val contentETag: String?
        get() = null
}
