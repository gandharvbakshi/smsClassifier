package com.smsclassifier.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.smsclassifier.app.AppContainer
import com.smsclassifier.app.data.AppDatabase
import com.smsclassifier.app.data.BulkSmsDeletion
import com.smsclassifier.app.data.MessageEntity
import com.smsclassifier.app.data.ThreadInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch

enum class FilterType {
    OTP, PHISHING, NEEDS_REVIEW, GENERAL, UNREAD, ALL, PERSONAL, TRANSACTIONS, PROMOTIONS, STARRED
}

enum class ViewMode {
    THREADS, MESSAGES
}

@OptIn(ExperimentalCoroutinesApi::class)
class InboxViewModel(private val database: AppDatabase) : ViewModel() {
    internal val bulkDelete = BulkSmsDeletion(database)
    private val _filter = MutableStateFlow(FilterType.ALL)
    val filter: StateFlow<FilterType> = _filter.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _conversations = MutableStateFlow<List<ThreadInfo>>(emptyList())
    val conversations: StateFlow<List<ThreadInfo>> = _conversations.asStateFlow()
    
    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _viewMode = MutableStateFlow(ViewMode.THREADS)
    val viewMode: StateFlow<ViewMode> = _viewMode.asStateFlow()

    val unreadOnly = MutableStateFlow(false)
    val unreadWarnings = database.messageDao().unreadWarnings()
    val pinned = database.messageDao().pinned()
    fun recentCode(now: Long) = database.messageDao().latestCode(now - 600_000L, now)
    private var conversationsLoadJob: Job? = null
    val messages: Flow<PagingData<MessageEntity>> =
        combine(_filter, _searchQuery, unreadOnly) { category, query, unread -> Triple(category, query.trim(), unread) }
            .flatMapLatest { (category, term, unread) ->
                Pager(
                    config = PagingConfig(pageSize = 20, enablePlaceholders = false),
                    pagingSourceFactory = { database.messageDao().inboxPaged(category.name, term, unread) }
                ).flow
            }.cachedIn(viewModelScope)

    val flaggedMessages: Flow<PagingData<MessageEntity>> =
        Pager(
            config = PagingConfig(pageSize = 20, enablePlaceholders = false),
            pagingSourceFactory = { database.messageDao().getPhishingPaged() }
        ).flow.cachedIn(viewModelScope)

    val unreadMessageCount = database.messageDao().getUnreadCount()
    val unreadThreadCount = database.messageDao().getUnreadThreadCount()
    val totalCount = database.messageDao().getTotalCount()
    val classifiedMessageCount = database.messageDao().getClassifiedCount()
    val otpMessageCount = database.messageDao().getOtpCount()
    val phishingMessageCount = database.messageDao().getPhishingCount()
    val needsReviewMessageCount = database.messageDao().getNeedsReviewCount()
    val generalMessageCount = database.messageDao().getGeneralCount()
    
    // Thread counts back the "By person" view; message counts back "By message".
    private val _totalThreadCount = MutableStateFlow(0)
    val totalThreadCount: StateFlow<Int> = _totalThreadCount.asStateFlow()

    private val _otpCount = MutableStateFlow(0)
    val otpCount: StateFlow<Int> = _otpCount.asStateFlow()
    
    private val _phishingCount = MutableStateFlow(0)
    val phishingCount: StateFlow<Int> = _phishingCount.asStateFlow()
    
    private val _needsReviewCount = MutableStateFlow(0)
    val needsReviewCount: StateFlow<Int> = _needsReviewCount.asStateFlow()
    
    private val _generalCount = MutableStateFlow(0)
    val generalCount: StateFlow<Int> = _generalCount.asStateFlow()

    fun setViewMode(mode: ViewMode) {
        if (_viewMode.value != mode) {
            AppContainer.telemetry.logEvent(
                "inbox_view_mode_changed",
                mapOf("mode" to mode.name.lowercase())
            )
        }
        _viewMode.value = mode
        if (mode != ViewMode.THREADS) conversationsLoadJob?.cancel()
    }

    fun loadConversations() {
        conversationsLoadJob?.cancel()
        conversationsLoadJob = viewModelScope.launch {
            _isLoading.value = true
            try {
                combine(_filter, _searchQuery, unreadOnly) { category, query, unread -> Triple(category, query.trim(), unread) }
                    .flatMapLatest { (category, term, unread) ->
                        database.messageDao().inboxThreads(category.name, term, unread)
                    }.collect { rows ->
                        _conversations.value = rows.map { row ->
                            val message = row.latest
                            ThreadInfo(
                                threadId = message.threadId,
                                address = message.sender,
                                snippet = message.body.take(130).replace('\n', ' ') + if (message.body.length > 130) "..." else "",
                                lastMessageTime = message.ts,
                                messageCount = row.threadSize,
                                unreadCount = row.unreadTotal,
                                latestMessage = message
                            )
                        }
                        _isLoading.value = false

                    }
            } catch (e: CancellationException) {
                throw e
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun setFilter(filter: FilterType) {
        _filter.value = filter
    }

    fun resetToAll() {
        _searchQuery.value = ""
        unreadOnly.value = false
        setFilter(FilterType.ALL)
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    private suspend fun updateCounts() {
        val dao = database.messageDao()
        _totalThreadCount.value = dao.getTotalThreadCount()
        _otpCount.value = dao.getOtpThreadCount()
        _phishingCount.value = dao.getPhishingThreadCount()
        _needsReviewCount.value = dao.getNeedsReviewThreadCount()
        _generalCount.value = dao.getGeneralThreadCount()
    }
}
