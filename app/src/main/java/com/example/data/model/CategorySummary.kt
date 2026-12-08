package com.example.data.model

data class CategorySummary(
    val name: String,
    val count: Int,
    val isFavorite: Boolean = false
)
