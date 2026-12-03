"""Scoutora live price feed.
Runs daily on GitHub Actions (free). Pulls TCGplayer market prices for sealed
trading-card products from TCGCSV (https://tcgcsv.com, free, no key), keeps a
price history, and writes data/feed.json for the app.
"""
import json, os, time, math, datetime as dt, urllib.request, io

GAMES = {3: "Pokémon", 71: "Lorcana", 68: "One Piece"}
SINCE = "2023-01-01"           # sets published on/after this date
MIN_PRICE = 15                 # ignore cheap sealed items
KEEP = 500                     # products in the feed
HIST_DAYS = 400
# Products also shown in the app's hand-picked Discover list: always include them
PINS = {712102, 712104, 712097, 712094, 654136, 668496, 692947, 672401, 719729}
UA = {"User-Agent": "Scoutora-feed/1.0 (github.com/Sxvyn/Scoutora)"}
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
HFILE = os.path.join(ROOT, "data", "history.json")
FFILE = os.path.join(ROOT, "data", "feed.json")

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

def main():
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
    json.dump({"updated": dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%MZ"),
               "source": "TCGplayer market prices via TCGCSV (tcgcsv.com)", "games": list(GAMES.values()),
               "items": items}, open(FFILE, "w"), separators=(",", ":"), ensure_ascii=False)
    print("feed items:", len(items))

if __name__ == "__main__":
    main()
