package io.github.molnarandris.margin.data

import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "margin_prefs")

class PreferencesRepository(private val context: Context) {

    private val penColorKey = stringPreferencesKey("pen_color")
    private val penThicknessKey = stringPreferencesKey("pen_thickness")
    private val keepScreenOnKey = booleanPreferencesKey("keep_screen_on")
    private val userNameKey = stringPreferencesKey("user_name")
    private val lastOpenedUriKey = stringPreferencesKey("last_opened_uri")
    private fun lastPageKey(uri: Uri) = intPreferencesKey("last_page_${uri.toString().hashCode()}")

    suspend fun savePenColor(name: String) {
        context.dataStore.edit { it[penColorKey] = name }
    }

    suspend fun getPenColor(): String? = context.dataStore.data.map { it[penColorKey] }.first()

    suspend fun savePenThickness(name: String) {
        context.dataStore.edit { it[penThicknessKey] = name }
    }

    suspend fun getPenThickness(): String? = context.dataStore.data.map { it[penThicknessKey] }.first()

    suspend fun saveLastPage(uri: Uri, page: Int) {
        context.dataStore.edit { it[lastPageKey(uri)] = page }
    }

    suspend fun getLastPage(uri: Uri): Int? = context.dataStore.data.map { it[lastPageKey(uri)] }.first()

    val keepScreenOn: Flow<Boolean> = context.dataStore.data.map { it[keepScreenOnKey] ?: false }

    suspend fun saveKeepScreenOn(value: Boolean) {
        context.dataStore.edit { it[keepScreenOnKey] = value }
    }

    suspend fun getLastOpenedUri(): Uri? =
        context.dataStore.data.map { it[lastOpenedUriKey] }.first()?.let(Uri::parse)

    suspend fun saveLastOpenedUri(uri: Uri?) {
        context.dataStore.edit {
            if (uri == null) it.remove(lastOpenedUriKey) else it[lastOpenedUriKey] = uri.toString()
        }
    }

    suspend fun getUserName(): String = context.dataStore.data.map { it[userNameKey] ?: "" }.first()

    val userName: Flow<String> = context.dataStore.data.map { it[userNameKey] ?: "" }

    suspend fun saveUserName(value: String) {
        context.dataStore.edit { it[userNameKey] = value }
    }
}
