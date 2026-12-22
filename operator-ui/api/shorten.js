/**
 * Vercel serverless function: create a short link.
 * POST /shorten  { targetUrl, alias? }  -> { code, targetUrl, shortUrl }
 *
 * Links are stored in a Vercel KV / Upstash Redis store. Set the store from
 * the Vercel dashboard (Storage -> Upstash Redis / KV -> Connect). The
 * function reads the standard environment variables of both products.
 * Without a store it returns 503 and the page falls back to browser demo mode.
 */

const KV_URL =
  process.env.KV_REST_API_URL ||
  process.env.KV_REST_API_ENDPOINT ||
  process.env.UPSTASH_REDIS_REST_URL;
const KV_TOKEN = process.env.KV_REST_API_TOKEN || process.env.UPSTASH_REDIS_REST_TOKEN;

const CODE_ALPHABET = 'abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789';
const RESERVED = new Set(['api', 'r', 'shorten', 'go']);

function send(res, status, body) {
  res.statusCode = status;
  res.setHeader('Content-Type', 'application/json; charset=utf-8');
  res.setHeader('Cache-Control', 'no-store');
  res.end(JSON.stringify(body));
}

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

function randomCode() {
  let code = '';
  for (let i = 0; i < 6; i += 1) {
    code += CODE_ALPHABET[Math.floor(Math.random() * CODE_ALPHABET.length)];
  }
  return code;
}

async function readBody(req) {
  if (req.body && typeof req.body === 'object') {
    return req.body;
  }
  if (typeof req.body === 'string') {
    return JSON.parse(req.body);
  }
  const chunks = [];
  for await (const chunk of req) {
    chunks.push(chunk);
  }
  const text = Buffer.concat(chunks).toString('utf8');
  return text ? JSON.parse(text) : {};
}

export default async function handler(req, res) {
  if (req.method !== 'POST') {
    res.setHeader('Allow', 'POST');
    return send(res, 405, { error: 'Use POST.' });
  }
  if (!KV_URL || !KV_TOKEN) {
    return send(res, 503, { error: 'No short-link store is connected.' });
  }
  let body;
  try {
    body = await readBody(req);
  } catch {
    return send(res, 400, { error: 'The request body is not valid JSON.' });
  }
  const target = typeof body.targetUrl === 'string' ? body.targetUrl.trim() : '';
  let parsed;
  try {
    parsed = new URL(target);
  } catch {
    return send(res, 400, { error: 'Type a full URL that starts with http:// or https://.' });
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    return send(res, 400, { error: 'Only http:// and https:// links are allowed.' });
  }
  if (parsed.href.length > 2048) {
    return send(res, 400, { error: 'The URL is too long. The limit is 2048 characters.' });
  }

  const alias = typeof body.alias === 'string' ? body.alias.trim() : '';
  let code;
  try {
    if (alias) {
      if (!/^[A-Za-z0-9_-]{1,64}$/.test(alias)) {
        return send(res, 400, { error: 'Use only letters, numbers, "-" and "_" in the alias.' });
      }
      if (RESERVED.has(alias.toLowerCase())) {
        return send(res, 400, { error: `The alias "${alias}" is reserved. Pick another alias.` });
      }
      const existing = await redis(['GET', `short:${alias}`]);
      if (existing && existing !== parsed.href) {
        return send(res, 409, { error: `The alias "${alias}" is already used. Pick another alias.` });
      }
      code = alias;
    } else {
      code = randomCode();
      for (let attempt = 0; attempt < 5; attempt += 1) {
        const existing = await redis(['GET', `short:${code}`]);
        if (!existing) {
          break;
        }
        code = randomCode();
      }
    }
    await redis(['SET', `short:${code}`, parsed.href, 'EX', '2592000']);
  } catch (error) {
    return send(res, 503, { error: `The short-link store is not reachable: ${error.message}` });
  }

  const host = req.headers['x-forwarded-host'] || req.headers.host;
  const proto = req.headers['x-forwarded-proto'] || 'https';
  return send(res, 201, {
    code,
    targetUrl: parsed.href,
    shortUrl: `${proto}://${host}/r/${encodeURIComponent(code)}`,
  });
}
