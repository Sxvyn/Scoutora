// Scoutora eBay comps server (Cloudflare Worker, free plan).
// Keeps your eBay keys private and passes searches from the Scoutora app to eBay's Browse API.
// Settings → Variables and Secrets: EBAY_CLIENT_ID, EBAY_CLIENT_SECRET, APP_KEY (any long random text you also paste into Scoutora).

const EBAY = "https://api.ebay.com";
const ALLOWED_ORIGINS = ["https://sxvyn.github.io"];
let cached = { token: "", exp: 0 };

export default {
  async fetch(req, env) {
    const origin = req.headers.get("Origin") || "";
    const cors = {
      "Access-Control-Allow-Origin": ALLOWED_ORIGINS.includes(origin) ? origin : ALLOWED_ORIGINS[0],
      "Access-Control-Allow-Headers": "Content-Type, X-App-Key",
      "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
      "Vary": "Origin",
    };
    if (req.method === "OPTIONS") return new Response(null, { headers: cors });
    const json = (body, status = 200) => new Response(JSON.stringify(body), { status, headers: { ...cors, "Content-Type": "application/json" } });

    const url = new URL(req.url);
    if (url.pathname === "/") return json({ ok: true, service: "scoutora-ebay" });
    if (!env.APP_KEY || req.headers.get("X-App-Key") !== env.APP_KEY) return json({ error: "Wrong app key" }, 401);

    let token;
    try { token = await getToken(env); } catch (e) { return json({ error: "eBay sign-in failed: " + e.message }, 502); }
    const headers = { Authorization: "Bearer " + token, "X-EBAY-C-MARKETPLACE-ID": "EBAY_US", "Content-Type": "application/json" };

    let r;
    if (url.pathname === "/search") {
      const p = new URLSearchParams({ limit: "40", filter: "buyingOptions:{FIXED_PRICE},priceCurrency:USD" });
      const gtin = (url.searchParams.get("gtin") || "").replace(/\D/g, "");
      if (gtin) p.set("gtin", gtin); else p.set("q", (url.searchParams.get("q") || "").slice(0, 100));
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
    const items = (data.itemSummaries || []).map(i => ({
      title: i.title,
      price: Number(i.price && i.price.value) || 0,
      ship: Number(i.shippingOptions && i.shippingOptions[0] && i.shippingOptions[0].shippingCost && i.shippingOptions[0].shippingCost.value) || 0,
      cond: i.condition || "",
      img: (i.image && i.image.imageUrl) || (i.thumbnailImages && i.thumbnailImages[0] && i.thumbnailImages[0].imageUrl) || "",
      url: i.itemWebUrl,
    }));
    return json({ total: data.total || items.length, items });
  },
};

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
