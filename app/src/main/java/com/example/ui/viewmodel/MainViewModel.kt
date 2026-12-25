package com.example.ui.viewmodel

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ChatMessage
import com.example.data.JournalEntry
import com.example.data.Task
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

private const val TAG = "MainViewModel"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable", "overloaded", "high demand", "resource exhausted",
    "resource_exhausted", "quota", "rate limit", "too many requests", "deadline exceeded"
)

sealed interface AiState {
    data object Idle : AiState
    data object Loading : AiState
    data class Success(val text: String) : AiState
    data class Error(val message: String) : AiState
}

class MainViewModel : ViewModel() {

    // --- Task & Journal Local State ---
    private val _tasks = MutableStateFlow<List<Task>>(
        listOf(
            Task(title = "Morning meditation & stretching", category = "Health", isCompleted = true, priority = "High"),
            Task(title = "Review project architecture roadmap", category = "Work", isCompleted = false, priority = "High"),
            Task(title = "Read 30 pages of a book", category = "Learning", isCompleted = false, priority = "Medium")
        )
    )
    val tasks: StateFlow<List<Task>> = _tasks.asStateFlow()

    private val _journals = MutableStateFlow<List<JournalEntry>>(
        listOf(
            JournalEntry(
                date = "Today",
                mood = "Productive",
                content = "Started the day strong with deep work and clear goal setting.",
                aiSummary = "High focus morning session established great momentum."
            )
        )
    )
    val journals: StateFlow<List<JournalEntry>> = _journals.asStateFlow()

    // --- AI States ---
    private val _aiInsightState = MutableStateFlow<AiState>(AiState.Idle)
    val aiInsightState: StateFlow<AiState> = _aiInsightState.asStateFlow()

    private val _aiBreakdownState = MutableStateFlow<AiState>(AiState.Idle)
    val aiBreakdownState: StateFlow<AiState> = _aiBreakdownState.asStateFlow()

    private val _aiJournalState = MutableStateFlow<AiState>(AiState.Idle)
    val aiJournalState: StateFlow<AiState> = _aiJournalState.asStateFlow()

    // --- Chat State ---
    private val _chatMessages = MutableStateFlow<List<ChatMessage>>(
        listOf(
            ChatMessage(sender = "model", text = "Hello! I am your AuraLife AI companion. How can I help you optimize your day or achieve your goals?")
        )
    )
    val chatMessages: StateFlow<List<ChatMessage>> = _chatMessages.asStateFlow()

    private val _chatState = MutableStateFlow<AiState>(AiState.Idle)
    val chatState: StateFlow<AiState> = _chatState.asStateFlow()

    // --- Gemini Models (Lazy Initialization) ---
    private fun createModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private val primaryModel by lazy {
        createModel("gemini-4-hydrogen", ThinkingLevel.LOW)
    }

    private val fallbackModel by lazy {
        createModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL)
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) return true
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) throw e
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackModel) }
    }

    // --- Task Actions ---
    fun addTask(title: String, category: String, priority: String) {
        val newTask = Task(title = title, category = category, priority = priority)
        _tasks.value = _tasks.value + newTask
    }

    fun toggleTask(taskId: String) {
        _tasks.value = _tasks.value.map { task ->
            if (task.id == taskId) task.copy(isCompleted = !task.isCompleted) else task
        }
    }

    fun deleteTask(taskId: String) {
        _tasks.value = _tasks.value.filter { it.id != taskId }
    }

    // --- Journal Actions ---
    fun addJournal(date: String, mood: String, content: String, aiSummary: String) {
        val newEntry = JournalEntry(date = date, mood = mood, content = content, aiSummary = aiSummary)
        _journals.value = listOf(newEntry) + _journals.value
    }

    // --- AI Features ---

    fun generateProductivityInsight() {
        viewModelScope.launch {
            _aiInsightState.value = AiState.Loading
            try {
                val taskListText = _tasks.value.joinToString("\n") { "- [${if (it.isCompleted) "X" else " "}] ${it.title} (${it.category})" }
                val prompt = "Based on these tasks:\n$taskListText\nProvide 2-3 inspiring, concise productivity insights or motivation to help crush the day."
                
                val resultText = runWithFallback { model ->
                    val response = model.generateContent(prompt)
                    response.text ?: "Stay focused and maintain your momentum!"
                }
                _aiInsightState.value = AiState.Success(resultText)
            } catch (e: Exception) {
                Log.e(TAG, "AI Insight generation failed", e)
                _aiInsightState.value = AiState.Error(e.localizedMessage ?: "Failed to generate insight.")
            }
        }
    }

    fun generateTaskBreakdown(goalTitle: String, onSubtasksGenerated: (List<String>) -> Unit) {
        viewModelScope.launch {
            _aiBreakdownState.value = AiState.Loading
            try {
                val prompt = "Break down this goal/task into 3 to 5 clear actionable subtasks. Return ONLY the subtask titles, each on a new line starting with a dash (-):\n$goalTitle"
                val resultText = runWithFallback { model ->
                    model.generateContent(prompt).text ?: "- Step 1\n- Step 2\n- Step 3"
                }
                _aiBreakdownState.value = AiState.Success(resultText)
                val subtasks = resultText.lines()
                    .filter { it.trim().startsWith("-") }
                    .map { it.removePrefix("-").trim() }
                if (subtasks.isNotEmpty()) {
                    onSubtasksGenerated(subtasks)
                }
            } catch (e: Exception) {
                Log.e(TAG, "AI Breakdown failed", e)
                _aiBreakdownState.value = AiState.Error(e.localizedMessage ?: "Failed to break down task.")
            }
        }
    }

    fun summarizeJournal(content: String, onSummarized: (String) -> Unit) {
        viewModelScope.launch {
            _aiJournalState.value = AiState.Loading
            try {
                val prompt = "Summarize this journal entry in one uplifting sentence with a key wellness takeaway:\n$content"
                val summary = runWithFallback { model ->
                    model.generateContent(prompt).text ?: "A meaningful reflection for personal growth."
                }
                _aiJournalState.value = AiState.Success(summary)
                onSummarized(summary)
            } catch (e: Exception) {
                Log.e(TAG, "AI Journal summary failed", e)
                _aiJournalState.value = AiState.Error(e.localizedMessage ?: "Failed to summarize journal.")
            }
        }
    }

    fun sendChatMessage(userText: String) {
        if (userText.isBlank()) return
        viewModelScope.launch {
            val userMsg = ChatMessage(sender = "user", text = userText)
            _chatMessages.value = _chatMessages.value + userMsg
            _chatState.value = AiState.Loading

            try {
                val replyText = runWithFallback { model ->
                    val chat = model.startChat()
                    val historyMessages = _chatMessages.value.dropLast(1)
                    for (m in historyMessages) {
                        chat.sendMessage(m.text)
                    }
                    val response = chat.sendMessage(userText)
                    response.text ?: "I am here to support your productivity and wellness journey!"
                }

                val modelMsg = ChatMessage(sender = "model", text = replyText)
                _chatMessages.value = _chatMessages.value + modelMsg
                _chatState.value = AiState.Success(replyText)
            } catch (e: Exception) {
                Log.e(TAG, "AI chat failed", e)
                _chatState.value = AiState.Error(e.localizedMessage ?: "Chat failed.")
                val errorMsg = ChatMessage(sender = "model", text = "Sorry, I encountered an error connecting to AI services. Please try again.")
                _chatMessages.value = _chatMessages.value + errorMsg
            }
        }
    }
}
