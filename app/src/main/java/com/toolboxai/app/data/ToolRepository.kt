package com.toolboxai.app.data

import android.content.Context
import android.net.Uri
import com.toolboxai.app.data.db.JobDao
import com.toolboxai.app.data.db.JobEntity
import com.toolboxai.app.data.db.ToolDao
import com.toolboxai.app.data.db.ToolEntity
import com.toolboxai.app.data.db.ToolVersionEntity
import com.toolboxai.app.data.settings.SettingsRepository
import com.toolboxai.app.di.AppJson
import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.Limits
import com.toolboxai.app.engine.OperationRegistry
import com.toolboxai.app.engine.Value
import com.toolboxai.app.miniapp.BuiltinTools
import com.toolboxai.app.miniapp.MiniApp
import com.toolboxai.app.miniapp.MiniAppRuntime
import com.toolboxai.app.miniapp.ValidationResult
import com.toolboxai.app.miniapp.Validator
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import okhttp3.OkHttpClient
import javax.inject.Inject
import javax.inject.Singleton

/** JSON-safe representation of runtime values (for saved configs, job retry and background work). */
@Serializable
data class StoredValue(val t: String, val s: String? = null, val d: Double? = null, val b: Boolean? = null, val list: List<String>? = null,
                       val headers: List<String>? = null, val rows: List<List<String>>? = null, val values: List<Double>? = null)

object ValueCodec {
    fun encode(v: Value): StoredValue = when (v) {
        is Value.Text -> StoredValue("text", s = v.value)
        is Value.Number -> StoredValue("num", d = v.value)
        is Value.Bool -> StoredValue("bool", b = v.value)
        is Value.Files -> StoredValue("files", list = v.uris.map { it.toString() })
        is Value.Table -> StoredValue("table", headers = v.headers, rows = v.rows)
        is Value.Chart -> StoredValue("chart", list = v.labels, values = v.values)
    }
    fun decode(s: StoredValue): Value = when (s.t) {
        "num" -> Value.Number(s.d ?: 0.0)
        "bool" -> Value.Bool(s.b ?: false)
        "files" -> Value.Files(s.list.orEmpty().map { Uri.parse(it) })
        "table" -> Value.Table(s.headers.orEmpty(), s.rows.orEmpty())
        "chart" -> Value.Chart(s.list.orEmpty(), s.values.orEmpty())
        else -> Value.Text(s.s ?: "")
    }
    fun encodeMap(m: Map<String, Value>): String = AppJson.encodeToString(m.mapValues { encode(it.value) })
    fun decodeMap(json: String?): Map<String, Value> = json?.let { runCatching { AppJson.decodeFromString<Map<String, StoredValue>>(it).mapValues { e -> decode(e.value) } }.getOrNull() } ?: emptyMap()
}

