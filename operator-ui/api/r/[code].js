/**
 * Vercel serverless function: redirect a short link.
 * GET /r/<code>  -> 302 to the stored target, or 404.
 */

const KV_URL =
  process.env.KV_REST_API_URL ||
  process.env.KV_REST_API_ENDPOINT ||
  process.env.UPSTASH_REDIS_REST_URL;
const KV_TOKEN = process.env.KV_REST_API_TOKEN || process.env.UPSTASH_REDIS_REST_TOKEN;

async function redis(command) {
  const res = await fetch(KV_URL, {
    method: 'POST',
    headers: {
      Authorization: `Bearer ${KV_TOKEN}`,
      'Content-Type': 'application/json',
    },
    body: JSON.stringify(command),
  });
  if (!res.ok) {
    throw new Error(`KV request failed with HTTP ${res.status}`);
  }
  const data = await res.json();
  return data.result;
}

function notFound(res) {
  res.statusCode = 404;
  res.setHeader('Content-Type', 'text/html; charset=utf-8');
  res.setHeader('Cache-Control', 'no-store');
  res.end(
    '<!doctype html><meta charset="utf-8"><title>Link not found</title>' +
      '<body style="font-family:system-ui;background:#0f141b;color:#e7edf4;padding:40px">' +
      '<h1>Link not found</h1><p>This short link does not exist or has expired.</p>' +
      '<p><a style="color:#4ea1ff" href="/">Back to the console</a></p></body>',
  );
}

export default async function handler(req, res) {
  if (req.method !== 'GET' && req.method !== 'HEAD') {
    res.setHeader('Allow', 'GET, HEAD');
    res.statusCode = 405;
    res.end('Use GET.');
    return;
  }
  if (!KV_URL || !KV_TOKEN) {
    notFound(res);
    return;
  }
  const code = decodeURIComponent(String(req.query.code || '')).trim();
  if (!code || code.length > 64) {
    notFound(res);
    return;
  }
  try {
    const target = await redis(['GET', `short:${code}`]);
    if (typeof target !== 'string' || !/^https?:\/\//i.test(target)) {
      notFound(res);
      return;
    }
    res.statusCode = 302;
    res.setHeader('Location', target);
    res.setHeader('Cache-Control', 'no-store');
    res.end();
  } catch {
    res.statusCode = 503;
    res.setHeader('Content-Type', 'text/plain; charset=utf-8');
    res.end('The short-link store is not reachable. Try again soon.');
  }
}
