/**
 * Cloudflare Worker: OAuth login + GitHub API proxy for the build dashboard.
 *
 * - Serves the static dashboard from ./public (configured in wrangler.jsonc).
 * - /login     -> GitHub OAuth web flow (PKCE).
 * - /callback  -> exchanges the code for a token using the app client secret
 *                 stored as a Worker secret, and sets an HttpOnly session cookie.
 * - /me        -> returns the signed-in GitHub login.
 * - /api/*     -> proxies GitHub REST calls, injecting the session token.
 * - /logout    -> clears the session cookie.
 *
 * The user's GitHub password is never seen here: they log in on github.com.
 * The user's access token is in an HttpOnly cookie, not readable by browser JS.
 */

const GH_AUTH = 'https://github.com/login/oauth/authorize';
const GH_TOKEN = 'https://github.com/login/oauth/access_token';
const GH_API = 'https://api.github.com';

function json(obj, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(obj, null, 2), {
    status,
    headers: { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store', ...extraHeaders },
  });
}

function text(msg, status = 200) {
  return new Response(msg, { status, headers: { 'Content-Type': 'text/plain; charset=utf-8', 'Cache-Control': 'no-store' } });
}

function parseCookies(req) {
  const out = {};
  for (const part of (req.headers.get('cookie') || '').split(';')) {
    const i = part.indexOf('=');
    if (i > 0) out[part.slice(0, i).trim()] = decodeURIComponent(part.slice(i + 1).trim());
  }
  return out;
}

function cookieFlags(secure, maxAge = 0) {
  return `Path=/; HttpOnly; SameSite=Lax; Max-Age=${maxAge}${secure ? '; Secure' : ''}`;
}

function randomString(bytes = 32) {
  const arr = new Uint8Array(bytes);
  crypto.getRandomValues(arr);
  return Array.from(arr, (b) => b.toString(16).padStart(2, '0')).join('');
}

function base64url(bytes) {
  let s = '';
  for (const b of new Uint8Array(bytes)) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

async function pkceChallenge(verifier) {
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier));
  return base64url(digest);
}

function originOf(req) {
  return new URL(req.url).origin;
}

function isSecure(req) {
  return new URL(req.url).protocol === 'https:';
}

async function github(path, options = {}) {
  return fetch(GH_API + path, {
    ...options,
    headers: {
      'Accept': 'application/vnd.github+json',
      'X-GitHub-Api-Version': '2022-11-28',
      'User-Agent': 'compile-apps-dashboard',
      ...(options.headers || {}),
    },
  });
}

/** Only allow read/build-related API paths, never arbitrary proxying. */
function allowedApiPath(p) {
  return (
    p === '/user' ||
    /^\/repos\/[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+\/(git\/trees|actions|contents|forks)(\/|$)/.test(p)
  );
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;
    const secure = isSecure(request);
    const origin = originOf(request);

    try {
      if (path === '/login') {
        const state = randomString();
        const verifier = randomString(48);
        const challenge = await pkceChallenge(verifier);
        const redirectUri = `${origin}/callback`;
        const params = new URLSearchParams({
          client_id: env.GITHUB_CLIENT_ID,
          redirect_uri: redirectUri,
          scope: 'repo workflow',
          state,
          code_challenge: challenge,
          code_challenge_method: 'S256',
          prompt: 'select_account',
        });
        const headers = new Headers();
        headers.append('Set-Cookie', `oa_state=${state}; ${cookieFlags(secure, 600)}`);
        headers.append('Set-Cookie', `oa_verifier=${verifier}; ${cookieFlags(secure, 600)}`);
        headers.set('Location', `${GH_AUTH}?${params}`);
        return new Response(null, { status: 302, headers });
      }

      if (path === '/callback') {
        const cookies = parseCookies(request);
        const code = url.searchParams.get('code');
        const state = url.searchParams.get('state');
        if (!code || !state) return text('Missing code/state in callback.', 400);
        if (!cookies.oa_state || cookies.oa_state !== state) return text('State mismatch — login aborted.', 400);

        const verifier = cookies.oa_verifier || '';
        const redirectUri = `${origin}/callback`;
        const body = new URLSearchParams({
          client_id: env.GITHUB_CLIENT_ID,
          client_secret: env.GITHUB_CLIENT_SECRET,
          code,
          redirect_uri: redirectUri,
          code_verifier: verifier,
        });
        const r = await fetch(GH_TOKEN, {
          method: 'POST',
          headers: { Accept: 'application/json', 'Content-Type': 'application/x-www-form-urlencoded', 'User-Agent': 'compile-apps-dashboard' },
          body,
        });
        const data = await r.json().catch(() => ({}));
        if (!data.access_token) {
          return text(`GitHub login failed: ${data.error_description || data.error || 'no access token'}`, 401);
        }

        const headers = new Headers();
        headers.append('Set-Cookie', `session=${encodeURIComponent(data.access_token)}; ${cookieFlags(secure, 28800)}`);
        headers.append('Set-Cookie', `oa_state=; ${cookieFlags(secure, 0)}`);
        headers.append('Set-Cookie', `oa_verifier=; ${cookieFlags(secure, 0)}`);
        headers.set('Location', '/');
        return new Response(null, { status: 302, headers });
      }

      if (path === '/logout') {
        return new Response(null, {
          status: 302,
          headers: { Location: '/', 'Set-Cookie': `session=; ${cookieFlags(secure, 0)}` },
        });
      }

      if (path === '/me') {
        const token = parseCookies(request).session;
        if (!token) return json({ logged_in: false }, 401);
        const r = await github('/user', { headers: { Authorization: `Bearer ${token}` } });
        if (!r.ok) return json({ logged_in: false, error: `GitHub API ${r.status}` }, 401);
        const u = await r.json();
        return json({ logged_in: true, login: u.login, name: u.name || null, avatar_url: u.avatar_url });
      }

      if (path.startsWith('/api/')) {
        const token = parseCookies(request).session;
        if (!token) return json({ error: 'Not logged in. Click Login with GitHub.' }, 401);
        const apiPath = path.slice(4) + url.search;
        if (!allowedApiPath(apiPath.split('?')[0])) return json({ error: 'API path not allowed' }, 403);

        const init = { method: request.method, headers: { Authorization: `Bearer ${token}` } };
        if (!['GET', 'HEAD'].includes(request.method)) {
          init.body = await request.arrayBuffer();
          const ct = request.headers.get('content-type');
          if (ct) init.headers['Content-Type'] = ct;
        }
        const r = await github(apiPath, init);
        const ct = r.headers.get('content-type') || 'application/json';
        return new Response(r.body, {
          status: r.status,
          headers: { 'Content-Type': ct, 'Cache-Control': 'no-store' },
        });
      }

      // Anything else is served by the static assets configured in wrangler.jsonc.
      return new Response('Not found', { status: 404 });
    } catch (e) {
      return text(`Worker error: ${e && e.message ? e.message : String(e)}`, 500);
    }
  },
};
