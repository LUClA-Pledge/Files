/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.hierynomus.smbj.share;

import androidx.annotation.NonNull;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msfscc.FileSystemInformationClass;
import com.hierynomus.msfscc.fileinformation.ShareInfo;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2FileId;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.mssmb2.messages.SMB2IoctlResponse;
import com.hierynomus.mssmb2.messages.SMB2QueryInfoRequest;
import com.hierynomus.protocol.commons.buffer.Buffer;
import com.hierynomus.protocol.commons.buffer.Endian;
import com.hierynomus.smbj.common.SMBRuntimeException;
import com.hierynomus.smbj.io.ArrayByteChunkProvider;
import com.hierynomus.smbj.io.ByteChunkProvider;

import java.util.EnumSet;
import java.util.concurrent.Future;

public class ShareAccessor {
    private ShareAccessor() {}

    /**
     * This ioctl() variant allows passing in the {@param statusHandler}.
     *
     * @see Share#ioctl(com.hierynomus.mssmb2.SMB2FileId, long, boolean, ByteChunkProvider, int)
     */
    @NonNull
    public static SMB2IoctlResponse ioctl(@NonNull Share share, @NonNull SMB2FileId fileId,
                                          long ctlCode, boolean isFsCtl, @NonNull byte[] inData,
                                          int inOffset, int inLength,
                                          @NonNull StatusHandler statusHandler, long timeout) {
        final ByteChunkProvider inputData = new ArrayByteChunkProvider(inData, inOffset, inLength,
                0);
        final Future<SMB2IoctlResponse> future = share.ioctlAsync(fileId, ctlCode, isFsCtl,
                inputData, -1);
        return share.receive(future, "IOCTL", fileId, statusHandler, timeout);
    }

    /**
     * Queries filesystem space information for a specific path inside {@code share} (e.g. a
     * mounted volume or junction subdirectory) rather than the share root.
     */
    @NonNull
    public static ShareInfo getShareInformation(@NonNull DiskShare share, @NonNull String path) {
        try (Directory directory = share.openDirectory(
                path,
                EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null)) {
            byte[] outputBuffer = share.queryInfo(
                    directory.getFileId(),
                    SMB2QueryInfoRequest.SMB2QueryInfoType.SMB2_0_INFO_FILESYSTEM,
                    null,
                    null,
                    FileSystemInformationClass.FileFsFullSizeInformation
            ).getOutputBuffer();
            try {
                return ShareInfo.parseFsFullSizeInformation(
                        new Buffer.PlainBuffer(outputBuffer, Endian.LE));
            } catch (Buffer.BufferException e) {
                throw new SMBRuntimeException(e);
            }
        }
    }
}
