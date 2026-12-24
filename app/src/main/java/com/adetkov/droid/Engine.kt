package com.adetkov.droid

import androidx.annotation.StringRes

/**
 * A model choice: [alias] is passed to the engine as `--model` ("" lets the engine choose). Its words are string
 * resources ([labelRes], [detailRes]), made into [label] and [detail] when shown; a model with no [labelRes] (one typed
 * in) is shown by its alias.
 */
class Model(val alias: String, @StringRes val labelRes: Int, @StringRes val detailRes: Int) {
    val label: String get() = if (labelRes == 0) alias else str(labelRes)
    val detail: String get() = str(detailRes)
}

/**
 * An agent engine Droid can run. Every engine runs inside phone-agent and speaks Claude Code's stream-json to the app
 * (Codex and OpenCode through the droid-engine adapter), so the rest of the app doesn't care which one it is.
 * [sessionId] is what the engine's session ids look like; [custom]: the model is free text (provider/model names change
 * too often to list), with [models] as shortcuts.
 */
enum class Engine(val id: String, val label: String, val models: List<Model>, val sessionId: Regex, val custom: Boolean = false) {
    CLAUDE("claude", "Claude Code", listOf(
        // Named for what they're like; the model's own name follows, for those who know it
        Model("", R.string.setup_model_default, R.string.setup_model_claude_default),
        Model("opus", R.string.setup_model_smartest, R.string.setup_model_opus),
        Model("sonnet", R.string.setup_model_balanced, R.string.setup_model_sonnet),
        Model("haiku", R.string.setup_model_fastest, R.string.setup_model_haiku),
    ), Regex("[0-9a-fA-F-]{36}")),
    CODEX("codex", "Codex", listOf(Model("", R.string.setup_model_default, R.string.setup_model_codex_default)),
        Regex("[0-9a-fA-F-]{36}"), custom = true),
    OPENCODE("opencode", "OpenCode", listOf(Model("", R.string.setup_model_default, R.string.setup_model_opencode_default)),
        Regex("ses_[A-Za-z0-9]{10,40}"), custom = true);  // its default is picked each run (droid-engine)

    /** The model entry for [alias]; an unlisted alias of a [custom] engine is shown as itself. */
    fun model(alias: String): Model = models.firstOrNull { it.alias == alias } ?: if (custom && alias.matches(MODEL_NAME)) Model(alias, 0, R.string.setup_model_custom) else models[0]

    fun validModel(alias: String) = alias.isEmpty() || models.any { it.alias == alias } || (custom && alias.matches(MODEL_NAME))

    companion object {
        /** Model ids as engines write them: `opus`, `gpt-5.1-codex`, `anthropic/claude-sonnet-4-5`, `ollama/qwen3:30b`. */
        val MODEL_NAME = Regex("[A-Za-z0-9._:/@+-]{1,80}")
        fun of(id: String?) = entries.firstOrNull { it.id == id } ?: CLAUDE
    }
}
