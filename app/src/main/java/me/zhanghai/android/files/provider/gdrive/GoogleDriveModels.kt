/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.gdrive

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Parcelable
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.provider.common.UriAuthority
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Parcelize
data class GoogleDriveAuthority(val accountEmail: String) : Parcelable {
    fun toUriAuthority(): UriAuthority = UriAuthority(null, accountEmail.ifEmpty { "default" }, null)

    override fun toString(): String = accountEmail
}

interface GoogleDriveAuthenticator {
    fun getAccessToken(authority: GoogleDriveAuthority): String?
    fun updateAccessToken(authority: GoogleDriveAuthority, newToken: String)
}

data class DriveNode(
    val id: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val lastModified: Instant,
    val parentId: String?,
    val md5Checksum: String? = null
) {
    val isDirectory: Boolean
        get() = mimeType == FOLDER_MIME_TYPE

    companion object {
        const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
        const val ROOT_ID = "root"
    }
}

sealed interface GoogleDriveAuthResult {
    data class Authorized(val accessToken: String) : GoogleDriveAuthResult
    data class NeedsResolution(val pendingIntent: PendingIntent) : GoogleDriveAuthResult
}

/**
 * Google Drive OAuth helper powered by Google Play Services AuthorizationClient
 * (no heavy Drive Java SDK or browser redirect required).
 */
object GoogleDriveAuth {
    private val SCOPES = listOf(Scope("https://www.googleapis.com/auth/drive"))

    suspend fun authorize(context: Context): GoogleDriveAuthResult {
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(SCOPES)
            .build()
        val result = Identity.getAuthorizationClient(context)
            .authorize(request)
            .awaitTask()
        if (result.hasResolution()) {
            val intent = result.pendingIntent
                ?: throw IOException("Google authorization dialog unavailable")
            return GoogleDriveAuthResult.NeedsResolution(intent)
        }
        val token = result.accessToken?.takeIf { it.isNotBlank() }
            ?: throw IOException("Failed to obtain Google Drive access token")
        return GoogleDriveAuthResult.Authorized(token)
    }

    fun extractAccessToken(context: Context, data: Intent?): String {
        val result = Identity.getAuthorizationClient(context)
            .getAuthorizationResultFromIntent(data)
        return result.accessToken?.takeIf { it.isNotBlank() }
            ?: throw IOException("Failed to obtain Google Drive access token")
    }

    @Throws(IOException::class)
    fun refreshAccessTokenBlocking(context: Context): String? {
        return try {
            val request = AuthorizationRequest.builder()
                .setRequestedScopes(SCOPES)
                .build()
            val result = Tasks.await(
                Identity.getAuthorizationClient(context).authorize(request),
                15,
                TimeUnit.SECONDS
            )
            if (result.hasResolution()) null else result.accessToken?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }
}

private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
        if (cont.isActive) cont.resume(result)
    }
    addOnFailureListener { error ->
        if (cont.isActive) cont.resumeWithException(error)
    }
    addOnCanceledListener {
        if (cont.isActive) cont.cancel()
    }
}
