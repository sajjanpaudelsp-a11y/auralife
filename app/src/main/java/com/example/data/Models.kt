package com.example.data

data class Task(
    val id: String = java.util.UUID.randomUUID().toString(),
    val title: String,
    val category: String = "Personal",
    val isCompleted: Boolean = false,
    val priority: String = "Medium"
)

data class JournalEntry(
    val id: String = java.util.UUID.randomUUID().toString(),
    val date: String,
    val mood: String,
    val content: String,
    val aiSummary: String = ""
)

data class ChatMessage(
    val id: String = java.util.UUID.randomUUID().toString(),
    val sender: String, // "user" or "model"
    val text: String
)
