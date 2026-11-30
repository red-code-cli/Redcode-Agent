package ai.opencode.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
        "bailing", "baseten", "berget", "cerebras", "chutes", "cloudferro-sherlock", "cloudflare-ai-gateway", "cloudflare-workers-ai",
        "cohere", "cortecs", "deepinfra", "deepseek", "digitalocean", "evroc", "fastrouter", "fireworks-ai", "firmware", "friendli",
        "github-copilot", "github-models", "gitlab", "google-vertex-anthropic", "google-vertex", "google", "groq", "helicone",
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

    /** Official cached connector SVG icons in `assets/connector-icons`. */
    val connectors: Set<String> = setOf(
        "activepieces", "adobe", "airtable", "anthropic", "asana", "aws", "azure", "azure_devops", "backblaze", "basecamp",
        "behance", "bitbucket", "box", "brevo", "brex", "calcom", "calendly", "canva", "chargebee", "clickup",
        "cloudflare", "cohere", "confluence", "datadog", "digitalocean", "discord", "docker_hub", "docusign", "dribbble", "dropbox",
        "dropbox_sign", "dynamics_365", "excel", "expensify", "facebook", "figjam", "figma", "firebase", "framer", "freshdesk",
        "freshsales", "github", "gitlab", "gmail", "google", "google_ads", "google_analytics", "google_calendar", "google_cloud", "google_contacts",
        "google_docs", "google_drive", "google_gemini", "google_maps", "google_meet", "google_photos", "google_search_console", "google_sheets", "google_tasks", "grafana",
        "groq", "heroku", "hubspot", "hubspot_conversations", "huggingface", "ifttt", "instagram", "intercom", "invision", "jfrog",
        "jira", "klaviyo", "langsmith", "linear", "linkedin", "mailchimp", "make", "mastodon", "microsoft", "microsoft_365",
        "microsoft_calendar", "microsoft_graph", "microsoft_teams", "miro", "mistral_ai", "monday", "mongodb_atlas", "n8n", "neon", "netlify",
        "new_relic", "notion", "npm", "onedrive", "openai", "outlook", "pabbly_connect", "paddle", "paypal", "perplexity",
        "pinecone", "pinterest", "pipedrive", "plaid", "planetscale", "powerpoint", "pypi", "qdrant", "quickbooks", "railway",
        "ramp", "razorpay", "reddit", "render", "replicate", "replit", "salesforce", "sendgrid", "sentry", "sharepoint",
        "shopify", "slack", "snapchat", "sonarcloud", "sourcegraph", "stack_overflow", "stripe", "supabase", "telegram", "threads",
        "tiktok", "todoist", "together_ai", "trello", "twilio", "twitch", "vercel", "weaviate", "webflow", "weights_and_biases",
        "wise", "woocommerce", "word", "workato", "x_twitter", "xero", "youtube", "zapier", "zendesk", "zoho_crm", "zoom",
    )

    fun exists(asset: String): Boolean = path(asset) != null

    /** The `file:///android_asset/…` URI for an asset name, or null when none is bundled. */
    fun path(asset: String): String? = when {
        asset.startsWith("provider-") -> asset.removePrefix("provider-").takeIf { it in ProviderIcon.available }
            ?.let { "file:///android_asset/provider-icons/$it.svg" }
        asset.startsWith("mcp-") -> asset.removePrefix("mcp-").takeIf { it in mcp }
            ?.let { "file:///android_asset/mcp-icons/$it.svg" }
        asset.startsWith("connector-") -> asset.removePrefix("connector-").takeIf { it in connectors }
            ?.let { "file:///android_asset/connector-icons/$it.svg" }
        else -> null
    }
}

/**
 * Draws a cached connector brand icon preserving its original brand SVG colors on a crisp badge
 * surface, falling back cleanly to a branded monogram tile when no SVG asset is bundled.
 */
@Composable
fun ConnectorBrandTile(
    connectorId: String,
    displayName: String,
    brandColorHex: Long,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
) {
    val assetUri = remember(connectorId) { BrandAssets.path("connector-$connectorId") }
    val shape = RoundedCornerShape(size * 0.26f)
    val colors = OpenCodeTheme.colors
    if (assetUri != null) {
        val context = LocalContext.current
        val request = remember(assetUri) {
            ImageRequest.Builder(context)
                .data(assetUri)
                .decoderFactory(SvgDecoder.Factory())
                .build()
        }
        val badgeFill = if (colors.isDark) Color(0xFFF6F7F9) else Color.White
        val borderColor = if (colors.isDark) Color.White.copy(alpha = 0.14f) else colors.border
        Box(
            modifier = modifier
                .size(size)
                .clearAndSetSemantics {}
                .background(badgeFill, shape)
                .border(0.75.dp, borderColor, shape)
                .padding(size * 0.2f),
            contentAlignment = Alignment.Center,
        ) {
            AsyncImage(
                model = request,
                contentDescription = null,
                modifier = Modifier.size(size * 0.6f),
                contentScale = ContentScale.Fit,
            )
        }
    } else {
        val accent = Color(0xFF000000L or (brandColorHex and 0xFFFFFFL))
        val monogram = remember(displayName) {
            val words = displayName.split(' ', '-', '_', '.', '/').filter { it.isNotEmpty() }
            if (words.size >= 2) words.take(2).joinToString("") { it.first().uppercaseChar().toString() }
            else displayName.take(2).uppercase()
        }
        val luminance = (0.2126f * accent.red + 0.7152f * accent.green + 0.0722f * accent.blue)
        val fg = if (luminance > 0.72f) Color(0xFF111111) else Color.White
        Box(
            modifier = modifier
                .size(size)
                .clearAndSetSemantics {}
                .background(
                    Brush.verticalGradient(listOf(accent.copy(alpha = 0.92f), accent)),
                    shape,
                )
                .border(0.5.dp, Color.Black.copy(alpha = 0.12f), shape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = monogram,
                color = fg,
                fontSize = (size.value * 0.36f).sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
            )
        }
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
