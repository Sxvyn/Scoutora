"""Scoutora live price feed.
Runs daily on GitHub Actions (free). Pulls TCGplayer market prices for sealed
trading-card products from TCGCSV (https://tcgcsv.com, free, no key), keeps a
price history, and writes data/feed.json for the app.
"""
import json, os, time, math, base64, datetime as dt, urllib.request, urllib.parse, urllib.error, io

GAMES = {3: "Pokémon", 71: "Lorcana", 68: "One Piece"}
SINCE = "2023-01-01"           # sets published on/after this date
MIN_PRICE = 15                 # ignore cheap sealed items
KEEP = 500                     # products in the feed
HIST_DAYS = 400
# Products also shown in the app's hand-picked Discover list: always include them
TCG_UPDATED = ""
PINS = {712102, 712104, 712097, 712094, 654136, 668496, 692947, 672401, 719729}
UA = {"User-Agent": "Scoutora-feed/1.0 (github.com/Sxvyn/Scoutora)"}
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
HFILE = os.path.join(ROOT, "data", "history.json")
FFILE = os.path.join(ROOT, "data", "feed.json")
WFILE = os.path.join(ROOT, "data", "watchlist.json")
EFILE = os.path.join(ROOT, "data", "ebay_history.json")
EBAY_CUT = 0.85   # asking prices run above sold prices; store a conservative "likely sold" estimate

def get(url, binary=False, tries=3):
    for i in range(tries):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=60) as r:
                b = r.read()
                return b if binary else json.loads(b)
        except Exception as e:
            if i == tries - 1: raise
            time.sleep(2 + i * 3)

def sealed(p):
    names = {x.get("name") for x in p.get("extendedData") or []}
    return not ({"Rarity", "Number"} & names)

def catalog():
    prods, prices = {}, {}
    for cat, game in GAMES.items():
        groups = get(f"https://tcgcsv.com/tcgplayer/{cat}/groups")["results"]
        for g in groups:
            if (g.get("publishedOn") or "")[:10] < SINCE: continue
            gid = g["groupId"]
            try:
                ps = get(f"https://tcgcsv.com/tcgplayer/{cat}/{gid}/products")["results"]
                pr = get(f"https://tcgcsv.com/tcgplayer/{cat}/{gid}/prices")["results"]
            except Exception as e:
                print("skip group", gid, e); continue
            for p in ps:
                if sealed(p):
                    prods[p["productId"]] = {"name": p.get("name") or p.get("cleanName"), "set": g["name"], "game": game,
                        "cat": cat, "gid": gid, "pub": (g.get("publishedOn") or "")[:10],
                        "img": (p.get("imageUrl") or "").replace("_200w", "_400w"), "url": p.get("url")}
            for x in pr:
                if x["productId"] in prods and x.get("marketPrice"):
                    prices[x["productId"]] = {"m": x["marketPrice"], "lo": x.get("lowPrice")}
            time.sleep(0.15)
    return prods, prices

def archive_prices(day, want):
    """Market prices for one past day from TCGCSV's daily archive."""
    import py7zr, tempfile, glob
    raw = get(f"https://tcgcsv.com/archive/tcgplayer/prices-{day}.ppmd.7z", binary=True)
    out = {}
    with tempfile.TemporaryDirectory() as tmp:
        with py7zr.SevenZipFile(io.BytesIO(raw)) as z:
            names = [n for n in z.getnames() if n.count("/") == 3 and n.split("/")[1].isdigit() and int(n.split("/")[1]) in GAMES]
            z.extract(path=tmp, targets=names)
        for f in glob.glob(os.path.join(tmp, "*", "*", "*", "prices")):
            try: data = json.load(open(f))
            except Exception: continue
            for x in data.get("results", []):
                pid = x.get("productId")
                if pid in want and x.get("marketPrice"): out[pid] = x["marketPrice"]
    return out


