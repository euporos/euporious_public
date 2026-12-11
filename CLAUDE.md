# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Common commands

Run everything inside the flake's devShell (`nix develop`, or direnv): it pins **JDK 21** and a Clojure CLI built against it. XTDB 2.1 does not run on Java 25+.

The dev workflow goes through Biff 2's task runner (`com.biffweb.tasks`), started by `dev/tasks.clj` via the `:dev` alias.

- `clj -M:dev dev` — start the dev server (HTTP on 8080 or `PORT`, nREPL on `NREPL_PORT`, Tailwind watcher, files are re-evaluated on save). The profile comes from `-Dbiff.env.BIFF_PROFILE=dev` in the alias.
- `clj -M:dev help` — list the tasks (`uberjar`, `test`, `css`, `format`, `lint`, …). Biff's own deploy tasks (`deploy`, `prod-*`) are removed in `dev/tasks.clj`; see Deployment.
- `clj -M:dev test` — run all tests with Kaocha (`tests.edn`). `clj -M:dev test --focus euporious.signin-test` for one namespace.
- `clj -M:dev uberjar` — build `target/jar/app.jar` (cleans `target/`, compiles, builds the CSS).
- `clj -M:prod` — production entry point from source (`-m euporious`, `BIFF_PROFILE=prod`).
- In the REPL (`dev/repl.clj` has helpers), `(euporious/refresh)` stops the system, reloads changed namespaces and starts it again. Needed for everything captured at start: `initial-system`, the middleware chain, background tasks, `config.env`.
- Custom tasks: add an entry to the `tasks` map in `dev/tasks.clj`; each task lives in its own namespace under `dev/tasks/` and is resolved lazily.
- Frontend tooling: Tailwind CSS v4 + DaisyUI. `pnpm` is the package manager (`flake.nix` exposes both `tailwindcss` and `pnpm` via the direnv-activated devShell).

Two things in `dev/tasks/` exist because of NixOS and the alias name — keep them:

- `init` replaces Biff's `init` task (which `dev` runs first). Biff's version downloads prebuilt `clj-kondo`/`cljfmt`/`tailwindcss` binaries into `target/bin` when the ones on `PATH` don't have the exact configured version; those binaries cannot run on NixOS.
- `dev` wraps Biff's `dev` task: when `target/resources` is missing, Biff restarts itself with a hard-coded `clojure -M:run dev`; our alias is `:dev`.

`:biff.tasks/tailwind-version` in `resources/config.edn` must equal what `tailwindcss --version` prints in the devShell (currently 4.1.17). On a mismatch the `css` task ignores the binary on `PATH` and tries to download one. After `nix flake update`, check and adjust it. `format` and `lint` likewise want cljfmt/clj-kondo on `PATH` in the versions Biff pins; they are not in the devShell and those two tasks are untested here.

## Architecture

This is a **Biff 2** (Jacob O'Bryant's Clojure web framework) app: Ring + Reitit + XTDB 2.1 + Rum + HTMX. Biff 2 is a set of released Maven libraries (`com.biffweb/{core,config,ring,authenticate,background,xtdb}` 2.0.7, plus `tasks` in `:dev`); there is no git or snapshot dependency on Biff or XTDB any more. Migrated from a pre-release Biff git SHA in December 2026 (`BIFF2_PLAN.md`). Biff 2's defaults are SQLite and its fx/graph libraries — we use neither: storage stays XTDB through `com.biffweb/xtdb`.

### Entry point and module composition

`src/euporious.clj` is the main namespace. `biff.core/start` gets `initial-system`, the module list and a start order; the four Biff modules (`biff.config`, `biff.xtdb`, `biff.background`, `biff.ring`) start in that order and put their keys into the system map (`@euporious/system`). `biff.ring` merges the system map into every request, so handlers find `:biff.xtdb/node`, config keys etc. on the request (`ctx`).

Feature modules are plain maps. The keys we use: `:routes` / `:api-routes` (read by `euporious.sites`, per site) and `:biff.background/tasks`. Do **not** use `:biff.ring/routes` in a module: `biff.ring` serves those on every host, bypassing the site dispatch. `:biff.ring/handler` is set explicitly to our host-dispatching handler.

Helpers Biff 2 no longer ships (`render`, `wrap-render-rum`, `reitit-handler`, `form`, `base-html`, `wrap-https-scheme`) live in `euporious.lib`. Secrets from `#biff/secret` are delays: unwrap with `(force (:smtp/pass ctx))`.

### Multi-domain host-based routing

One process serves several sites, chosen by **exact** `Host` match (port stripped, case-insensitive). See `MULTI_DOMAIN_SETUP.md` for how to add a site.

