package com.example.data.model

data class FavoriteCategory(
    val id: String,
    val playlistId: String,
    val playlistName: String,
    val categoryName: String,
    val isAllChannels: Boolean,
    val channelCount: Int,
    val createdAt: Long,
    val displayName: String? = null,
    val colorKey: String? = null
) {
    fun effectiveName(allLabel: String): String {
        val custom = displayName?.trim()
        return if (!custom.isNullOrEmpty()) custom else if (isAllChannels) allLabel else categoryName
    }
}
