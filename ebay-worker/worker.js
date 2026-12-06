// Scoutora eBay comps server (Cloudflare Worker, free plan).
// Keeps your eBay keys private and passes searches from the Scoutora app to eBay's Browse API.
// Settings → Variables and Secrets: EBAY_CLIENT_ID, EBAY_CLIENT_SECRET, APP_KEY (any long random text you also paste into Scoutora).

const EBAY = "https://api.ebay.com";
const ALLOWED_ORIGINS = ["https://sxvyn.github.io"];
let cached = { token: "", exp: 0 };

export default {
  async scheduled(event, env, ctx) { ctx.waitUntil(checkRestocks(env)); },
  async fetch(req, env) {
    const origin = req.headers.get("Origin") || "";
    const cors = {
      "Access-Control-Allow-Origin": ALLOWED_ORIGINS.includes(origin) ? origin : ALLOWED_ORIGINS[0],
      "Access-Control-Allow-Headers": "Content-Type, X-App-Key, Authorization",
      "Access-Control-Allow-Methods": "GET, POST, PUT, OPTIONS",
      "Vary": "Origin",
    };
    if (req.method === "OPTIONS") return new Response(null, { headers: cors });
    const json = (body, status = 200) => new Response(JSON.stringify(body), { status, headers: { ...cors, "Content-Type": "application/json" } });

    const url = new URL(req.url);
    if (url.pathname === "/") return json({ ok: true, service: "scoutora-ebay" });
    if (!env.APP_KEY || req.headers.get("X-App-Key") !== env.APP_KEY) return json({ error: "Wrong app key" }, 401);

    // ---- account + cloud save (Google sign-in; needs KV and a GOOGLE_CLIENT_ID secret) ----
    if (url.pathname.startsWith("/auth/") || url.pathname === "/sync") {
      if (!env.KV) return json({ error: "Add the KV binding to the worker first." }, 400);
      if (url.pathname === "/auth/google" && req.method === "POST") {
        if (!env.GOOGLE_CLIENT_ID) return json({ error: "Add a GOOGLE_CLIENT_ID secret to the worker." }, 400);
        const { credential } = await req.json().catch(() => ({}));
        if (!credential) return json({ error: "Missing sign-in" }, 400);
        const v = await (await fetch("https://oauth2.googleapis.com/tokeninfo?id_token=" + encodeURIComponent(credential))).json().catch(() => ({}));
        if (!v.sub || v.aud !== env.GOOGLE_CLIENT_ID || !["accounts.google.com", "https://accounts.google.com"].includes(v.iss) || String(v.email_verified) !== "true")
          return json({ error: "Google sign-in could not be verified" }, 401);
        const tok = [...crypto.getRandomValues(new Uint8Array(24))].map(b => b.toString(16).padStart(2, "0")).join("");
        await env.KV.put("sess:" + tok, v.sub, { expirationTtl: 60 * 60 * 24 * 365 });
        await env.KV.put("prof:" + v.sub, JSON.stringify({ email: v.email, name: v.name || "", picture: v.picture || "" }));
        return json({ token: tok, email: v.email, name: v.name || "", picture: v.picture || "" });
      }
      const tok = (req.headers.get("Authorization") || "").replace(/^Bearer\s+/i, "");
      const sub = tok && await env.KV.get("sess:" + tok);
      if (!sub) return json({ error: "Signed out. Sign in again." }, 401);
      if (url.pathname === "/auth/logout") { await env.KV.delete("sess:" + tok); return json({ ok: true }); }
      if (url.pathname === "/sync" && req.method === "PUT") {
        const body = await req.text();
        if (body.length > 20_000_000) return json({ error: "Too much data to save (photos?)" }, 413);
        await env.KV.put("data:" + sub, body);
        return json({ ok: true, at: Date.now() });
      }
      if (url.pathname === "/sync") return new Response((await env.KV.get("data:" + sub)) || "null", { headers: { ...cors, "Content-Type": "application/json" } });
      return json({ error: "Not found" }, 404);
    }

    let token;
    try { token = await getToken(env); } catch (e) { return json({ error: "eBay sign-in failed: " + e.message }, 502); }
    const headers = { Authorization: "Bearer " + token, "X-EBAY-C-MARKETPLACE-ID": "EBAY_US", "Content-Type": "application/json" };

    // ---- restock monitor (needs a KV namespace bound as KV; Best Buy key optional) ----
    if (url.pathname === "/watch") {
      if (!env.KV) return json({ error: "Add a KV namespace binding named KV to the worker (see README)." }, 400);
      if (req.method === "POST") {
        const body = await req.json().catch(() => null);
        if (!body || !Array.isArray(body.items)) return json({ error: "Bad list" }, 400);
        const items = body.items.slice(0, 25).map(i => ({ id: String(i.id || "").slice(0, 40), q: String(i.q || "").slice(0, 80), max: Number(i.max) || 0, paused: !!i.paused }))
          .filter(i => i.id && i.q);
        await env.KV.put("watch", JSON.stringify({ items, ntfy: String(body.ntfy || "").replace(/[^A-Za-z0-9_-]/g, "").slice(0, 64), zip: String(body.zip || "").replace(/\D/g, "").slice(0, 5) }));
        return json({ ok: true, items: items.length });
      }
      const cfg = (await env.KV.get("watch", "json")) || { items: [] };
      const status = (await env.KV.get("status", "json")) || {};
      return json({ ...cfg, status, bestbuy: !!env.BESTBUY_KEY, lastRun: (await env.KV.get("lastRun")) || null });
    }
    if (url.pathname === "/test-notify" && req.method === "POST") {
      const cfg = env.KV ? (await env.KV.get("watch", "json")) || {} : {};
      if (!cfg.ntfy) return json({ error: "Save a notification topic first." }, 400);
      await notify(cfg.ntfy, "Scoutora test", "Restock alerts are working.", "https://sxvyn.github.io/Scoutora/");
      return json({ ok: true });
    }
    if (url.pathname === "/run" && req.method === "POST") { await checkRestocks(env, true); return json({ ok: true }); }
    if (url.pathname === "/bbstores") {   // Best Buy stores near a ZIP that have an item (official Best Buy API)
      if (!env.BESTBUY_KEY) return json({ error: "Add a BESTBUY_KEY secret to the worker." }, 400);
      const q = (url.searchParams.get("q") || "").trim(), zip = (url.searchParams.get("zip") || "").replace(/\D/g, "").slice(0, 5);
      const prods = await bbSearch(env, q, 5);
      const out = [];
      for (const p of prods.slice(0, 3)) {
        const r2 = await fetch(`https://api.bestbuy.com/v1/products/${p.sku}/stores.json?postalCode=${zip}&apiKey=${env.BESTBUY_KEY}`);
        const d = await r2.json().catch(() => ({}));
        out.push({ ...p, stores: (d.stores || []).slice(0, 8).map(st => ({ name: st.name, city: st.city, dist: st.distance, low: !!st.lowStock })) });
      }
      return json({ items: out });
    }

    // how many of each listing have actually sold (eBay's own count), so prices that really move can be weighted
    if (url.pathname === "/sold" && req.method === "POST") {
      const { ids } = await req.json().catch(() => ({}));
      const out = {};
      await Promise.all((ids || []).slice(0, 15).map(async id => {
        try {
          const d = await (await fetch(`${EBAY}/buy/browse/v1/item/${encodeURIComponent(id)}`, { headers })).json();
          out[id] = (d.estimatedAvailabilities || []).reduce((a, x) => a + (Number(x.estimatedSoldQuantity) || 0), 0);
        } catch (e) {}
      }));
      return json({ sold: out });
    }

    let r;
    if (url.pathname === "/search") {
      const cond = url.searchParams.get("cond");
      const auction = url.searchParams.get("auction") === "1";
      const f = (auction ? "buyingOptions:{AUCTION}" : "buyingOptions:{FIXED_PRICE}") + ",priceCurrency:USD" + (cond === "new" ? ",conditionIds:{1000|1500}" : cond === "used" ? ",conditionIds:{2000|2500|3000|4000|5000}" : "");
      const p = new URLSearchParams({ limit: "100", filter: f, fieldgroups: "MATCHING_ITEMS,CATEGORY_REFINEMENTS", auto_correct: "KEYWORD" });
      const gtin = (url.searchParams.get("gtin") || "").replace(/\D/g, "");
      if (gtin) p.set("gtin", gtin); else p.set("q", (url.searchParams.get("q") || "").slice(0, 100));
      if (auction) p.set("sort", "endingSoonest");
      r = await fetch(`${EBAY}/buy/browse/v1/item_summary/search?${p}`, { headers });
    } else if (url.pathname === "/image" && req.method === "POST") {
      const { image } = await req.json();
      if (!image || image.length > 2_000_000) return json({ error: "Missing or too-large image" }, 400);
      r = await fetch(`${EBAY}/buy/browse/v1/item_summary/search_by_image?limit=40`, { method: "POST", headers, body: JSON.stringify({ image }) });
    } else {
      return json({ error: "Not found" }, 404);
    }
    const data = await r.json().catch(() => ({}));
    if (!r.ok) return json({ error: (data.errors && data.errors[0] && data.errors[0].message) || "eBay error " + r.status }, r.status);
    // keep listings from the category most results fall in (drops cases, cables, posters and other look-alikes)
    let summaries = data.itemSummaries || [];
    const dom = data.refinement && data.refinement.dominantCategoryId;
    if (dom) { const inDom = summaries.filter(i => (i.categories || []).some(c => c.categoryId === dom) || i.leafCategoryIds && i.leafCategoryIds.includes(dom)); if (inDom.length >= 3) summaries = inDom; }
    const items = summaries.map(i => ({
      title: i.title,
      price: Number(i.price && i.price.value) || 0,
      ship: Number(i.shippingOptions && i.shippingOptions[0] && i.shippingOptions[0].shippingCost && i.shippingOptions[0].shippingCost.value) || 0,
      cond: i.condition || "",
      img: (i.image && i.image.imageUrl) || (i.thumbnailImages && i.thumbnailImages[0] && i.thumbnailImages[0].imageUrl) || "",
      url: i.itemWebUrl,
      id: i.itemId,
      offer: (i.buyingOptions || []).includes("BEST_OFFER") || undefined,
      created: i.itemCreationDate || undefined,
      bids: i.bidCount ?? undefined,
      bid: i.currentBidPrice ? Number(i.currentBidPrice.value) || 0 : undefined,
      end: i.itemEndDate || undefined,
    })).map(x => (x.bid ? { ...x, price: x.bid } : x));
    return json({ total: data.total || items.length, items });
  },
};