- Each site is a map (`:id`, `:hosts`, `:dev-hosts`, `:modules`, optional `:auth {:emails #{…}}` and `:headers`) defined next to its feature code (`tv-archiv/site`, `secrets/site`, `decap-sites/site`) and listed in `euporious/sites`. `src/euporious/sites.clj` derives everything from that list: one Reitit handler per site, a per-site Biff auth module with its own email allowlist, and the global `modules` list (schema/tasks/queues/:on-tx only; routes are never served from it).
- Unknown hosts get a plain 404 — there is no fallback site. `:dev-hosts` (`tv.localhost`, `localhost`, `ots.localhost`, `decap.localhost`) are only honoured when `:euporious/dev-hosts?` is true (`#profile`, dev only).
- `:euporious/base-url` is set per request from the registered host; the OTS share links are built from it. Redirects after sign-in are relative paths that Ring resolves against the request, which is why `lib/wrap-https-scheme` (scheme from `X-Forwarded-Proto`) matters behind nginx.
- Sessions are tagged with the site id at login (`mid/wrap-site-session`); a session whose `:site` differs from the current site is treated as signed out. Sessions from before this check have no tag, so everyone signs in once more after the deploy.
- **poleshook.com** (Decap CMS OAuth) reaches the app through `oksana.nix`, which proxies `/api/oauth/` there with `Host: poleshook.com` — that is what the `:decap` site is for. It used to work only through the old "unknown host → tv-archiv" fallback.
- `wrap-resource` (CSS/JS and the exported `:static` pages such as `/about/`) still runs before site dispatch, so those files are reachable on every registered host *and* on unknown ones.

### Feature modules (under `src/euporious/`)

