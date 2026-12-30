/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

class EditSmbServerViewModel : BaseEditServerViewModel<SmbServer>(
    SmbServerAuthenticator::addTransientServer,
    SmbServerAuthenticator::removeTransientServer
)
