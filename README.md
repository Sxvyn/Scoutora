# Scoutora

Free resale sourcing assistant: scan items, check profit, find trending products, and track your inventory.

**Use it:** https://sxvyn.github.io/Scoutora/ — open in Chrome on Android and tap **Install** (iPhone: Safari → Share → Add to Home Screen).

- Single-file web app (`index.html`), installable (PWA) and works offline.
- Your inventory is stored on your device only. Use More → Back Up & Restore to move it.
- Product resale prices were researched in early December 2026; sources are shown on each product.

## Live prices
`.github/workflows/daily-prices.yml` runs every day on GitHub Actions (free). It runs `scripts/build_feed.py`, which pulls TCGplayer market prices for sealed Pokémon, Lorcana and One Piece products from [TCGCSV](https://tcgcsv.com) and saves `data/feed.json` (what the app loads) and `data/history.json` (price history). To refresh by hand: **Actions → Daily price feed → Run workflow**.
