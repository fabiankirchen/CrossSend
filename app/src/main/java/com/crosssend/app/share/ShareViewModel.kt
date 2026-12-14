package com.crosssend.app.share

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.crosssend.app.CrossSendApp
import com.crosssend.app.converter.StagedShareFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

data class ShareStagingResult(
    val stagedFiles: List<StagedShareFile>,
    val stageDir: File?,
    val exceededLimit: Boolean
)

class ShareViewModel(application: Application) : AndroidViewModel(application) {
    val handled = AtomicBoolean(false)

    var stagedFiles by mutableStateOf<List<StagedShareFile>>(emptyList())
    var stageDir by mutableStateOf<File?>(null)
    var isStagingFiles by mutableStateOf(false)
    var stagingFailedNoText by mutableStateOf(false)
    var stagingExceededLimit by mutableStateOf(false)
    var pdfPageCount by mutableIntStateOf(0)
    var sleepPreviewBitmap by mutableStateOf<ImageBitmap?>(null)

    private var stagingStarted = false

    fun beginStagingIfNeeded(
        urisToStage: List<Uri>,
        hasSharedText: Boolean,
        stageBlock: suspend () -> ShareStagingResult
    ) {
        if (stagingStarted) return
        stagingStarted = true
        if (urisToStage.isEmpty()) {
            isStagingFiles = false
            return
        }
        isStagingFiles = true
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                stageBlock()
            }
            if (handled.get()) {
                result.stageDir?.let { dir ->
                    CrossSendApp.instance.applicationScope.launch(Dispatchers.IO) {
                        dir.deleteRecursively()
                    }
                }
                return@launch
            }
            if (result.stagedFiles.isEmpty()) {
                if (hasSharedText) {
                    stagedFiles = emptyList()
                    stageDir = null
                    isStagingFiles = false
                } else {
                    stagingExceededLimit = result.exceededLimit
                    stagingFailedNoText = true
                }
            } else {
                stagedFiles = result.stagedFiles
                stageDir = result.stageDir
                isStagingFiles = false
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        if (!handled.get()) {
            val dir = stageDir
            if (dir != null && dir.exists()) {
                CrossSendApp.instance.applicationScope.launch(Dispatchers.IO) {
                    dir.deleteRecursively()
                }
            }
        }
    }
}
