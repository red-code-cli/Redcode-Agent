package ai.opencode.core.ui

import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.svg.SvgDecoder

/**
 * A provider's logo, tinted like text. Decorative. [canonical] stands in when its own ID has no
 * icon.
 */
@Composable
fun ProviderIcon(providerID: String, modifier: Modifier = Modifier, canonical: String? = null, tint: Color = Color.Unspecified) {
    val name = remember(providerID, canonical) { ProviderIcon.assetName(providerID, canonical) }
    TemplateAssetImage(name, modifier, tint)
}

object ProviderIcon {
    /**
     * The provider's icon, else its canonical's, else a Console connection's upstream, else the
     * placeholder. Returns `provider-<id>`.
     */
    fun assetName(providerID: String, canonical: String?): String {
        val candidates = listOfNotNull(providerID, canonical, if (providerID.startsWith("console-")) providerID.drop(8) else null)
        return candidates.map { "provider-$it" }.firstOrNull(BrandAssets::exists) ?: "provider-synthetic"
    }

    /** The icons in `assets/provider-icons`. */
    val available: Set<String> = setOf(
        "302ai", "abacus", "aihubmix", "alibaba-cn", "alibaba", "amazon-bedrock", "anthropic", "azure-cognitive-services", "azure",
        "bailing", "baseten", "berget", "cerebras", "chutes", "claude-agent", "cloudferro-sherlock", "cloudflare-ai-gateway", "cloudflare-workers-ai",
        "cohere", "cortecs", "deepinfra", "deepseek", "digitalocean", "evroc", "fastrouter", "fireworks-ai", "firmware", "friendli",
        "github-copilot", "github-models", "gitlab", "google-ai-plan", "google-vertex-anthropic", "google-vertex", "google", "groq", "helicone",
        "huggingface", "iflowcn", "inception", "inference", "io-net", "jiekou", "kilo", "kimi-for-coding", "kuae-cloud-coding-plan",
        "llama", "lmstudio", "lucidquery", "meganova", "minimax-cn-coding-plan", "minimax-cn", "minimax-coding-plan", "minimax",
        "mistral", "moark", "modelscope", "moonshotai-cn", "moonshotai", "morph", "nano-gpt", "nebius", "nova", "novita-ai", "nvidia",
        "ollama-cloud", "openai", "opencode-go", "opencode", "openrouter", "ovhcloud", "perplexity", "poe", "privatemode-ai",
        "qihang-ai", "qiniu-ai", "requesty", "sap-ai-core", "scaleway", "siliconflow-cn", "siliconflow", "stackit", "stepfun",
        "submodel", "synthetic", "togetherai", "upstage", "v0", "venice", "vercel", "vivgrid", "vultr", "wandb", "xai", "xiaomi",
        "zai-coding-plan", "zai", "zenmux", "zhipuai-coding-plan", "zhipuai",
    )
}

/**
 * Bundled provider and MCP artwork, by asset name, under `assets/provider-icons` and
 * `assets/mcp-icons`.
 */
object BrandAssets {
    /** The `mcp-*` marks in `assets/mcp-icons`. */
    val mcp: Set<String> = setOf(
        "atlassian", "cloudflare", "docker", "figma", "github", "googlechrome", "linear", "notion", "playwright",
        "postgresql", "sentry", "slack", "stripe", "supabase",
    )

    fun exists(asset: String): Boolean = path(asset) != null

    /** The `file:///android_asset/…` URI for an asset name, or null when none is bundled. */
    fun path(asset: String): String? = when {
        asset.startsWith("provider-") -> asset.removePrefix("provider-").takeIf { it in ProviderIcon.available }
            ?.let { "file:///android_asset/provider-icons/$it.svg" }
        asset.startsWith("mcp-") -> asset.removePrefix("mcp-").takeIf { it in mcp }
            ?.let { "file:///android_asset/mcp-icons/$it.svg" }
        else -> null
    }
}

/**
 * A bundled asset drawn as a template image: its shape in [tint], or [LocalContentColor] when
 * unspecified. Decorative.
 */
@Composable
fun TemplateAssetImage(asset: String, modifier: Modifier = Modifier, tint: Color = Color.Unspecified) {
    val context = LocalContext.current
    val color = if (tint.isSpecified) tint else LocalContentColor.current
    val request = remember(asset) {
        ImageRequest.Builder(context)
            .data(BrandAssets.path(asset))
            .decoderFactory(SvgDecoder.Factory())
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = null,
        modifier = modifier.clearAndSetSemantics {},
        contentScale = ContentScale.Fit,
        colorFilter = ColorFilter.tint(color),
    )
}