async function notify(topic, title, msg, click) {
  await fetch("https://ntfy.sh/" + topic, { method: "POST", body: msg, headers: { Title: title, Priority: "high", Tags: "rotating_light", ...(click ? { Click: click } : {}) } });
}

async function bbSearch(env, q, size = 10) {
  const words = q.split(/\s+/).filter(w => w.length > 1).slice(0, 6).map(w => "search=" + encodeURIComponent(w.replace(/[()&=]/g, ""))).join("&");
  if (!words) return [];
  const r = await fetch(`https://api.bestbuy.com/v1/products(${words})?apiKey=${env.BESTBUY_KEY}&format=json&pageSize=${size}&show=sku,name,salePrice,onlineAvailability,inStoreAvailability,url,image`);
  const d = await r.json().catch(() => ({}));
  return (d.products || []).map(p => ({ sku: p.sku, name: p.name, price: p.salePrice, online: !!p.onlineAvailability, instore: !!p.inStoreAvailability, url: p.url, img: p.image }));
}

// Runs every minute from the Cron Trigger: checks each watched item and sends a phone alert when it comes back in stock.
async function checkRestocks(env, force) {
  if (!env.KV) return;
  const cfg = (await env.KV.get("watch", "json")) || { items: [] };
  const state = (await env.KV.get("state", "json")) || {};
  const status = (await env.KV.get("status", "json")) || {};
  let changed = false;
  for (const it of cfg.items || []) {
    if (it.paused || !env.BESTBUY_KEY) continue;
    let prods;
    try { prods = await bbSearch(env, it.q, 10); } catch (e) { continue; }
    if (it.max > 0) prods = prods.filter(p => !p.price || p.price <= it.max);
    const hits = [];
    for (const p of prods) {
      const key = "bb" + p.sku, was = state[key];
      if (was !== p.online) { state[key] = p.online; changed = true; }
      if (p.online && was === false && cfg.ntfy) await notify(cfg.ntfy, "Restock at Best Buy", `${p.name} is back in stock for $${p.price}`, p.url);
      hits.push({ store: "Best Buy", name: p.name, price: p.price, online: p.online, instore: p.instore, url: p.url, img: p.img });
    }
    const sig = JSON.stringify(hits.map(h => [h.name, h.online, h.price]));
    if (!status[it.id] || status[it.id].sig !== sig) { status[it.id] = { ...(status[it.id] || {}), sig, hits, at: Date.now() }; changed = true; }
  }
  // eBay deal watch: new Buy It Now listings at or under your max price (every 10 minutes to stay inside eBay's daily limit)
  if (env.EBAY_CLIENT_ID && (force || new Date().getUTCMinutes() % 10 === 0)) {
    let token = null; try { token = await getToken(env); } catch (e) { }
    const seen = (await env.KV.get("seen", "json")) || {};
    let seenChanged = false;
    for (const it of (cfg.items || []).filter(i => !i.paused && i.max > 0).slice(0, 10)) {
      if (!token) break;
      const p = new URLSearchParams({ q: it.q, limit: "20", sort: "newlyListed", filter: `buyingOptions:{FIXED_PRICE},priceCurrency:USD,price:[..${it.max}],conditionIds:{1000}` });
      let d; try { d = await (await fetch(`${EBAY}/buy/browse/v1/item_summary/search?${p}`, { headers: { Authorization: "Bearer " + token, "X-EBAY-C-MARKETPLACE-ID": "EBAY_US" } })).json(); } catch (e) { continue; }
      const list = (d.itemSummaries || []).filter(x => x.price && Number(x.price.value) <= it.max);
      const prev = seen[it.id];   // first run only remembers what's there, so you aren't flooded
      const ids = new Set(prev || []);
      const fresh = prev ? list.filter(x => !ids.has(x.itemId)) : [];
      for (const x of fresh.slice(0, 3)) if (cfg.ntfy) await notify(cfg.ntfy, "eBay deal: " + it.q, `${x.title} for $${x.price.value}`, x.itemWebUrl);
      if (!prev || fresh.length) { seen[it.id] = [...new Set([...list.map(x => x.itemId), ...(prev || [])])].slice(0, 200); seenChanged = true; }
      const deals = list.slice(0, 5).map(x => ({ store: "eBay", name: x.title, price: Number(x.price.value), online: true, url: x.itemWebUrl, img: (x.image && x.image.imageUrl) || "" }));
      const sig = "e" + JSON.stringify(deals.map(h => [h.name, h.price]));
      const cur = status[it.id] || {};
      if (cur.esig !== sig) { status[it.id] = { ...cur, esig: sig, deals, at: Date.now() }; changed = true; }
    }
    if (seenChanged) await env.KV.put("seen", JSON.stringify(seen));
  }
  if (changed) { await env.KV.put("state", JSON.stringify(state)); await env.KV.put("status", JSON.stringify(status)); }
  const last = Number(await env.KV.get("lastRun")) || 0;   // free KV allows 1,000 writes a day, so only note the time every 15 minutes
  if (force || Date.now() - last > 15 * 60 * 1000) await env.KV.put("lastRun", String(Date.now()));
}

async function getToken(env) {
  if (cached.token && Date.now() < cached.exp) return cached.token;
  const r = await fetch(`${EBAY}/identity/v1/oauth2/token`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded", Authorization: "Basic " + btoa(`${env.EBAY_CLIENT_ID}:${env.EBAY_CLIENT_SECRET}`) },
    body: "grant_type=client_credentials&scope=" + encodeURIComponent("https://api.ebay.com/oauth/api_scope"),
  });
  const j = await r.json();
  if (!r.ok) throw new Error(j.error_description || r.status);
  cached = { token: j.access_token, exp: Date.now() + (j.expires_in - 300) * 1000 };
  return cached.token;
}
