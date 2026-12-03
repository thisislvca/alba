# Alba website

Astro + Tailwind CSS landing page for `alba.lvca.me`. Static output, no app backend and consent-based Google Analytics. Includes support and privacy pages; the latter imports the repository's `PRIVACY.md` at build time. Contact: `alba@lvca.me`.

```sh
nvm use
cd website
bun install --frozen-lockfile
npm run dev
npm run check
npm run build
```

Local preview: http://127.0.0.1:4328. Production files: `website/dist/`.

The design takes inspiration from CodeEdit's centred hero, compact header, product presentation and spacious feature sections: https://www.codeedit.app/ and https://github.com/CodeEditApp/codeedit.app. Implementation, copy and graphics are Alba's; no CodeEdit code or artwork was copied.

## Assets

The website uses Alba's approved SVG mark and actual app captures (made in the former demo mode; new ones use the fixture account). Photo provenance remains documented in [`public/images/demo-media-sources.json`](public/images/demo-media-sources.json); the website ships only compressed screen captures, not new stock photographs. The captures were refreshed from the committed floating gallery UI on October 2, 2026.

To refresh icon exports: `bun run assets`. To refresh screens too, pass a folder containing the original captures: `bun run assets -- /absolute/path/to/raw`. The input filenames are mapped in `scripts/prepare-assets.mjs`; the checked-in WebP files work without access to that folder.

## Publishing

GitHub Pages deploys through `.github/workflows/website.yml`. Changes to `website/`, `PRIVACY.md`, the root Node pin (`.nvmrc`), or the website workflow on `main` automatically check, build, and publish to `https://alba.lvca.me`. Pull requests check and build without publishing. The workflow can also be run manually against `main`.

The `github-pages` environment allows deployment from `main`. App releases use separate manual, version-based workflows described in [`../RELEASING.md`](../RELEASING.md); updating the website does not ship an app build. There is no long-lived release branch to synchronize.

DNS: DNS-only CNAME `alba` to `thisislvca.github.io` in Cloudflare. Keep `public/CNAME` and the configured Astro site origin at `alba.lvca.me`. The former generated `gh-pages` branch is historical and no longer controls deployment. Never publish through the private archive remote (`origin`); use the public repository.

The website copy is written for launch. Download links use the Android application ID (`me.lvca.alba`) by default. Set `PUBLIC_PLAY_STORE_URL` if the confirmed listing differs; all store links share `src/config.ts`. No release version, waitlist, pricing, or donation destination is included.

## Website analytics

Direct `gtag.js` uses measurement ID `G-W026QZQ1MZ` in `src/components/Analytics.astro`. Google Analytics account **Alba** (`411562054`), property **Alba Website** (`558481450`), and web stream `16108441349` are separate from other products. No GTM container snippet is installed.

The tag loads only in production builds on the exact hostname `alba.lvca.me`, after opt-in. Rejecting sends no analytics requests; the footer preferences control permits withdrawal. Ads consent, Google signals, and ad personalization are disabled. The GA property must retain an active **Web hostname traffic / Include only / exactly matches alba.lvca.me** filter. Hostname filtering is not authentication against forged traffic; no Measurement Protocol API secret is used.

The measurement ID is public. Forks should use their own GA property, hostname guard, and privacy disclosure rather than removing the guard and sending to Alba.
