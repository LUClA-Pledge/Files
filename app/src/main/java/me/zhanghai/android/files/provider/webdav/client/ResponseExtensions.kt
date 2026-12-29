/*
 * Copyright (c) 2024 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.webdav.client

import at.bitfire.dav4jvm.HttpUtils
import at.bitfire.dav4jvm.Response
import at.bitfire.dav4jvm.property.webdav.CreationDate
import at.bitfire.dav4jvm.property.webdav.GetContentLength
import at.bitfire.dav4jvm.property.webdav.GetETag
import at.bitfire.dav4jvm.property.webdav.GetLastModified
import at.bitfire.dav4jvm.property.webdav.QuotaAvailableBytes
import at.bitfire.dav4jvm.property.webdav.QuotaUsedBytes
import at.bitfire.dav4jvm.property.webdav.ResourceType
import java.time.Instant

val Response.creationTime: Instant?
    get() = this[CreationDate::class.java]?.creationDate?.let { HttpUtils.parseDate(it) }

val Response.eTag: String?
    get() = this[GetETag::class.java]?.eTag?.trim()?.trim('"')?.takeIf { it.isNotEmpty() }

val Response.isDirectory: Boolean
    get() = this[ResourceType::class.java]?.types?.contains(ResourceType.COLLECTION) == true

val Response.isSymbolicLink: Boolean
    get() = newLocation != null

val Response.lastModifiedTime: Instant?
    get() = this[GetLastModified::class.java]?.lastModified

val Response.size: Long
    get() = this[GetContentLength::class.java]?.contentLength ?: 0

val Response.quotaAvailableBytes: Long?
    get() = this[QuotaAvailableBytes::class.java]?.quotaAvailableBytes

val Response.quotaUsedBytes: Long?
    get() = this[QuotaUsedBytes::class.java]?.quotaUsedBytes
