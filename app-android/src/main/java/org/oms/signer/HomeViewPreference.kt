package org.oms.signer

import android.content.Context
import androidx.core.content.edit

internal enum class HomeViewMode(val storedValue: String) { Deck("deck"), List("list") }

internal class HomeViewPreference(context: Context) {
    private val preferences = context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)

    var mode: HomeViewMode
        get() = if (preferences.getString("home_view_mode", null) == HomeViewMode.List.storedValue) {
            HomeViewMode.List
        } else HomeViewMode.Deck
        set(value) {
            preferences.edit { putString("home_view_mode", value.storedValue) }
        }
}
