package com.toolboxai.app.di

import android.content.Context
import androidx.room.Room
import com.toolboxai.app.data.db.AppDatabase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides @Singleton
    fun db(@ApplicationContext ctx: Context): AppDatabase =
        Room.databaseBuilder(ctx, AppDatabase::class.java, "toolbox.db").build()

    @Provides fun toolDao(db: AppDatabase) = db.tools()
    @Provides fun jobDao(db: AppDatabase) = db.jobs()
    @Provides fun chatDao(db: AppDatabase) = db.chat()
    @Provides fun fileDao(db: AppDatabase) = db.files()

    @Provides @Singleton
    fun json(): Json = AppJson

    @Provides @Singleton
    fun http(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()
}

val AppJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
    explicitNulls = false
    prettyPrint = false
}
