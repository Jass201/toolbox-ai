package com.toolboxai.app.data.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.toolboxai.app.ui.theme.ThemeMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore by preferencesDataStore("settings")

enum class AiProviderKind { GATEWAY, ANTHROPIC_DIRECT, NONE }

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val language: String = "system",
    val defaultFolderUri: String? = null,
    val defaultImageFormat: String = "jpg",
    val defaultDocFormat: String = "pdf",
    // AI
    val aiProvider: AiProviderKind = AiProviderKind.NONE,
    val gatewayUrl: String = "",
    val aiModel: String = "claude-sonnet-5-5",
    val preferLocal: Boolean = true,
    val askBeforeUpload: Boolean = true,
    val keepHistory: Boolean = true,
    val retentionDays: Int = 90,
    // Tools
    val maxFileMb: Int = 200,
    val maxBatch: Int = 100,
    val opTimeoutSec: Int = 600,
    // Builder
    val builderUrl: String = "",
    val defaultPackagePrefix: String = "com.example",
    val defaultTemplate: String = "compose-single-activity",
    val lastCleanup: Long = 0,
    // Updates
    val checkUpdates: Boolean = true,
)

@Singleton
class SettingsRepository @Inject constructor(@ApplicationContext private val ctx: Context) {
    private object K {
        val theme = stringPreferencesKey("theme")
        val dynamic = booleanPreferencesKey("dynamic")
        val language = stringPreferencesKey("language")
        val folder = stringPreferencesKey("default_folder")
        val imgFmt = stringPreferencesKey("img_fmt")
        val docFmt = stringPreferencesKey("doc_fmt")
        val provider = stringPreferencesKey("ai_provider")
        val gateway = stringPreferencesKey("gateway_url")
        val model = stringPreferencesKey("ai_model")
        val preferLocal = booleanPreferencesKey("prefer_local")
        val askUpload = booleanPreferencesKey("ask_upload")
        val history = booleanPreferencesKey("keep_history")
        val retention = intPreferencesKey("retention_days")
        val maxMb = intPreferencesKey("max_mb")
        val maxBatch = intPreferencesKey("max_batch")
        val timeout = intPreferencesKey("timeout")
        val builder = stringPreferencesKey("builder_url")
        val pkg = stringPreferencesKey("pkg_prefix")
        val template = stringPreferencesKey("template")
        val cleanup = longPreferencesKey("last_cleanup")
        val checkUpdates = booleanPreferencesKey("check_updates")
    }

    val settings: Flow<AppSettings> = ctx.dataStore.data.map { p ->
        AppSettings(
            themeMode = p[K.theme]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.SYSTEM,
            dynamicColor = p[K.dynamic] ?: true,
            language = p[K.language] ?: "system",
            defaultFolderUri = p[K.folder],
            defaultImageFormat = p[K.imgFmt] ?: "jpg",
            defaultDocFormat = p[K.docFmt] ?: "pdf",
            aiProvider = p[K.provider]?.let { runCatching { AiProviderKind.valueOf(it) }.getOrNull() } ?: AiProviderKind.NONE,
            gatewayUrl = p[K.gateway] ?: "",
            aiModel = p[K.model] ?: "claude-sonnet-5-5",
            preferLocal = p[K.preferLocal] ?: true,
            askBeforeUpload = p[K.askUpload] ?: true,
            keepHistory = p[K.history] ?: true,
            retentionDays = p[K.retention] ?: 90,
            maxFileMb = p[K.maxMb] ?: 200,
            maxBatch = p[K.maxBatch] ?: 100,
            opTimeoutSec = p[K.timeout] ?: 600,
            builderUrl = p[K.builder] ?: "",
            defaultPackagePrefix = p[K.pkg] ?: "com.example",
            defaultTemplate = p[K.template] ?: "compose-single-activity",
            lastCleanup = p[K.cleanup] ?: 0,
            checkUpdates = p[K.checkUpdates] ?: true,
        )
    }

    suspend fun current(): AppSettings = settings.first()

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        val n = transform(current())
        ctx.dataStore.edit { p ->
            p[K.theme] = n.themeMode.name
            p[K.dynamic] = n.dynamicColor
            p[K.language] = n.language
            if (n.defaultFolderUri != null) p[K.folder] = n.defaultFolderUri else p.remove(K.folder)
            p[K.imgFmt] = n.defaultImageFormat
            p[K.docFmt] = n.defaultDocFormat
            p[K.provider] = n.aiProvider.name
            p[K.gateway] = n.gatewayUrl.trim()
            p[K.model] = n.aiModel.trim()
            p[K.preferLocal] = n.preferLocal
            p[K.askUpload] = n.askBeforeUpload
            p[K.history] = n.keepHistory
            p[K.retention] = n.retentionDays
            p[K.maxMb] = n.maxFileMb
            p[K.maxBatch] = n.maxBatch
            p[K.timeout] = n.opTimeoutSec
            p[K.builder] = n.builderUrl.trim()
            p[K.pkg] = n.defaultPackagePrefix.trim()
            p[K.template] = n.defaultTemplate
            p[K.cleanup] = n.lastCleanup
            p[K.checkUpdates] = n.checkUpdates
        }
    }
}