@Singleton
class ToolRepository @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val dao: ToolDao,
    private val jobs: JobDao,
    val registry: OperationRegistry,
    private val settings: SettingsRepository,
    private val http: OkHttpClient,
) {
    val validator = Validator(registry)
    val runtime = MiniAppRuntime(ctx, registry, http)
    val builtins: List<MiniApp> by lazy { BuiltinTools.all(registry) }

    fun observeTools(): Flow<List<ToolEntity>> = dao.observeAll()
    fun observe(id: String) = dao.observe(id)

    suspend fun limits(): Limits = settings.current().let { s ->
        Limits(maxFileBytes = s.maxFileMb * 1024L * 1024, maxFiles = s.maxBatch, timeoutMs = s.opTimeoutSec * 1000L)
    }

    fun parse(json: String): MiniApp = AppJson.decodeFromString(MiniApp.serializer(), json)
    fun toJson(app: MiniApp, pretty: Boolean = false): String =
        if (pretty) kotlinx.serialization.json.Json { prettyPrint = true; encodeDefaults = false }.encodeToString(MiniApp.serializer(), app)
        else AppJson.encodeToString(MiniApp.serializer(), app)

    /** Loads a definition by id from saved tools, then built-ins. */
    suspend fun load(id: String): Pair<MiniApp, ToolEntity?>? {
        dao.get(id)?.let { e -> return runCatching { parse(e.definitionJson) }.getOrNull()?.let { it to e } }
        return builtins.firstOrNull { it.id == id }?.let { it to null }
    }

    fun validate(app: MiniApp): ValidationResult = validator.validate(app)

    /** Validates, keeps the previous version for rollback, and saves. Built-ins are copied under a new id. */
    suspend fun save(app: MiniApp, source: String, testStatus: String, granted: Set<Capability>? = null): Result<ToolEntity> {
        val v = validator.validate(app)
        if (!v.ok) return Result.failure(IllegalArgumentException(v.errors.joinToString("\n")))
        val existing = dao.get(app.id)
        existing?.let { dao.insertVersion(ToolVersionEntity(toolId = it.id, version = it.version, definitionJson = it.definitionJson)) }
        val entity = ToolEntity(
            id = app.id, name = app.name, description = app.description, category = app.category, icon = app.icon, version = app.version,
            definitionJson = toJson(app), isWorkflow = app.kind == "workflow", favorite = existing?.favorite ?: false,
            collection = existing?.collection, testStatus = testStatus, source = source, savedConfigJson = existing?.savedConfigJson,
            // permissions are re-approved whenever a new version asks for more than was granted
            grantedPermissions = (granted?.map { it.name } ?: existing?.grantedPermissions?.split(',')?.filter { it in app.permissions } ?: emptyList()).joinToString(","),
            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
        )
        dao.upsert(entity)
        return Result.success(entity)
    }

    suspend fun install(app: MiniApp): ToolEntity {
        val copy = app.copy(id = app.id.removePrefix("builtin.").removePrefix("template.").let { "my.$it" }.take(64))
        return save(copy, "builtin", if (app.tests.isNotEmpty()) "passed" else "manual",
            granted = app.permissions.mapNotNull { runCatching { Capability.valueOf(it) }.getOrNull() }.toSet()).getOrThrow()
    }

    suspend fun duplicate(id: String): ToolEntity? {
        val (app, _) = load(id) ?: return null
        var n = 2; var newId: String
        do { newId = "${app.id.take(58)}-copy$n"; n++ } while (dao.get(newId) != null)
        return save(app.copy(id = newId, name = "${app.name} (copy)"), "user", "manual").getOrNull()
    }

    suspend fun rename(id: String, name: String) { val (app, e) = load(id) ?: return; if (e != null) save(app.copy(name = name.take(60)), e.source, e.testStatus) }
    suspend fun setCollection(id: String, collection: String?) { dao.get(id)?.let { dao.upsert(it.copy(collection = collection?.ifBlank { null })) } }
    suspend fun delete(id: String) = dao.delete(id)
    suspend fun setFavorite(id: String, fav: Boolean) = dao.setFavorite(id, fav)
    suspend fun touch(id: String) = dao.touch(id)
    suspend fun versions(id: String) = dao.versions(id)
    suspend fun grant(id: String, caps: Set<Capability>) { dao.get(id)?.let { dao.upsert(it.copy(grantedPermissions = caps.joinToString(",") { c -> c.name })) } }
    suspend fun saveConfig(id: String, values: Map<String, Value>) { dao.get(id)?.let { dao.upsert(it.copy(savedConfigJson = ValueCodec.encodeMap(values))) } }

    suspend fun rollback(id: String, version: ToolVersionEntity): Result<ToolEntity> {
        val e = dao.get(id) ?: return Result.failure(IllegalStateException("Tool not found"))
        return save(parse(version.definitionJson), e.source, "manual")
    }

    /** Imported definitions are untrusted: validated, saved without any granted permissions. */
    suspend fun import(json: String): Result<ToolEntity> = runCatching { parse(json) }.fold(
        onSuccess = { app -> save(app.copy(id = app.id.let { if (it.startsWith("builtin.")) "imported.${it.removePrefix("builtin.")}" else it }), "imported", "untested", granted = emptySet()) },
        onFailure = { Result.failure(IllegalArgumentException("Not a valid TOOLBOX AI tool file: ${it.message}")) },
    )

    fun export(app: MiniApp): String = toJson(app, pretty = true)

    suspend fun recordJob(job: JobEntity) = jobs.upsert(job)
}
