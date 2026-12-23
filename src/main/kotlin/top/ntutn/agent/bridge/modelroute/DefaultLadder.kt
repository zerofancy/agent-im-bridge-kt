package top.ntutn.agent.bridge.modelroute

/**
 * 默认梯子：按能力递减排列，index 0 最强。
 *
 * `providerModelId` 必须与 Traex `model/list` 返回的 `id` 完全一致，才能用于
 * `turn/start` 的 `model` 覆盖；`contextWindow` 取同一接口的 `contextWindow`。
 * 窗口不随能力单调，[ModelRouter] 在每次切换前单独校验目标窗口是否装得下当前上下文。
 *
 * 清单来源：2026-12-16 本机 Traex 0.219.0 的 `model/list`，顺序由维护者指定。
 * 不纳入可选范围：`DeepSeek-V4-Pro`、`gpt-5.6-sol/terra/luna`、
 * `Seed-Dogfooding-2.0`、`Doubao-Seed-Code`、`aime_pc_llm_proxy_plugin`。
 */
object DefaultLadder {

    val tiers: List<ModelTier> =
        listOf(
            ModelTier(
                "gpt-6.2-astra",
                "GPT-6.2-Astra",
                contextWindow = 272_000,
                providerModelId = "gpt-6.2-astra",
            ),
            ModelTier(
                "gpt-6.2-sol",
                "GPT-6.2-Sol",
                contextWindow = 475_000,
                providerModelId = "gpt-6.2-sol",
            ),
            ModelTier(
                "gpt-6-astra",
                "GPT-6-Astra",
                contextWindow = 272_000,
                providerModelId = "gpt-6-astra",
            ),
            ModelTier(
                "gpt-6.1-sol",
                "GPT-6.1-Sol",
                contextWindow = 475_000,
                providerModelId = "gpt-6.1-sol",
            ),
            ModelTier(
                "deepseek-v4.1-flash-1214",
                "DeepSeek-V4.1-Flash-1214",
                contextWindow = 200_000,
                providerModelId = "deepseek-v4.1-flash-1214",
            ),
            ModelTier(
                "deepseek-v4.1-flash",
                "DeepSeek-V4.1-Flash",
                contextWindow = 200_000,
                providerModelId = "deepseek-v4.1-flash",
            ),
            ModelTier(
                "glm-5.4",
                "GLM-5.4",
                contextWindow = 200_000,
                providerModelId = "glm-5.4",
            ),
            ModelTier(
                "Doubao-Seed-Evolving",
                "Seed-Evolving",
                contextWindow = 1_000_000,
                providerModelId = "Doubao-Seed-Evolving",
            ),
            ModelTier(
                "Doubao-Seed-Code-UltraFast",
                "Seed-Code-UltraFast",
                contextWindow = 256_000,
                providerModelId = "Doubao-Seed-Code-UltraFast",
            ),
            ModelTier(
                "Doubao-Seed-2.1-Pro",
                "Seed-2.1-Pro",
                contextWindow = 200_000,
                providerModelId = "Doubao-Seed-2.1-Pro",
            ),
            ModelTier(
                "Doubao-Seed-2.1-Turbo",
                "Seed-2.1-Turbo",
                contextWindow = 200_000,
                providerModelId = "Doubao-Seed-2.1-Turbo",
            ),
        )

    fun ladder(): ModelLadder = ModelLadder(tiers)
}