/**
 * Bundled official provider brand logos under `assets/provider-logos/`.
 * Color SVGs preserve their original brand palettes (`isColor = true`);
 * monochrome SVGs adapt to the active light/dark theme tint.
 */
object BrandLogos {
    data class Spec(
        val key: String,
        val uri: String,
        val isColor: Boolean,
    )

    val colorLogos: Set<String> = setOf(
        "302ai", "ai21", "aihubmix", "alibaba-cn", "alibaba-coding-plan-cn", "alibaba-coding-plan", "alibaba-token-plan-cn", "alibaba-token-plan", "alibaba", "amazon-bedrock",
        "anthropic", "arcee", "azure", "cerebras", "cloudflare-ai-gateway", "cloudflare-workers-ai", "cohere", "crusoe", "deepinfra", "deepseek",
        "fireworks-ai", "gitlab", "google-vertex-anthropic", "google-vertex", "google", "huawei-maas", "huggingface", "kimi-code-plan-cn", "kimi-code-plan-global", "kimi-for-coding",
        "longcat", "meta", "minimax-cn-coding-plan", "minimax-cn", "minimax-coding-plan", "minimax", "mistral", "modelscope", "morph", "nova",
        "novita-ai", "nvidia", "perplexity-agent", "perplexity", "poe", "qiniu-ai", "sambanova", "sensenova", "siliconflow-cn", "siliconflow",
        "snowflake-cortex", "stepfun-ai-step-plan", "stepfun-ai", "stepfun-step-plan", "stepfun", "submodel", "tencent-coding-plan", "tencent-token-plan-intl", "tencent-token-plan", "tencent-tokenhub",
        "togetherai", "umans-ai-coding-plan", "umans-ai", "upstage", "volcengine-coding-plan", "volcengine", "zeldoc", "zhipuai-coding-plan", "zhipuai",
    )

    val monochromeLogos: Set<String> = setOf(
        "abacus", "abliteratedllm", "abliteration-ai", "above", "adaption", "adzuki", "agentrouter", "agnes", "ai-router", "aiand",
        "aigrow", "aimlapi", "ainetcafe", "aipg", "aistupidlevel", "aixy", "aki-io", "ambient", "amd", "anonrouter",
        "anyapi", "apiko", "atomic-chat", "augure", "auriko", "autarcho", "bailing", "baseten", "bee", "berget",
        "blueclaw", "bothub", "boundless", "bumo", "butler", "byteplus", "cedarllm", "cheapaimodel", "cheapest-token", "cheapllm",
        "chutes", "clarifai", "claudinio", "cline-pass", "cloudcode", "cloudferro-sherlock", "commandcode", "concentrate", "confidential-ai", "coralbricks",
        "cortecs", "crossmodel", "daoxe", "databricks", "decisionmodels", "digitalocean", "dinference", "dothoosh", "doubleword", "drun",
        "ebcloud", "echo", "edenai", "elevenlabs", "empiriolabs", "engy", "entrim", "evroc", "ezkielyna", "fastrouter",
        "fiftyx", "fortytwo", "freemodel", "frequency", "friendli", "frogbot", "gisoo", "github-copilot", "gmicloud", "graphn",
        "greenpt", "groq", "helicone", "hetzner", "hopper", "hostinger-router", "hpc-ai", "hubris", "humain", "hyper",
        "impossibl", "inception", "inceptron", "inco", "infer", "inferall", "inference-coop", "inference", "inferenceapis", "inferris",
        "infersia", "inferx", "infomaniak", "io-net", "isoquant", "iteracompute", "jad-ai", "jalapeno", "jiekou", "joingonka",
        "jzstoken", "keln", "kenari", "kilo", "kitani", "klavo", "klokintegration", "korouter", "kosmik", "kuae-cloud-coding-plan",
        "kunavo", "liquid", "lithosai", "llmgateway-providers", "llmgateway", "llmtech", "llmtr", "lmstudio", "logits", "lowrouter",
        "lucidquery", "lyceum", "lynkr", "mallard", "meganova", "melious", "meragpt", "merge-gateway", "mixlayer", "moark",
        "modal", "model-oracle-ai", "modelis", "modular", "moneo", "moonshotai-cn", "moonshotai", "munito-eu", "munito", "nan",
        "nano-gpt", "nearai", "nebius", "neon", "neosmith", "neuralwatt", "nodecode", "nokeep", "oathbreaker", "obscurify",
        "oci", "ofox", "ollama-cloud", "ollama", "openai", "opencode-go", "opencode", "openreason", "openrouter", "opper",
        "orcarouter", "outerlabs", "ovhcloud", "paraloncloud", "pareto", "pendra", "phala", "phase", "pioneer", "poolside",
        "powerspring", "primalabs", "prime", "privatemode-ai", "proxystacks", "qihang-ai", "qvac", "rayline", "reflection", "refuseless",
        "regolo-ai", "requesty", "routing-run", "ruapi", "runcrate", "runinfra", "sagg", "sakana", "salad-cloud", "sandbase",
        "sap-ai-core", "sarvam", "scaleway", "scnet-token-plan", "scx-ai", "sokkan", "sparrowcodes", "stackit", "standardcompute", "steadyrouter",
        "stepping-stone", "subconscious", "superbot-gg", "synthetic", "synthorai", "teamorouter", "teapot-router", "tensorx", "tenstorrent", "the-grid-ai",
        "therouter", "thinkingmachines", "tinfoil", "toapis", "tokengo", "tokenify", "tokenlab", "tokenrouter", "tokenwatt", "trustedrouter",
        "trustedtokens", "turion", "typesafe", "unbiased", "uncensuredai", "unorouter", "unrestricted", "uplinkswitch", "vancine", "venice",
        "vercel", "verda", "vispark", "vivgrid", "vultr", "wafer.ai", "wallaby", "wally", "wandb", "watsonx",
        "watt", "xai", "xiaomi-token-plan-ams", "xiaomi-token-plan-cn", "xiaomi-token-plan-sgp", "xiaomi", "xpersona", "xxapi", "zai-coding-plan", "zai",
        "zenifra", "zenmux", "zerogpu", "zro",
    )

