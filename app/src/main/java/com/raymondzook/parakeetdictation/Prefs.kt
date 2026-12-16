package com.raymondzook.parakeetdictation

import android.content.Context
import android.content.SharedPreferences

/** Tiny SharedPreferences wrapper. No history of dictated text is ever stored. */
object Prefs {
    private const val NAME = "parakeet_dictation"
    private const val KEY_HOTWORDS = "hotwords"
    private const val KEY_BUBBLE_X = "bubble_x"
    private const val KEY_BUBBLE_Y = "bubble_y"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun hotwords(context: Context): String =
        prefs(context).getString(KEY_HOTWORDS, "") ?: ""

    fun setHotwords(context: Context, value: String) {
        prefs(context).edit().putString(KEY_HOTWORDS, value).apply()
    }

    /** Hotword phrases, one per line, trimmed, blanks removed. */
    fun hotwordPhrases(context: Context): List<String> =
        hotwords(context).lines().map { it.trim() }.filter { it.isNotEmpty() }

    fun bubbleX(context: Context): Int = prefs(context).getInt(KEY_BUBBLE_X, 24)
    fun bubbleY(context: Context): Int = prefs(context).getInt(KEY_BUBBLE_Y, 600)

    fun setBubblePosition(context: Context, x: Int, y: Int) {
        prefs(context).edit().putInt(KEY_BUBBLE_X, x).putInt(KEY_BUBBLE_Y, y).apply()
    }
}
