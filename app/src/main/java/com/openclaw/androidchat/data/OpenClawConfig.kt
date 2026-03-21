package com.openclaw.androidchat.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class OpenClawConfig(
    val models: ModelsSection? = null
)

@Serializable
data class ModelsSection(
    val providers: Map<String, ProviderConfig> = emptyMap()
)

@Serializable
data class ProviderConfig(
    val baseUrl: String = "",
    val apiKey: String? = null,
    val api: String = "openai-completions",
    val auth: String? = null,
    val authHeader: Boolean? = null,
    val headers: Map<String, String> = emptyMap(),
    val models: List<ModelConfig> = emptyList()
)

@Serializable
data class ModelConfig(
    val id: String,
    val name: String = "",
    val input: List<String> = emptyList(),
    val maxTokens: Int? = null,
    @SerialName("contextWindow") val contextWindow: Int? = null
)

data class ModelOption(
    val providerId: String,
    val provider: ProviderConfig,
    val model: ModelConfig
) {
    val key: String = "$providerId/${model.id}"
    val displayName: String = "${providerId} / ${model.name.ifBlank { model.id }}"
    val supportsImage: Boolean = model.input.any { it.equals("image", ignoreCase = true) }
}

fun OpenClawConfig.flattenModelOptions(): List<ModelOption> {
    val providers = models?.providers.orEmpty()
    return providers
        .flatMap { (providerId, provider) ->
            provider.models.map { model ->
                ModelOption(
                    providerId = providerId,
                    provider = provider,
                    model = model
                )
            }
        }
        .sortedBy { it.displayName.lowercase() }
}
