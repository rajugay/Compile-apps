# OAuth dashboard (Cloudflare Worker)

This version needs **no PAT typed into the browser**. Users click **Login with GitHub**, sign in on github.com with their own account/password, and the Worker exchanges the OAuth code using the app client secret stored as a Worker secret. The resulting user token is kept in an **HttpOnly cookie**; browser JavaScript cannot read it.

Everything runs in the logged-in user's own account via the **Build in my account** button (fork + dispatch in their fork).

## What is in this folder

- `worker.js` — OAuth login/callback, `/me`, `/api/*` GitHub proxy, `/logout`
- `public/index.html` — the dashboard UI (same features as the GitHub Pages one, but no token input)
- `wrangler.jsonc` — Worker config with static assets from `./public`

## Setup (needs your own GitHub + Cloudflare accounts)

### 1. Create a GitHub OAuth App

1. Open https://github.com/settings/developers → **OAuth Apps** → **New OAuth App**
2. Fill:
   - Application name: `Compile Apps Dashboard`
   - Homepage URL: `https://<worker-name>.<your-account>.workers.dev/`
   - Authorization callback URL: `https://<worker-name>.<your-account>.workers.dev/callback`
3. Click **Register application**
4. Copy the **Client ID**, then **Generate a new client secret** and copy it too.

Scopes requested by the dashboard: `repo` and `workflow`.

### 2. Deploy the Worker

On this phone (or any machine with Node/npm):

```bash
cd /storage/emulated/0/My-Android-Projects/tools/dashboard-oauth
npx wrangler login
npx wrangler secret put GITHUB_CLIENT_ID
# paste the Client ID when prompted
npx wrangler secret put GITHUB_CLIENT_SECRET
# paste the client secret when prompted
npx wrangler deploy
```

Wrangler prints the deployed URL, e.g. `https://compile-apps-oauth-dashboard.<your-account>.workers.dev`.
Make sure the OAuth App callback URL matches that URL + `/callback` exactly.

### 3. Use it

1. Open the Worker URL.
2. Click **Login with GitHub** → sign in with your own GitHub account.
3. Click **Build in my account (fork + build)**. It creates `<you>/Compile-apps` if needed and builds there.
4. Download the APK artifact from your own repo.

If a newly created fork has Actions disabled, enable them under fork **Settings → Actions → Allow all workflows**, then retry.

## Security notes

- No user password or PAT is ever handled by this site; GitHub handles login on github.com.
- `GITHUB_CLIENT_SECRET` is a Worker secret, never committed to git.
- The user access token is stored in an HttpOnly, SameSite=Lax, Secure (on HTTPS) cookie, Max-Age 8 hours.
- `/api/*` only proxies GitHub API paths under `/user` and `/repos/<owner>/<repo>/(git/trees|actions|contents|forks)`.
- Users can revoke the OAuth app at https://github.com/settings/applications.

## Verification status

Code was syntax-checked locally (`node --check` for both JS files). It has **not been deployed** here because deploying requires your Cloudflare login, and the OAuth app requires your GitHub account. I will not claim end-to-end success until you deploy it and we test a real login/build.