- `home.clj` — the German `/signin` page in the shared `ui/base` frame (email form, then code form on `?sent-to=`), with reCAPTCHA when configured. Used by the OTS site.
- `tv_archiv.clj` plus the `tv_archiv/` directory — movie/TV archive UI with Malli query-param schemas; consumes TMDB-enriched metadata.
- `tmdb.clj` — TMDB API client used by the Clojure side.
- `secrets.clj` — one-time-secrets (OTS) service. Storage is an in-memory atom with expiry and single-view semantics, **not** XTDB. Secrets are text or files (≤ 20 MiB): multipart uploads use ring's `byte-array-store` (configured in `middleware.clj`'s `wrap-site-defaults`) so file contents never touch disk; revealing a file secret responds with a `Content-Disposition: attachment` download. A background task (`purge-expired!`, declared via the module's `:biff.background/tasks`) sweeps expired entries every 10 min — tasks and the middleware chain are captured at system start, so changes there need `(euporious/refresh)`, not just a re-eval. **Prod gotcha:** the reverse proxy needs `client_max_body_size 21m;` (set on the `ots.olivermotz.net` vhost in the NixOS server config, see Deployment below), otherwise nginx rejects uploads before they reach the app.
- `family.clj` (+ generated `family/tapes.clj`) — private family video site `unsere-videos.de` (until 2026-12-11 `family.olivermotz.net`, now a 301 there; the app still lists the old host in `:hosts`). Own page frame and CSS (`resources/public/css/family.css`, self-hosted Fraunces font, `js/family.js`), **nothing from CDNs** (`ui/base` loads htmx/hyperscript from unpkg, so the family pages don't use it) and a strict CSP. `/video/NN.mp4|jpg` only checks the session and answers with `X-Accel-Redirect: /_video/…`; nginx serves the files from the internal location (alias `/srv/familienvideos`, filled by `projects/familienvideos/scripts/publish.sh`). In dev (`:family/x-accel? false`) the app streams them itself with range support from `:family/video-dir`. `tapes.clj` is generated by `projects/familienvideos/scripts/gen-tapes.py` from the encoded MKVs; re-run it when tapes or chapter names change. Allowlist: `FAMILY_EMAILS` in the prod `config.env` (config.env is read at startup only: after editing it, `sudo systemctl restart euporious_public.service` on vps-2 — no redeploy needed). Player-page views and downloads are logged to the `family-access` table, shown on `/protokoll` (admin only). `/?email=…` prefills the address field on the sign-in page — the QR codes on the Christmas 2026 cards (`~/ARBEITSSD/projects/xmas2026`) rely on it, so keep it working.
- `fewo.clj` + `fewo/` — family-only booking site for the vacation apartment, `family.bickels-ferienwohnungen.de` (dev `fewo.localhost`). Built from `FEWO_PLAN.md` (sections 1–8); not deployed yet (section 9, server entry and prod `config.env`, is still open). Same hardening as the video site (own frame and `css/fewo.css`, no JavaScript at all, CSP `script-src 'none'`, no reCAPTCHA, 10-minute codes). Pure parts: `fewo.config` (parses `FEWO_EMAILS`/`FEWO_APPROVERS`/`FEWO_NOTIFY`, entries `Name <email>` or plain; an approver missing from `FEWO_EMAILS` is logged as an error and gets nothing), `fewo.rules` (half-open stays, overlaps, transitions, roles), `fewo.calendar`, `fewo.mail` (who gets which mail, German texts), `fewo.ics` (feed for step 2, no route yet). One table `stay`; writes use `execute-tx` with SQL `ASSERT`s, so overlap and status are re-checked at write time. Every notification attempt is recorded in `:stay/mails`; failed ones show on the stay page with a resend button for approvers. A signed-out GET of `/aufenthalt/<id>` or `/anfrage` stores the path in the session (`:fewo/next`), and `/` redirects there after the sign-in — mail links rely on this. Mail recipients (`fewo.mail/plan`): approvers get requests/withdrawals/cancellations, the requester gets the decision, `FEWO_NOTIFY` (Sabine) only confirmations and cancellations, `FEWO_COPY_ALL` (Susanne; Oliver during the trial) a copy of everything including their own actions — one mail per address and event. Every new stay starts as a request, an approver's own too (decided 2026-12-10, after the first deploy); approvers may confirm their own requests. Approver = in `FEWO_APPROVERS` *and* `FEWO_EMAILS` (replaces `settings/admin-email` for this site); removing someone from `FEWO_EMAILS` signs them out on the next request.
- `auth.clj` — what `biff.authenticate` needs from the app: `get-user-id` and `create-user` (synchronous upsert on `:user/email`, so a brand-new user is signed in on the first attempt), the address check, and `wrap-existing-user`: a session whose `:uid` has no user document counts as signed out (existing users are cached in an atom, so this costs one query per user and process).
- `decap_sites.clj` — GitHub OAuth backend so Decap CMS can authenticate against per-site OAuth credentials.
- `email.clj` — sign-in mail over plain SMTP (jakarta.mail/Angus) through the own `technical@olivermotz.com` account, used for the email auth flow.
- `schema.clj` — Malli schemas, one per attribute (`:user/email`, `:family-access/at`, …), registered with `biff.core/register`. `biff.xtdb` validates the documents it writes against them, so add the schema before writing a new attribute.
- `lib.clj`, `legal.clj`, `ui.clj`, `middleware.clj`, `settings.clj`, `calendar/` — supporting modules.

The admin email is `settings/admin-email`; sites restrict sign-in via their `:auth :emails` allowlist.

### Sign-in

Code-only email sign-in through `com.biffweb/authenticate`; there are no sign-in links and no separate sign-up. `sites/auth-module` mounts `biff.auth/routes` once per site that has `:auth`, with that site's allowlist, code lifetime (`:code-minutes`, default 10) and mail template:

- `POST /_biff/auth/send-code`, `/_biff/auth/verify-code`, `/_biff/auth/signout`. They run behind our site middleware, so they need the anti-forgery token (`lib/form` adds it).
- Biff redirects to the site's `:biff.auth/signin-page` with `?sent-to=<email>` or `?error=invalid-email|captcha|send-failed|invalid-code`; the sign-in pages (`home.clj`, `family.clj`) render from those. A code allows three wrong attempts and works once.
- `sites/wrap-signin-guards` sits around Biff's routes. Every new code replaces the previous one, and SMTP sometimes takes 20 s, so double clicks used to leave people with a dead code (2026-12-10, Susanne on the Ferienwohnung site). Now no new code is issued while one younger than `resend-pause-seconds` (2 min) is pending (`?error=already-sent`). Biff reports every verify failure as `invalid-code`; the guard tells apart `code-locked`, `code-expired`, `no-code`, and `invalid-code&left=n`. Pending codes are kept per address, not per site, so the pause applies only after the site's allowlist check.
- Pending codes are stored through `biff.xtdb`'s key-value store (table `biff-xtdb-kv`), users in `user`.
- `biff.authenticate` throws an `AssertionError` when asked to check a captcha without keys. `sites/wrap-captcha-setting` sets `:biff.auth/skip-captcha` for sites with `:recaptcha? false` and whenever the keys are missing (dev). The captcha is checked on `send-code` only.
- Sign-out clears the whole session.
- nginx rate-limits the auth paths of the family site; the path prefix is now `/_biff/auth/` (was `/auth/`).

### Storage

XTDB 2.1.0 (released), started by `com.biffweb/xtdb`. Local storage in `storage/xtdb2/` below the working directory (`:biff.xtdb/storage :local`); the old snapshot-era data in `storage/` is not read and was not migrated — the only data were users and the family access log. Queries: `(biff.xtdb/q ctx {:select … :from [:user]})` (HoneySQL) — the table is the keyword namespace of the attributes; writes: `biff.xtdb/submit-tx` (async) / `execute-tx` (sync). XTDB also opens a Postgres-wire port on a random 127.0.0.1 port; nothing uses it. Tests use `:biff.xtdb/storage :memory` + `:biff.xtdb/log :memory` (`test/euporious/site_client.clj`).

- **`SELECT *` through the connection pool breaks** once a table's documents gain attributes over time: `biff.xtdb/q` goes through Biff's Hikari pool over pg-wire, the cached prepared statement's result type changes and Postgres answers "cached plan must not change result type" — and Hikari marks the connection broken, so the next requests fail too. `euporious.fewo` therefore queries `stay` on the node (`(biff.xtdb/q (dissoc ctx :biff.xtdb/connection-pool) …)`). Fixed column lists with stable types (`user`, `family-access`) are fine.
- **Snapshot-era storage at the new path:** the pre-Biff-2 XTDB snapshot wrote to the same `storage/xtdb2/` directory. XTDB 2.1 cannot read that local log ("Unknown protobuf message type: MESSAGE_NOT_SET" from `LocalLog` at startup); the node still starts, but every synchronous write (e.g. storing a sign-in code) then hangs forever. Locally the old directory was moved aside to `storage/xtdb2.snapshot-era-2026-12-10` on 2026-12-10. Check the prod working directory for the same before relying on sign-in there.

The JVM needs `--add-opens=java.base/java.nio=ALL-UNNAMED` (Arrow) and should get `--enable-native-access=ALL-UNNAMED`; both are in the `:dev`/`:prod` aliases and must be in the systemd unit.

#### Jetty and XTDB

`xtdb-core` carries `:exclusions [info.sunng/ring-jetty9-adapter]`: the app runs Biff's Jetty, never XTDB's HTTP server module, and that adapter once pulled a second Jetty line onto the classpath (every request then logged `NoSuchFieldError … CONTENT_NOT_CONSUMED` *after* the page had rendered — easy to miss; prod went down with a 502 on 2026-07-30 after a floating XTDB snapshot moved). When bumping Biff or XTDB, check `clj -A:dev -Stree | grep jetty`: everything `org.eclipse.jetty*` must be one 12.1.x version. (`jetty-alpn-server 10.0.15` comes directly from `xtdb-core` and is harmless.) Then run the jar and look at the log *after* a response.

### Configuration

`config.env` (gitignored) holds runtime config: `PORT` (prod: 5000), `HOST`, `NREPL_PORT`, `COOKIE_SECRET`, `TMDB_API_KEY`, `SMTP_HOST`, `SMTP_PORT`, `SMTP_USER`, `SMTP_PASS`, `SMTP_FROM` (optional `SMTP_TLS`/`SMTP_SSL`), `RECAPTCHA_SITE_KEY`, `RECAPTCHA_SECRET_KEY`, `FAMILY_EMAILS`, `FAMILY_VIDEO_DIR`, `FEWO_EMAILS`, `FEWO_APPROVERS`, `FEWO_NOTIFY`, `FEWO_COPY_ALL`, `FEWO_SMTP_USER`, `FEWO_SMTP_PASS` (the Ferienwohnung sends from its own netcup mailbox; unset → global SMTP account; put the password in single quotes, since an unquoted `#` starts a comment in config.env), `DECAP_POLESHOOK_CLIENT_ID`, `DECAP_POLESHOOK_CLIENT_SECRET`. No longer read since the Biff 2 migration: `DOMAIN`, `JWT_SECRET`, `PROD_XTDB_STORAGE`, `XTDB_STORAGE_*`, `MAILERSEND_*`. `resources/config.edn` maps them to config keys; Biff's own keys are now `:biff.ring/*`, `:biff.xtdb/*`, `:biff.auth/*`, `:biff.tasks/*`.

Biff reads `config.env` from the **process working directory**, not from the repo
root — see `com.biffweb.config` (config.env → real env vars → `biff.env.*`
system properties, later sources winning). In prod the systemd unit's
`WorkingDirectory` is `/home/phylax/projects/euporious_public`, while the git
checkout is one level deeper in `euporious_public/`, so the file that is actually
read is `/home/phylax/projects/euporious_public/config.env`. The stale
`config.env` inside the checkout (a copy of the template, all values empty) is
ignored — don't edit that one when changing prod config. An empty value is the
same as unset: `#biff/secret` returns nil, and `email/send-email` then silently
falls back to `send-console` instead of sending over SMTP.

Sessions last a year (`:biff.ring/session-max-age` in `config.edn`, app-wide).
`send-email` sends real mail whenever SMTP host, user and password are set; otherwise it prints the mail (and the code) to the console. reCAPTCHA no longer plays a part in that decision.

Email: `email.clj` sends over SMTP (same code as euporious2; MailerSend was dropped
2026-11-16). Any send failure is caught, logged via `log/error` and returns false,
so `biff.authenticate` redirects to `?error=send-failed` instead of a 500. Use
jakarta.mail (Angus) only — adding postal/com.sun.mail breaks SMTP in the
uberjar (`NoSuchProviderException: smtp`).

## Deployment

Production is **not** deployed the standard Biff way (Biff's deploy tasks and `server-setup.sh` are removed). The app runs on the NixOS server **netcup-vps-2** (aarch64), whose flake config lives at `/media/lapdaten/ARBEITSSD/dev/servers/vps2/netcup-vps-2` (on the box: `/etc/nixos`, a checkout tracking `origin/main`).

- `euporious_public.nix` in that repo defines everything: nginx vhosts generated from one `sites` list (`ots.olivermotz.net`, `tobys-archiv.de`, `unsere-videos.de` with its internal `/_video/` location and `limit_req` on `/_biff/auth/`, plus 301 redirects from `www.unsere-videos.de` and the old `family.olivermotz.net`; ACME/SSL, gzip, `client_max_body_size`), all proxying to `127.0.0.1:5000`, plus the `euporious_public` systemd service running the uberjar from `/home/phylax/projects/euporious_public/euporious_public/target/jar/app.jar` with `BIFF_PROFILE=prod` (the `ExecStart` path is relative to `WorkingDirectory=/home/phylax/projects/euporious_public`).
- Note the prod port is **5000**, not the dev 8080.
- nginx/system changes ship via `nix run .#deploy` in the server repo — commit **and push** first; the deploy hard-resets the box to `origin/main` and rebuilds there.
- App code changes: run **`nix run .#deploy-prod`** from this repo. The flake app checks `main` against `origin/main` (offering a `--force-with-lease` push), runs `/etc/nixos/scripts/euporious_public_redeploy.sh` over `ssh vps-2`, then tags the deployed commit `deployed-<UTC timestamp>` and pushes the tag. The server script stops the service, hard-resets the box's checkout (`/home/phylax/projects/euporious_public/euporious_public`) to `origin/main`, builds the uberjar (`nix develop --command clj -M:dev uberjar`), and starts the service again — so there is downtime during the build, and the in-memory OTS secrets are lost on every redeploy. The script runs under `set -euo pipefail` and copies the current jar to `/home/phylax/projects/euporious_public/app.jar.prev` before building; a failed build is rolled back to that jar and the script exits non-zero (it used to ignore the build's exit code and restart the service against a jar the `clean` step had just deleted — that is the 502 in "XTDB snapshot pin" above).

## Python TMDB enrichment scripts

The top-level `*.py` scripts are a separate workflow (independent of the Clojure app) that enriches an org-mode movie file with TMDB metadata.

- `match_movies.py` — fuzzy-match org-mode titles to TMDB IDs using `rapidfuzz`; writes a CSV with confidence tiers (HIGH/MEDIUM/LOW) for review.
- `enrich_metadata.py` — read that CSV, fetch full TMDB details (year, runtime, director, cast, genres, countries, IMDB id, rating), and write them back as org properties. Skips entries already marked `:BACKFILLED:`. Rate-limited to ~4 req/s.
- `update_tmdb_from_api.py` / `update_tmdb_from_suggested.py` — populate `:TMDB_ID:` / `:TMDB_TITLE:` for entries flagged with `:SUGGESTED_SEARCH:`.
- Related helpers: `enrich_org_tmdb.py`, `match_movies_suggested.py`, `inject_knowledge_properties.py`, `apply_knowledge_batch.py`, `deduplicate_properties.py`.
- The TMDB API key is read from GNU `pass` (e.g. `pass tmdb/api-key`).
- This is NixOS, so install deps via nix-shell rather than pip:
  ```
  nix-shell -p 'python3.withPackages (ps: with ps; [ requests rapidfuzz ])' --run 'python3 enrich_metadata.py ...'
  ```

## Repo hygiene

- Editor backup files (`*~`, `#file#`) and the `.venv/` directory live in the working tree. Ignore them — do not read or edit them as if they were source.
- `target/resources` is on the classpath; built assets land there during dev/build.
