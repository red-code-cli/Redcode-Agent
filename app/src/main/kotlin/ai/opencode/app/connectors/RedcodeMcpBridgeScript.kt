package ai.opencode.app.connectors

/**
 * Stdlib-only Python 3 MCP JSON-RPC 2.0 stdio bridge deployed into the Ubuntu runtime for
 * connectors that use official REST/GraphQL APIs without a vendor-hosted remote MCP endpoint.
 * Each connector launches its own isolated process reading only its own secret file or env key.
 */
internal object RedcodeMcpBridgeScript {
    const val SCRIPT_GUEST_PATH = "/opt/redcode-mcp/redcode_mcp_bridge.py"
    const val SECRETS_GUEST_DIR = "/root/.local/share/opencode/redcode-secrets"

    val SOURCE: String = """#!/usr/bin/env python3
import argparse
import base64
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request

SECRETS_DIR = "$SECRETS_GUEST_DIR"


def load_secret(provider: str) -> dict:
    path = os.path.join(SECRETS_DIR, f"{provider}.json")
    if os.path.isfile(path):
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    env_prefix = "REDCODE_MCP_" + "".join(c if c.isalnum() else "_" for c in provider.upper())
    return {
        "accessToken": os.environ.get(f"{env_prefix}_TOKEN", ""),
        "secondarySecret": os.environ.get(f"{env_prefix}_SECONDARY", ""),
        "financialWritesConfirmed": os.environ.get(f"{env_prefix}_FIN_CONFIRMED", "false").lower() == "true",
    }


def sanitize(text: str, secret: dict) -> str:
    for k in ("accessToken", "secondarySecret", "refreshToken"):
        val = secret.get(k) or ""
        if val and val in text:
            text = text.replace(val, "***")
    return text


def http_json(url: str, method: str = "GET", headers: dict | None = None, body: dict | None = None, secret: dict | None = None):
    hdrs = {"User-Agent": "Redcode-MCP-Bridge/1.0", "Accept": "application/json"}
    if headers:
        hdrs.update(headers)
    data = None
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=25) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            try:
                return json.loads(raw)
            except Exception:
                return {"text": raw}
    except urllib.error.HTTPError as e:
        err_body = e.read().decode("utf-8", errors="replace") if e.fp else ""
        msg = f"HTTP {e.code}: {err_body[:500]}"
        raise RuntimeError(sanitize(msg, secret or {}))
    except Exception as e:
        raise RuntimeError(sanitize(str(e), secret or {}))


def build_auth_headers(provider: str, secret: dict) -> dict:
    token = (secret.get("accessToken") or "").strip()
    secondary = (secret.get("secondarySecret") or "").strip()
    auth_type = (secret.get("authType") or "").strip()
    if provider == "anthropic":
        return {"x-api-key": token, "anthropic-version": "2023-06-01"}
    if provider == "google_gemini":
        return {"x-goog-api-key": token}
    if provider == "google_maps" or (provider == "youtube" and auth_type == "ApiKey"):
        return {"X-Goog-Api-Key": token}
    if provider == "figjam":
        return {"X-Figma-Token": token}
    if provider == "discord":
        return {"Authorization": f"Bot {token}"}
    if provider == "datadog":
        return {"DD-API-KEY": token, "DD-APPLICATION-KEY": secondary}
    if provider == "new_relic":
        return {"Api-Key": token}
    if provider == "pinecone":
        return {"Api-Key": token}
    if provider == "qdrant":
        return {"api-key": token}
    if provider == "langsmith":
        return {"x-api-key": token}
    if provider == "brevo":
        return {"api-key": token}
    if provider == "n8n":
        return {"X-N8N-API-KEY": token}
    if provider == "shopify":
        return {"X-Shopify-Access-Token": token}
    if provider == "pipedrive":
        return {"x-api-token": token}
    if provider == "klaviyo":
        return {"Authorization": f"Klaviyo-API-Key {token}", "revision": "2024-10-15"}
    if provider in ("twilio", "razorpay", "backblaze", "chargebee", "freshdesk", "woocommerce", "azure_devops"):
        pair = f"{secondary}:{token}" if secondary else token
        encoded = base64.b64encode(pair.encode("utf-8")).decode("ascii")
        return {"Authorization": f"Basic {encoded}"}
    if token:
        return {"Authorization": f"Bearer {token}"}
    return {}


PROVIDER_TOOLS = {
    "github": [
        ("github_get_me", "Get authenticated GitHub user", {"type": "object", "properties": {}}),
        ("github_search_repos", "Search GitHub repositories", {"type": "object", "properties": {"query": {"type": "string"}}, "required": ["query"]}),
    ],
    "gitlab": [
        ("gitlab_list_projects", "List accessible GitLab projects", {"type": "object", "properties": {}}),
    ],
    "slack": [
        ("slack_list_channels", "List Slack channels", {"type": "object", "properties": {}}),
        ("slack_post_message", "Post a Slack message", {"type": "object", "properties": {"channel": {"type": "string"}, "text": {"type": "string"}}, "required": ["channel", "text"]}),
    ],
    "gmail": [
        ("gmail_list_messages", "Search Gmail messages", {"type": "object", "properties": {"q": {"type": "string"}}}),
    ],
    "google_drive": [
        ("drive_search_files", "Search Google Drive files", {"type": "object", "properties": {"q": {"type": "string"}}}),
    ],
    "google_docs": [
        ("docs_get_document", "Read a Google Doc by document ID", {"type": "object", "properties": {"document_id": {"type": "string"}}, "required": ["document_id"]}),
    ],
    "google_sheets": [
        ("sheets_get_values", "Read cell range from Google Sheets", {"type": "object", "properties": {"spreadsheet_id": {"type": "string"}, "range": {"type": "string"}}, "required": ["spreadsheet_id", "range"]}),
    ],
    "google_slides": [
        ("slides_get_presentation", "Get Google Slides presentation", {"type": "object", "properties": {"presentation_id": {"type": "string"}}, "required": ["presentation_id"]}),
    ],
    "google_calendar": [
        ("calendar_list_events", "List upcoming Google Calendar events", {"type": "object", "properties": {}}),
    ],
    "google_tasks": [
        ("tasks_list_tasklists", "List Google Tasks lists", {"type": "object", "properties": {}}),
    ],
    "google_contacts": [
        ("contacts_list", "List Google Contacts", {"type": "object", "properties": {}}),
    ],
    "google_forms": [
        ("forms_get_form", "Get Google Form metadata", {"type": "object", "properties": {"form_id": {"type": "string"}}, "required": ["form_id"]}),
    ],
    "youtube": [
        ("youtube_my_channels", "Get authenticated YouTube channel details", {"type": "object", "properties": {}}),
    ],
    "openai": [
        ("openai_list_models", "List available OpenAI models", {"type": "object", "properties": {}}),
    ],
    "anthropic": [
        ("anthropic_list_models", "List Anthropic Claude models", {"type": "object", "properties": {}}),
    ],
    "google_gemini": [
        ("gemini_list_models", "List Google Gemini models", {"type": "object", "properties": {}}),
    ],
    "hubspot": [
        ("hubspot_list_contacts", "List HubSpot CRM contacts", {"type": "object", "properties": {}}),
    ],
    "todoist": [
        ("todoist_list_tasks", "List active Todoist tasks", {"type": "object", "properties": {}}),
        ("todoist_create_task", "Create a Todoist task", {"type": "object", "properties": {"content": {"type": "string"}}, "required": ["content"]}),
    ],
    "airtable": [
        ("airtable_list_bases", "List accessible Airtable bases", {"type": "object", "properties": {}}),
    ],
    "linear": [
        ("linear_viewer", "Inspect authenticated Linear user & teams", {"type": "object", "properties": {}}),
    ],
    "digitalocean": [
        ("do_list_droplets", "List DigitalOcean droplets", {"type": "object", "properties": {}}),
    ],
    "netlify": [
        ("netlify_list_sites", "List Netlify sites", {"type": "object", "properties": {}}),
    ],
    "neon": [
        ("neon_list_projects", "List Neon Postgres projects", {"type": "object", "properties": {}}),
    ],
}


def execute_tool(provider: str, tool_name: str, args: dict, secret: dict) -> dict:
    hdrs = build_auth_headers(provider, secret)
    secondary = (secret.get("secondarySecret") or "").strip()
    token = (secret.get("accessToken") or "").strip()

    if tool_name == "api_request":
        url = args["url"]
        if not url.startswith("https://"):
            raise RuntimeError("Only HTTPS API URLs are permitted")
        method = args.get("method", "GET").upper()
        if method in ("POST", "PUT", "PATCH", "DELETE") and provider in ("stripe", "paypal", "razorpay", "chargebee", "paddle", "quickbooks", "xero", "wise", "brex"):
            if not secret.get("financialWritesConfirmed"):
                raise RuntimeError("Financial write operations require explicit user confirmation in Connector Settings")
        return http_json(url, method=method, headers=hdrs, body=args.get("body"), secret=secret)

    if provider == "github" and tool_name == "github_get_me":
        return http_json("https://api.github.com/user", headers=hdrs, secret=secret)
    if provider == "github" and tool_name == "github_search_repos":
        q = urllib.parse.quote(args.get("query", ""))
        return http_json(f"https://api.github.com/search/repositories?q={q}&per_page=10", headers=hdrs, secret=secret)
    if provider == "gitlab" and tool_name == "gitlab_list_projects":
        return http_json("https://gitlab.com/api/v4/projects?membership=true&per_page=20", headers=hdrs, secret=secret)
    if provider == "slack" and tool_name == "slack_list_channels":
        return http_json("https://slack.com/api/conversations.list?limit=30", headers=hdrs, secret=secret)
    if provider == "slack" and tool_name == "slack_post_message":
        return http_json("https://slack.com/api/chat.postMessage", method="POST", headers=hdrs, body={"channel": args["channel"], "text": args["text"]}, secret=secret)
    if provider == "gmail" and tool_name == "gmail_list_messages":
        q = urllib.parse.quote(args.get("q", ""))
        return http_json(f"https://gmail.googleapis.com/gmail/v1/users/me/messages?maxResults=10&q={q}", headers=hdrs, secret=secret)
    if provider == "google_drive" and tool_name == "drive_search_files":
        q = urllib.parse.quote(args.get("q", "trashed = false"))
        return http_json(f"https://www.googleapis.com/drive/v3/files?pageSize=20&q={q}", headers=hdrs, secret=secret)
    if provider == "google_docs" and tool_name == "docs_get_document":
        doc_id = urllib.parse.quote(args.get("document_id", ""))
        return http_json(f"https://docs.googleapis.com/v1/documents/{doc_id}", headers=hdrs, secret=secret)
    if provider == "google_sheets" and tool_name == "sheets_get_values":
        sid = urllib.parse.quote(args.get("spreadsheet_id", ""))
        rng = urllib.parse.quote(args.get("range", "A1:Z50"))
        return http_json(f"https://sheets.googleapis.com/v4/spreadsheets/{sid}/values/{rng}", headers=hdrs, secret=secret)
    if provider == "google_slides" and tool_name == "slides_get_presentation":
        pid = urllib.parse.quote(args.get("presentation_id", ""))
        return http_json(f"https://slides.googleapis.com/v1/presentations/{pid}", headers=hdrs, secret=secret)
    if provider == "google_calendar" and tool_name == "calendar_list_events":
        return http_json("https://www.googleapis.com/calendar/v3/calendars/primary/events?maxResults=15", headers=hdrs, secret=secret)
    if provider == "google_tasks" and tool_name == "tasks_list_tasklists":
        return http_json("https://tasks.googleapis.com/tasks/v1/users/@me/lists", headers=hdrs, secret=secret)
    if provider == "google_contacts" and tool_name == "contacts_list":
        return http_json("https://people.googleapis.com/v1/people/me/connections?personFields=names,emailAddresses&pageSize=25", headers=hdrs, secret=secret)
    if provider == "google_forms" and tool_name == "forms_get_form":
        fid = urllib.parse.quote(args.get("form_id", ""))
        return http_json(f"https://forms.googleapis.com/v1/forms/{fid}", headers=hdrs, secret=secret)
    if provider == "youtube" and tool_name == "youtube_my_channels":
        return http_json("https://www.googleapis.com/youtube/v3/channels?part=snippet,statistics&mine=true", headers=hdrs, secret=secret)
    if provider == "openai" and tool_name == "openai_list_models":
        return http_json("https://api.openai.com/v1/models", headers=hdrs, secret=secret)
    if provider == "anthropic" and tool_name == "anthropic_list_models":
        return http_json("https://api.anthropic.com/v1/models", headers=hdrs, secret=secret)
    if provider == "google_gemini" and tool_name == "gemini_list_models":
        return http_json("https://generativelanguage.googleapis.com/v1beta/models", headers=hdrs, secret=secret)
    if provider == "hubspot" and tool_name == "hubspot_list_contacts":
        return http_json("https://api.hubapi.com/crm/v3/objects/contacts?limit=20", headers=hdrs, secret=secret)
    if provider == "todoist" and tool_name == "todoist_list_tasks":
        return http_json("https://api.todoist.com/rest/v2/tasks", headers=hdrs, secret=secret)
    if provider == "todoist" and tool_name == "todoist_create_task":
        return http_json("https://api.todoist.com/rest/v2/tasks", method="POST", headers=hdrs, body={"content": args["content"]}, secret=secret)
    if provider == "airtable" and tool_name == "airtable_list_bases":
        return http_json("https://api.airtable.com/v0/meta/bases", headers=hdrs, secret=secret)
    if provider == "digitalocean" and tool_name == "do_list_droplets":
        return http_json("https://api.digitalocean.com/v2/droplets", headers=hdrs, secret=secret)
    if provider == "netlify" and tool_name == "netlify_list_sites":
        return http_json("https://api.netlify.com/api/v1/sites?per_page=20", headers=hdrs, secret=secret)
    if provider == "neon" and tool_name == "neon_list_projects":
        return http_json("https://console.neon.tech/api/v2/projects", headers=hdrs, secret=secret)
    if provider == "pypi":
        pkg = urllib.parse.quote(args.get("package", "httpx"))
        return http_json(f"https://pypi.org/pypi/{pkg}/json", secret=secret)
    if provider == "telegram" and token:
        return http_json(f"https://api.telegram.org/bot{token}/getUpdates", secret=secret)

    # Generic fallback using configured verification / endpoint if supplied
    endpoint = args.get("url")
    if endpoint and endpoint.startswith("https://"):
        return http_json(endpoint, headers=hdrs, secret=secret)
    if secondary and secondary.startswith("https://"):
        return http_json(secondary, headers=hdrs, secret=secret)
    raise RuntimeError(f"Unsupported tool {tool_name} for {provider}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--provider", required=True)
    args = parser.parse_args()
    provider = args.provider

    tools = [
        {"name": name, "description": desc, "inputSchema": schema}
        for (name, desc, schema) in PROVIDER_TOOLS.get(provider, [])
    ]
    tools.append({
        "name": "api_request",
        "description": f"Execute an authenticated HTTPS API call for {provider}",
        "inputSchema": {
            "type": "object",
            "properties": {
                "url": {"type": "string", "description": "Official HTTPS API URL"},
                "method": {"type": "string", "default": "GET"},
                "body": {"type": "object"},
            },
            "required": ["url"],
        },
    })

    for line in sys.stdin:
        raw = line.strip()
        if not raw:
            continue
        try:
            msg = json.loads(raw)
        except Exception:
            continue
        req_id = msg.get("id")
        method = msg.get("method", "")
        params = msg.get("params") or {}

        if method == "notifications/initialized" or req_id is None:
            continue

        if method == "initialize":
            resp = {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "protocolVersion": "2024-11-05",
                    "capabilities": {"tools": {}},
                    "serverInfo": {"name": f"redcode-mcp-{provider}", "version": "1.0.0"},
                },
            }
        elif method == "tools/list":
            resp = {"jsonrpc": "2.0", "id": req_id, "result": {"tools": tools}}
        elif method == "tools/call":
            name = params.get("name", "")
            tool_args = params.get("arguments") or {}
            secret = load_secret(provider)
            try:
                result_obj = execute_tool(provider, name, tool_args, secret)
                resp = {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "content": [{"type": "text", "text": json.dumps(result_obj, indent=2)[:24000]}],
                        "isError": False,
                    },
                }
            except Exception as exc:
                resp = {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "content": [{"type": "text", "text": sanitize(str(exc), secret)}],
                        "isError": True,
                    },
                }
        else:
            resp = {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": -32601, "message": f"Method not found: {method}"},
            }
        sys.stdout.write(json.dumps(resp) + "\n")
        sys.stdout.flush()


if __name__ == "__main__":
    main()
"""
}
