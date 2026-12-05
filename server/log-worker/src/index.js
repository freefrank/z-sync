// Z Sync log receiver. The app POSTs gzip-compressed logs; GET lists and reads them.
//   POST /upload?device=..&reason=..&version=..   Authorization: Bearer <UPLOAD_TOKEN>
//   GET  /logs                                     Authorization: Bearer <READ_TOKEN>
//   GET  /logs/<key>                               Authorization: Bearer <READ_TOKEN>
// Logs are kept in KV for 30 days.
//
// In-app update (the GitHub repo is private, so the app cannot read its releases):
//   POST /release   multipart code, name, notes, apk     Authorization: Bearer <PUBLISH_TOKEN> (CI)
//   GET  /update    latest {code, name, notes, sha256, size}  Bearer <UPLOAD_TOKEN> or <READ_TOKEN>
//   GET  /update/apk                                      same tokens
// Release keys start with "rel:", never expire and are left out of /logs.

const TTL = 30 * 24 * 3600;
const MAX_LOG = 1024 * 1024; // gzip-compressed log upload
const MAX_BODY = 20 * 1024 * 1024; // APK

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

const REL = "rel:";

async function sha256(buf) {
  const d = await crypto.subtle.digest("SHA-256", buf);
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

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
      if (body.byteLength > MAX_LOG) return new Response("too large", { status: 413 });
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

    if (req.method === "POST" && url.pathname === "/release") {
      if (!same(bearer(req), env.PUBLISH_TOKEN)) return new Response("unauthorized", { status: 401 });
      const form = await req.formData();
      const code = parseInt(form.get("code"), 10);
      const apk = form.get("apk");
      if (!(code > 0) || !apk || typeof apk === "string") return new Response("need code and apk", { status: 400 });
      const buf = await apk.arrayBuffer();
      if (buf.byteLength === 0 || buf.byteLength > MAX_BODY) return new Response("bad apk size", { status: 400 });
      const meta = {
        code,
        name: clean(form.get("name"), 32),
        notes: String(form.get("notes") || "").slice(0, 8000),
        sha256: await sha256(buf),
        size: buf.byteLength,
        at: new Date().toISOString(),
      };
      await env.LOGS.put(`${REL}apk:${code}`, buf);
      await env.LOGS.put(`${REL}latest`, JSON.stringify(meta));
      const old = await env.LOGS.list({ prefix: `${REL}apk:` });
      await Promise.all(old.keys.filter((k) => k.name !== `${REL}apk:${code}`).map((k) => env.LOGS.delete(k.name)));
      return Response.json(meta);
    }

    if (req.method === "GET" && (url.pathname === "/update" || url.pathname === "/update/apk")) {
      const t = bearer(req);
      if (!same(t, env.UPLOAD_TOKEN) && !same(t, env.READ_TOKEN)) return new Response("unauthorized", { status: 401 });
      const meta = await env.LOGS.get(`${REL}latest`, "json");
      if (!meta) return new Response("no release", { status: 404 });
      if (url.pathname === "/update") return Response.json(meta);
      const apk = await env.LOGS.get(`${REL}apk:${meta.code}`, "arrayBuffer");
      if (!apk) return new Response("apk missing", { status: 404 });
      return new Response(apk, {
        headers: {
          "content-type": "application/vnd.android.package-archive",
          "content-length": String(apk.byteLength),
          "x-sha256": meta.sha256,
        },
      });
    }

    if (req.method === "GET" && url.pathname.startsWith("/logs")) {
      if (!same(bearer(req), env.READ_TOKEN)) return new Response("unauthorized", { status: 401 });
      const key = decodeURIComponent(url.pathname.slice("/logs/".length));
      if (!key || url.pathname === "/logs") {
        const out = [];
        let cursor;
        do {
          const page = await env.LOGS.list({ cursor, limit: 1000 });
          page.keys.filter((k) => !k.name.startsWith(REL)).forEach((k) => out.push({ key: k.name, ...k.metadata }));
          cursor = page.list_complete ? undefined : page.cursor;
        } while (cursor);
        out.sort((a, b) => (a.key < b.key ? 1 : -1));
        return Response.json(out);
      }
      if (key.startsWith(REL)) return new Response("not found", { status: 404 });
      const { value, metadata } = await env.LOGS.getWithMetadata(key, "arrayBuffer");
      if (!value) return new Response("not found", { status: 404 });
      const text = metadata?.gz ? await gunzip(value) : new TextDecoder().decode(value);
      return new Response(text, { headers: { "content-type": "text/plain; charset=utf-8" } });
    }

    return new Response("Z Sync log receiver", { status: url.pathname === "/" ? 200 : 404 });
  },
};
