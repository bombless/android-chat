package com.openclaw.androidchat.data

import android.content.Context
import kotlinx.serialization.json.Json

class ConfigRepository {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun loadConfig(context: Context): OpenClawConfig {
        val raw = context.assets.open("openclaw.json").bufferedReader().use { it.readText() }
        return json.decodeFromString(raw)
    }
}
