import { onRequest } from "firebase-functions/v2/https";
import { defineSecret } from "firebase-functions/params";
import * as admin from "firebase-admin";

admin.initializeApp();

// Configure provider client secrets via:
//   firebase functions:secrets:set GITHUB_CLIENT_SECRET
//   firebase functions:secrets:set SLACK_CLIENT_SECRET
//   firebase functions:secrets:set NOTION_CLIENT_SECRET
//   firebase functions:secrets:set LINEAR_CLIENT_SECRET
//   firebase functions:secrets:set FIGMA_CLIENT_SECRET
const GITHUB_CLIENT_SECRET = defineSecret("GITHUB_CLIENT_SECRET");
const SLACK_CLIENT_SECRET = defineSecret("SLACK_CLIENT_SECRET");
const NOTION_CLIENT_SECRET = defineSecret("NOTION_CLIENT_SECRET");
const LINEAR_CLIENT_SECRET = defineSecret("LINEAR_CLIENT_SECRET");
const FIGMA_CLIENT_SECRET = defineSecret("FIGMA_CLIENT_SECRET");

interface ProviderTokenConfig {
  tokenUrl: string;
  revokeUrl?: string;
  clientIdEnv: string;
  secretParam: ReturnType<typeof defineSecret>;
  useBasicAuth?: boolean;
}

const PROVIDERS: Record<string, ProviderTokenConfig> = {
  github: {
    tokenUrl: "https://github.com/login/oauth/access_token",
    clientIdEnv: "GITHUB_CLIENT_ID",
    secretParam: GITHUB_CLIENT_SECRET,
  },
  slack: {
    tokenUrl: "https://slack.com/api/oauth.v2.access",
    revokeUrl: "https://slack.com/api/auth.revoke",
    clientIdEnv: "SLACK_CLIENT_ID",
    secretParam: SLACK_CLIENT_SECRET,
  },
  notion: {
    tokenUrl: "https://api.notion.com/v1/oauth/token",
    clientIdEnv: "NOTION_CLIENT_ID",
    secretParam: NOTION_CLIENT_SECRET,
    useBasicAuth: true,
  },
  linear: {
    tokenUrl: "https://api.linear.app/oauth/token",
    revokeUrl: "https://api.linear.app/oauth/revoke",
    clientIdEnv: "LINEAR_CLIENT_ID",
    secretParam: LINEAR_CLIENT_SECRET,
  },
  figma: {
    tokenUrl: "https://api.figma.com/v1/oauth/token",
    clientIdEnv: "FIGMA_CLIENT_ID",
    secretParam: FIGMA_CLIENT_SECRET,
  },
};

async function requireFirebaseUser(authHeader: string | undefined): Promise<string> {
  if (!authHeader || !authHeader.startsWith("Bearer ")) {
    throw new Error("UNAUTHENTICATED");
  }
  const idToken = authHeader.slice("Bearer ".length).trim();
  const decoded = await admin.auth().verifyIdToken(idToken);
  return decoded.uid;
}

export const exchangeOAuthToken = onRequest(
  {
    region: "us-central1",
    secrets: [
      GITHUB_CLIENT_SECRET,
      SLACK_CLIENT_SECRET,
      NOTION_CLIENT_SECRET,
      LINEAR_CLIENT_SECRET,
      FIGMA_CLIENT_SECRET,
    ],
  },
  async (req, res) => {
    if (req.method !== "POST") {
      res.status(405).json({ error: "method_not_allowed" });
      return;
    }
    try {
      await requireFirebaseUser(req.headers.authorization);
      const { providerId, code, redirectUri, codeVerifier, clientId } = req.body ?? {};
      const cfg = PROVIDERS[String(providerId ?? "")];
      if (!cfg || !code || !redirectUri) {
        res.status(400).json({ error: "invalid_request" });
        return;
      }
      const resolvedClientId = String(clientId || process.env[cfg.clientIdEnv] || "").trim();
      const resolvedSecret = cfg.secretParam.value().trim();
      if (!resolvedClientId || !resolvedSecret) {
        res.status(503).json({ error: "provider_not_configured" });
        return;
      }

      const headers: Record<string, string> = {
        Accept: "application/json",
        "Content-Type": "application/x-www-form-urlencoded",
      };
      const params = new URLSearchParams({
        grant_type: "authorization_code",
        code: String(code),
        redirect_uri: String(redirectUri),
      });
      if (codeVerifier) params.set("code_verifier", String(codeVerifier));
      if (cfg.useBasicAuth) {
        const basic = Buffer.from(`${resolvedClientId}:${resolvedSecret}`).toString("base64");
        headers.Authorization = `Basic ${basic}`;
      } else {
        params.set("client_id", resolvedClientId);
        params.set("client_secret", resolvedSecret);
      }

      const upstream = await fetch(cfg.tokenUrl, {
        method: "POST",
        headers,
        body: params.toString(),
      });
      const payload = await upstream.json();
      if (!upstream.ok || payload.error) {
        res.status(400).json({ error: payload.error || "token_exchange_failed" });
        return;
      }
      res.status(200).json({
        access_token: payload.access_token ?? payload.authed_user?.access_token ?? "",
        refresh_token: payload.refresh_token ?? "",
        expires_in: payload.expires_in ?? 0,
        token_type: payload.token_type ?? "Bearer",
        scope: payload.scope ?? "",
      });
    } catch (err) {
      const code = err instanceof Error && err.message === "UNAUTHENTICATED" ? 401 : 500;
      res.status(code).json({ error: "exchange_error" });
    }
  },
);

export const refreshOAuthToken = onRequest(
  {
    region: "us-central1",
    secrets: [
      GITHUB_CLIENT_SECRET,
      SLACK_CLIENT_SECRET,
      NOTION_CLIENT_SECRET,
      LINEAR_CLIENT_SECRET,
      FIGMA_CLIENT_SECRET,
    ],
  },
  async (req, res) => {
    if (req.method !== "POST") {
      res.status(405).json({ error: "method_not_allowed" });
      return;
    }
    try {
      await requireFirebaseUser(req.headers.authorization);
      const { providerId, refreshToken, clientId } = req.body ?? {};
      const cfg = PROVIDERS[String(providerId ?? "")];
      if (!cfg || !refreshToken) {
        res.status(400).json({ error: "invalid_request" });
        return;
      }
      const resolvedClientId = String(clientId || process.env[cfg.clientIdEnv] || "").trim();
      const resolvedSecret = cfg.secretParam.value().trim();
      const params = new URLSearchParams({
        grant_type: "refresh_token",
        refresh_token: String(refreshToken),
        client_id: resolvedClientId,
        client_secret: resolvedSecret,
      });
      const upstream = await fetch(cfg.tokenUrl, {
        method: "POST",
        headers: {
          Accept: "application/json",
          "Content-Type": "application/x-www-form-urlencoded",
        },
        body: params.toString(),
      });
      const payload = await upstream.json();
      if (!upstream.ok || !payload.access_token) {
        res.status(400).json({ error: "refresh_failed" });
        return;
      }
      res.status(200).json({
        access_token: payload.access_token,
        refresh_token: payload.refresh_token ?? refreshToken,
        expires_in: payload.expires_in ?? 3600,
      });
    } catch (err) {
      const code = err instanceof Error && err.message === "UNAUTHENTICATED" ? 401 : 500;
      res.status(code).json({ error: "refresh_error" });
    }
  },
);
