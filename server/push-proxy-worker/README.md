# HisnGram Push Proxy Worker (`hisngram-push-proxy`)

Stateless WebPush-to-FCM Cloudflare Worker bridge for HisnGram / Puregram.

## Architecture

- **`GET /health`**: Health check returning `{ "ok": true, "service": "hisngram-push-proxy" }`.
- **`POST /register`**: Authenticates `X-App-Secret` (when `PUSH_PROXY_REGISTER_SECRET` is configured), encrypts `{ fcmToken }` into an AES-256-GCM Base64URL handle, and returns `{ "endpoint": "<origin>/p/<handle>" }`.
- **`POST /p/:handle`**: Decrypts `:handle` statelessly, forwards WebPush payloads up to 2600 bytes inline (`{ wp, enc }`) or sends a wake signal (`{ wp_wake: "1" }`) for empty/larger payloads via FCM HTTP v1 (`android.priority = "HIGH"`, `ttl = "60s"`). Returns `201 Created` on success, `410 Gone` for invalid/unregistered tokens, and `502 Bad Gateway` on upstream FCM errors.

## Setup & Deployment

1. Install dependencies and run TypeScript typecheck:

   ```bash
   cd server/push-proxy-worker
   pnpm install
   pnpm run typecheck
   ```

2. Configure required Wrangler secrets:

   ```bash
   pnpm wrangler secret put FIREBASE_SERVICE_ACCOUNT
   pnpm wrangler secret put PUSH_PROXY_ENC_KEY
   pnpm wrangler secret put PUSH_PROXY_REGISTER_SECRET
   ```

   - `FIREBASE_SERVICE_ACCOUNT`: Full JSON contents of your Firebase service account key with `project_id`, `client_email`, and `private_key`.
   - `PUSH_PROXY_ENC_KEY`: High-entropy secret string (32+ characters) used to derive the AES-256-GCM key via SHA-256.
   - `PUSH_PROXY_REGISTER_SECRET`: Shared secret verified against the `X-App-Secret` header on `POST /register`.

3. (Optional) Bind a custom domain in `wrangler.jsonc` by uncommenting and updating the `routes` block.

4. Deploy to Cloudflare Workers:

   ```bash
   pnpm run deploy
   ```
