/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.text

import android.content.Context
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java8.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.filejob.FileJobService
import me.zhanghai.android.files.util.ActionState
import me.zhanghai.android.files.util.DataState
import me.zhanghai.android.files.util.isFinished
import me.zhanghai.android.files.util.isReady
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

class TextEditorViewModel(file: Path) : ViewModel() {
    private val _file = MutableStateFlow(file)
    val file = _file.asStateFlow()

    val textFieldState = TextFieldState()
    val isTextChanged = MutableStateFlow(false)
    val isEditMode = MutableStateFlow(false)

    val encoding = MutableStateFlow<Charset>(StandardCharsets.UTF_8)

    private val _documentState = MutableStateFlow<DataState<IndexedTextDocument>>(DataState.Loading())
    val documentState = _documentState.asStateFlow()

    private val _writeFileState =
        MutableStateFlow<ActionState<Pair<Path, String>, Unit>>(ActionState.Ready())
    val writeFileState = _writeFileState.asStateFlow()

    private var loadJob: Job? = null
    private var currentDocument: IndexedTextDocument? = null
    private var userSelectedCharset: Charset? = null

    init {
        loadDocument(overrideCharset = null)
    }

    fun reload() {
        loadDocument(overrideCharset = userSelectedCharset)
    }

    fun selectEncoding(charset: Charset) {
        userSelectedCharset = charset
        encoding.value = charset
        loadDocument(overrideCharset = charset)
    }

    private fun loadDocument(overrideCharset: Charset?) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _documentState.value = DataState.Loading()
            try {
                val doc = IndexedTextDocument.open(application, _file.value, overrideCharset)
                currentDocument?.close()
                currentDocument = doc
                encoding.value = doc.charset
                _documentState.value = DataState.Success(doc)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _documentState.value = DataState.Error(null, e)
            }
        }
    }

    fun enterEditMode(onResult: (Boolean) -> Unit) {
        val doc = currentDocument ?: return onResult(false)
        if (!doc.isEditable) {
            onResult(false)
            return
        }
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { doc.readAllTextForEdit() }.getOrNull()
            }
            if (text != null) {
                if (!textFieldState.text.contentEquals(text)) {
                    textFieldState.edit {
                        replace(0, length, text)
                        selection = TextRange.Zero
                    }
                }
                isTextChanged.value = false
                isEditMode.value = true
                onResult(true)
            } else {
                onResult(false)
            }
        }
    }

    fun exitEditMode() {
        isEditMode.value = false
    }

    fun writeFile(path: Path, text: String, context: Context) {
        viewModelScope.launch {
            check(_writeFileState.value.isReady)
            val argument = path to text
            _writeFileState.value = ActionState.Running(argument)
            val bytes = withContext(Dispatchers.Default) {
                text.toByteArray(encoding.value)
            }
            FileJobService.write(path, bytes, context) { successful ->
                _writeFileState.value = if (successful) {
                    ActionState.Success(argument, Unit)
                } else {
                    ActionState.Error(argument, Throwable())
                }
                if (successful) {
                    isTextChanged.value = false
                    loadDocument(overrideCharset = encoding.value)
                }
            }
        }
    }

    fun finishWritingFile() {
        viewModelScope.launch {
            check(_writeFileState.value.isFinished)
            _writeFileState.value = ActionState.Ready()
        }
    }

    override fun onCleared() {
        super.onCleared()
        currentDocument?.close()
        currentDocument = null
    }
}
