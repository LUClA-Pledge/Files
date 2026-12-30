/*
 * Copyright (c) 2022 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import java.nio.charset.Charset

class EditFtpServerViewModel : BaseEditServerViewModel<FtpServer>(
    FtpServerAuthenticator::addTransientServer,
    FtpServerAuthenticator::removeTransientServer
) {
    val charsets = Charset.availableCharsets().values.toList()
}