def ebay_token():
    cid, sec = os.getenv("EBAY_CLIENT_ID", ""), os.getenv("EBAY_CLIENT_SECRET", "")
    if not cid or not sec: return None
    req = urllib.request.Request("https://api.ebay.com/identity/v1/oauth2/token", method="POST",
        data=b"grant_type=client_credentials&scope=" + urllib.parse.quote("https://api.ebay.com/oauth/api_scope", safe="").encode(),
        headers={"Content-Type": "application/x-www-form-urlencoded", "Authorization": "Basic " + base64.b64encode(f"{cid}:{sec}".encode()).decode()})
    try:
        with urllib.request.urlopen(req, timeout=30) as r: return json.loads(r.read())["access_token"]
    except urllib.error.HTTPError as e:
        body = e.read().decode(errors="ignore")[:300]
        hint = " (looks like a Sandbox App ID; use the Production one)" if "-SBX-" in cid else ""
        print(f"eBay token refused ({e.code}): {body}{hint}. App ID length {len(cid)}, Cert ID length {len(sec)}, "
              f"App ID has PRD: {'-PRD-' in cid}, Cert ID starts PRD-: {sec.startswith('PRD-')}, "
              f"spaces: {cid != cid.strip() or sec != sec.strip()}")
        raise


# ---- keep only listings that are really the same item (same rules as the app) ----
import re
JUNK = re.compile(r"\b(lots?|bundle|bulk|wholesale|empty box|box only|case only|no cards|no console|for parts|parts only|broken|not working|untested|as is|replica|inspired|dupe|custom|sticker|decal|poster|keychain|proxy|digital code|code only|read description|damaged|repack|mystery|pick (?:one|your)|you pick|choose|lot of|empty)\b", re.I)
QSTOP = set("new the and for with in of a an sealed brand nib nwt nwb authentic genuine official edition set box size".split())
SYN = [(r"\betb\b", "elite trainer box"), (r"\bsz\b", "size"), (r"\bwmns\b", "womens"), (r"\bpokemon tcg\b", "pokemon"), ("pokémon", "pokemon")]
VARIANT = ["pokemon center", "gs", "td", "ps", "grade school", "toddler", "kids", "youth", "preschool", "womens", "women", "japanese", "korean", "chinese", "graded", "psa", "bgs", "cgc", "signed", "autographed", "used", "pre-owned", "preowned", "refurbished", "case", "display", "mini", "jumbo", "sample", "tester", "travel size", "unboxed"]

def _norm(t):
    x = " " + re.sub(r"(\d)(oz|ml|fl|in|gb|tb|mm|pc|pk|ct)\b", r"\1 \2", str(t).lower()) + " "
    for a, b in SYN: x = re.sub(a, b, x)
    return " " + re.sub(r"\s+", " ", re.sub(r"[^a-z0-9.\s]", " ", x)).strip() + " "

def _relevant(q, title):
    T, NQ = _norm(title), _norm(q)
    Q = [w for w in dict.fromkeys(NQ.split()) if len(w) > 1 and w not in QSTOP and not w.startswith("-")]
    if not Q: return True
    for v in VARIANT:
        if f" {v} " in T and f" {v} " not in NQ: return False
    hit = 0
    for w in Q:
        if f" {w} " in T or f" {w.rstrip('s')} " in T or (len(w) > 4 and w in T): hit += 1
        elif re.search(r"\d", w): return False
    return hit / len(Q) >= (1 if len(Q) <= 2 else .6)

def clean_comps(q, items):
    q = re.sub(r"\s-\S+", "", q or "")
    L = items
    A = [i for i in L if JUNK.search(q) or not JUNK.search(i.get("title", ""))]
    if len(A) >= 3: L = A
    if q:
        B = [i for i in L if _relevant(q, i.get("title", ""))]
        if B: L = B
    return L or items

SOLD_CHECK = 4   # listings per item to read sold counts from (eBay allows 5,000 calls a day)
_TOKEN = {"t": ""}

