package com.crosssend.app.data.model

import androidx.annotation.StringRes
import com.crosssend.app.R

enum class DocumentType(val subfolder: String, val displayName: String) {
    ARTICLE("articles", "Articles"),
    BOOK("books", "Books"),
    TEXT("texts", "Notes"),
    SLEEP("sleep", "Sleep Screens");

    @StringRes
    fun labelResId(): Int = when (this) {
        ARTICLE -> R.string.doc_type_article
        BOOK -> R.string.doc_type_book
        TEXT -> R.string.doc_type_note
        SLEEP -> R.string.doc_type_sleep
    }
}

enum class RenderMode {
    READER,
    ORIGINAL_LAYOUT
}

enum class SyncStatus {
    PROCESSING,
    PENDING_UPLOAD,
    SYNCED,
    PENDING_DELETE,
    FAILED,
    ARCHIVED
}

sealed class SyncResult {
    data class Success(val uploadedCount: Int, val deletedCount: Int) : SyncResult()
    data class Error(val message: String) : SyncResult()
    object Queued : SyncResult()
}
