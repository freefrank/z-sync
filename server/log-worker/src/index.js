// Z Sync log receiver. The app POSTs gzip-compressed logs; GET lists and reads them.
//   POST /upload?device=..&reason=..&version=..   Authorization: Bearer <UPLOAD_TOKEN>
//   GET  /logs                                     Authorization: Bearer <READ_TOKEN>
//   GET  /logs/<key>                               Authorization: Bearer <READ_TOKEN>
// Logs are kept in KV for 30 days.

const TTL = 30 * 24 * 3600;
const MAX_BODY = 20 * 1024 * 1024;

function bearer(req) {
  const h = req.headers.get("authorization") || "";
  return h.startsWith("Bearer ") ? h.slice(7) : new URL(req.url).searchParams.get("token") || "";
}

function same(a, b) {
  if (!a || !b || a.length !== b.length) return false;
  let d = 0;
  for (let i = 0; i < a.length; i++) d |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return d === 0;
}

const clean = (s, n) => (s || "").replace(/[^A-Za-z0-9._-]/g, "_").slice(0, n);

async function gunzip(buf) {
  const ds = new DecompressionStream("gzip");
  return new Response(new Blob([buf]).stream().pipeThrough(ds)).text();
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);

    if (req.method === "POST" && url.pathname === "/upload") {
      if (!same(bearer(req), env.UPLOAD_TOKEN)) return new Response("unauthorized", { status: 401 });
      const body = await req.arrayBuffer();
      if (body.byteLength === 0) return new Response("empty", { status: 400 });
      if (body.byteLength > MAX_BODY) return new Response("too large", { status: 413 });
      const gz = req.headers.get("content-type") === "application/gzip";
      const p = url.searchParams;
      const stamp = new Date().toISOString().replace(/[:.]/g, "-");
      const key = `${stamp}_${clean(p.get("device"), 40)}_${clean(p.get("reason"), 24)}`;
      await env.LOGS.put(key, body, {
        expirationTtl: TTL,
        metadata: {
          gz,
          bytes: body.byteLength,
          version: clean(p.get("version"), 32),
          reason: clean(p.get("reason"), 24),
          device: clean(p.get("device"), 40),
        },
      });
      return Response.json({ key });
    }

    if (req.method === "GET" && url.pathname.startsWith("/logs")) {
      if (!same(bearer(req), env.READ_TOKEN)) return new Response("unauthorized", { status: 401 });
      const key = decodeURIComponent(url.pathname.slice("/logs/".length));
      if (!key || url.pathname === "/logs") {
        const out = [];
        let cursor;
        do {
          const page = await env.LOGS.list({ cursor, limit: 1000 });
          page.keys.forEach((k) => out.push({ key: k.name, ...k.metadata }));
          cursor = page.list_complete ? undefined : page.cursor;
        } while (cursor);
        out.sort((a, b) => (a.key < b.key ? 1 : -1));
        return Response.json(out);
      }
      const { value, metadata } = await env.LOGS.getWithMetadata(key, "arrayBuffer");
      if (!value) return new Response("not found", { status: 404 });
      const text = metadata?.gz ? await gunzip(value) : new TextDecoder().decode(value);
      return new Response(text, { headers: { "content-type": "text/plain; charset=utf-8" } });
    }

    return new Response("Z Sync log receiver", { status: url.pathname === "/" ? 200 : 404 });
  },
};