def eget(path):
    req = urllib.request.Request("https://api.ebay.com" + path, headers={"Authorization": "Bearer " + _TOKEN["t"], "X-EBAY-C-MARKETPLACE-ID": "EBAY_US"})
    with urllib.request.urlopen(req, timeout=30) as r: return json.loads(r.read())

def ebay_prices(now):
    """Live eBay asking prices for everything in data/watchlist.json (needs EBAY_CLIENT_ID/SECRET secrets)."""
    token = ebay_token()
    if not token or not os.path.exists(WFILE):
        print("eBay: no keys yet, skipping"); return None
    _TOKEN["t"] = token
    watch = json.load(open(WFILE))
    hist = json.load(open(EFILE)) if os.path.exists(EFILE) else {}
    stamp = now.strftime("%Y-%m-%dT%H:%M")
    out = []
    for w in watch:
        p = {"limit": "100", "filter": "buyingOptions:{FIXED_PRICE},priceCurrency:USD,conditionIds:{1000|1500}", "fieldgroups": "MATCHING_ITEMS,CATEGORY_REFINEMENTS"}
        if w.get("gtin"): p["gtin"] = w["gtin"]
        else:
            q = w["q"]
            # cheap single items get swamped by lots and sealed cases: leave those out
            if w.get("cat") in ("Trading cards", "Toys", "Collectibles") and (w.get("retail") or 999) < 40: q += " -lot -display -case -bulk"
            p["q"] = q
        try: data = eget("/buy/browse/v1/item_summary/search?" + urllib.parse.urlencode(p))
        except Exception as e:
            print("eBay fail", w["id"], e); continue
        sums = data.get("itemSummaries", []) or []
        dom = (data.get("refinement") or {}).get("dominantCategoryId")
        if dom:
            ind = [i for i in sums if any(c.get("categoryId") == dom for c in i.get("categories") or [])]
            if len(ind) >= 3: sums = ind
        sums = clean_comps(w.get("q", "") if not w.get("gtin") else "", [i for i in sums if i.get("price")])
        data["itemSummaries"] = sums
        ps = sorted(float(i["price"]["value"]) + float(((i.get("shippingOptions") or [{}])[0].get("shippingCost") or {}).get("value", 0) or 0)
                    for i in sums)
        if len(ps) < 3: continue
        core = ps[int(len(ps) * .1): max(int(len(ps) * .9), int(len(ps) * .1) + 1)]
        med = core[len(core) // 2]
        h = hist.setdefault(w["id"], {}); h[stamp] = round(med * EBAY_CUT, 2)
        keys = sorted(h)[-400:]; hist[w["id"]] = h = {k: h[k] for k in keys}
        def ch(hours):
            target = (now - dt.timedelta(hours=hours)).strftime("%Y-%m-%dT%H:%M")
            past = [k for k in keys if k <= target]
            return round((h[keys[-1]] - h[past[-1]]) / h[past[-1]] * 100, 1) if past else None
        # sales: eBay reports how many each multi-quantity listing has sold; add up the top listings
        sold, checked = 0, 0
        for it in (data.get("itemSummaries") or [])[:SOLD_CHECK]:
            try:
                d = eget("/buy/browse/v1/item/" + urllib.parse.quote(it["itemId"], safe=""))
                sold += sum(int(a.get("estimatedSoldQuantity") or 0) for a in d.get("estimatedAvailabilities") or []); checked += 1
            except Exception: pass
        img = next(((i.get("image") or {}).get("imageUrl") for i in data.get("itemSummaries", []) if (i.get("image") or {}).get("imageUrl")), "")
        e = {"id": w["id"], "est": h[keys[-1]], "ask": round(med, 2), "low": round(core[0], 2), "high": round(core[-1], 2),
             "n": data.get("total", len(ps)), "sold": sold, "checked": checked, "c7": ch(24 * 7), "c30": ch(24 * 30), "h": [[k, h[k]] for k in keys]}
        for k in ("name", "cat", "retail", "stores", "brand"):
            if k in w: e[k] = w[k]
        if img: e["img"] = img.replace("s-l225", "s-l500")
        out.append(e)
        time.sleep(0.1)
    json.dump(hist, open(EFILE, "w"), separators=(",", ":"))
    print("eBay priced:", len(out))
    return out

def main():
    global TCG_UPDATED
    try: TCG_UPDATED = urllib.request.urlopen(urllib.request.Request("https://tcgcsv.com/last-updated.txt", headers=UA), timeout=20).read().decode().strip()
    except Exception: TCG_UPDATED = ""
    today = dt.date.today()
    prods, prices = catalog()
    print("sealed products with prices:", len(prices))
    hist = json.load(open(HFILE)) if os.path.exists(HFILE) else {}
    hist = {int(k): v for k, v in hist.items()}
    if not hist:  # first run: backfill from daily archives (weekly points for ~6 months, daily for last week)
        days = sorted({today - dt.timedelta(d) for d in list(range(1, 8)) + list(range(14, 190, 7))})
        want = set(prices)
        for d in days:
            try:
                ap = archive_prices(d.isoformat(), want)
                for pid, m in ap.items(): hist.setdefault(pid, {})[d.isoformat()] = round(m, 2)
                print("archive", d, len(ap))
            except Exception as e: print("archive fail", d, e)
    for pid, x in prices.items():
        hist.setdefault(pid, {})[today.isoformat()] = round(x["m"], 2)
    cut = (today - dt.timedelta(HIST_DAYS)).isoformat()
    hist = {pid: {d: v for d, v in h.items() if d >= cut} for pid, h in hist.items() if pid in prods}

    def change(h, days):
        ds = sorted(h); 
        if len(ds) < 2: return None
        target = (today - dt.timedelta(days)).isoformat()
        past = [d for d in ds if d <= target]
        base = h[past[-1]] if past else None
        if not base: return None
        return round((h[ds[-1]] - base) / base * 100, 1)

    items = []
    for pid, x in prices.items():
        p, h = prods[pid], hist.get(pid, {})
        if pid not in PINS and (x["m"] < MIN_PRICE or not x["lo"] or len(h) < 5): continue   # skip thinly traded items
        it = {"id": pid, "name": p["name"], "set": p["set"], "game": p["game"], "img": p["img"], "url": p["url"],
              "pub": p["pub"], "m": round(x["m"], 2), "lo": x["lo"],
              "c7": change(h, 7), "c30": change(h, 30), "c90": change(h, 90),
              "h": [[d, h[d]] for d in sorted(h)]}
        # trending score: recent % rise, weighted toward items with real money in them
        c = it["c30"] if it["c30"] is not None else (it["c7"] or 0)
        it["score"] = round(c * min(1.0, math.log10(max(x["m"], 10)) / 2.3), 2)
        items.append(it)
    items.sort(key=lambda i: i["score"], reverse=True)
    items = items[:KEEP] + [i for i in items[KEEP:] if i["id"] in PINS]
    os.makedirs(os.path.dirname(FFILE), exist_ok=True)
    json.dump({str(k): v for k, v in hist.items()}, open(HFILE, "w"), separators=(",", ":"))
    now = dt.datetime.now(dt.timezone.utc)
    try: eb = ebay_prices(now)
    except Exception as e: print("eBay error", e); eb = None
    if eb is None and os.path.exists(FFILE):   # keep the last eBay prices if this run couldn't refresh them
        try: eb = json.load(open(FFILE)).get("ebay")
        except Exception: eb = None
    json.dump({"updated": now.strftime("%Y-%m-%dT%H:%MZ"), "tcg_source_updated": TCG_UPDATED, "ebay": eb or [],
               "source": "TCGplayer market prices via TCGCSV (tcgcsv.com)", "games": list(GAMES.values()),
               "items": items}, open(FFILE, "w"), separators=(",", ":"), ensure_ascii=False)
    print("feed items:", len(items))

if __name__ == "__main__":
    main()
