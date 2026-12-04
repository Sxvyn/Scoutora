# Scoutora eBay comps server (free)

Lets Scoutora pull live eBay listings after you scan or photograph an item, without putting your eBay keys in the app.

1. Get eBay keys: developer.ebay.com → Application Keys → **Production** keyset → copy **App ID** and **Cert ID**.
2. Make a free account at **dash.cloudflare.com** → **Workers & Pages** → **Create** → **Create Worker** → name it `scoutora-ebay` → **Deploy**.
3. Click **Edit code**, delete everything, paste all of `worker.js` from this folder, click **Deploy**.
4. Worker → **Settings → Variables and Secrets** → add three **Secrets**:
   - `EBAY_CLIENT_ID` = your App ID
   - `EBAY_CLIENT_SECRET` = your Cert ID
   - `APP_KEY` = any long random text (a password only you know)
5. Copy the Worker's address (like `https://scoutora-ebay.yourname.workers.dev`).
6. In Scoutora: **More → Settings → eBay listings** → paste the address and the same APP_KEY → Save.

Opening the Worker address in a browser should show `{"ok":true,"service":"scoutora-ebay"}`.

## Restock alerts and Best Buy stock (optional)

These run on the same worker. After pasting the newest `worker.js` and clicking **Deploy**:

1. **Storage:** Cloudflare dashboard → **Storage & Databases → KV** → **Create** → name it `scoutora` → **Create**.
   Then open your worker → **Settings → Bindings → Add → KV namespace** → Variable name **`KV`** → pick `scoutora` → **Add binding**.
2. **Check every minute:** worker → **Settings → Trigger events → Add → Cron Triggers** → enter `* * * * *` → **Add**.
3. **Best Buy key (free):** sign up at **developer.bestbuy.com** and copy your API key. Worker → **Settings → Variables and Secrets → Add** → type **Secret**, name `BESTBUY_KEY`, value = your key → **Deploy**.
4. **Phone alerts:** install the free **ntfy** app (Play Store), tap **+**, and subscribe to the topic shown in Scoutora → **More → Stock Monitors**. Tap **Send a test alert** to check.

Target, Walmart, Amazon and Pokémon Center don't allow outside apps to check their stock, so Scoutora gives one-tap links for those instead of automatic checks.

## Google sign-in and cloud save (optional)

Saves your inventory, watchlist, finds and settings to your own worker so they come back after a reinstall or on a new phone. Needs the KV binding from above.

1. Go to **console.cloud.google.com** → create a project (any name, e.g. Scoutora).
2. **APIs & Services → OAuth consent screen** → External → app name `Scoutora`, your email → Save. Under **Audience / Test users**, add your Gmail address.
3. **APIs & Services → Credentials → Create credentials → OAuth client ID** → type **Web application** → under **Authorized JavaScript origins** add `https://sxvyn.github.io` → **Create**. Copy the **Client ID** (ends in `.apps.googleusercontent.com`).
4. Worker → **Settings → Variables and Secrets → Add** → Secret `GOOGLE_CLIENT_ID` = that Client ID → **Deploy**. (Paste the newest `worker.js` too.)
5. In Scoutora: **More → Sign in with Google** → paste the Client ID → **Save Client ID** → **Sign in with Google**.