    private val aliases: Map<String, String> = mapOf(
        "claude" to "anthropic",
        "claude-cli" to "anthropic",
        "gemini" to "google",
        "vertex" to "google-vertex",
        "vertexai" to "google-vertex",
        "aws-bedrock" to "amazon-bedrock",
        "bedrock" to "amazon-bedrock",
        "azureai" to "azure-cognitive-services",
        "azure-openai" to "azure",
        "codex" to "openai",
        "openai-compatible" to "openai",
        "x-ai" to "xai",
        "grok" to "xai",
        "qwen" to "alibaba-coding-plan",
        "dashscope" to "alibaba",
        "bailian" to "alibaba",
        "kimi" to "kimi-for-coding",
        "moonshot" to "moonshotai",
        "zhipu" to "zhipuai",
        "cloudflare" to "cloudflare-workers-ai",
        "redcode" to "opencode",
    )

    fun resolve(providerID: String, canonical: String? = null): Spec? {
        val candidates = listOfNotNull(
            providerID.lowercase().takeIf { it.isNotBlank() },
            aliases[providerID.lowercase()],
            canonical?.lowercase()?.takeIf { it.isNotBlank() },
            canonical?.lowercase()?.let { aliases[it] },
            if (providerID.startsWith("console-")) providerID.drop(8).lowercase() else null,
        ).distinct()

        for (key in candidates) {
            if (key in colorLogos) {
                return Spec(key = key, uri = "file:///android_asset/provider-logos/$key.svg", isColor = true)
            }
            if (key in monochromeLogos) {
                return Spec(key = key, uri = "file:///android_asset/provider-logos/$key.svg", isColor = false)
            }
        }
        return null
    }
}

@Composable
fun BrandLogoImage(
    spec: BrandLogos.Spec?,
    modifier: Modifier = Modifier,
    monochromeTint: Color = OpenCodeTheme.colors.text,
    fallback: @Composable () -> Unit = {},
) {
    if (spec == null) {
        fallback()
        return
    }
    val context = LocalContext.current
    var loadFailed by remember(spec.uri) { mutableStateOf(false) }
    if (loadFailed) {
        fallback()
        return
    }
    val request = remember(spec.uri) {
        ImageRequest.Builder(context)
            .data(spec.uri)
            .decoderFactory(SvgDecoder.Factory())
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = null,
        modifier = modifier.clearAndSetSemantics {},
        contentScale = ContentScale.Fit,
        colorFilter = if (spec.isColor) null else ColorFilter.tint(monochromeTint),
        onError = { loadFailed = true },
    )
}
