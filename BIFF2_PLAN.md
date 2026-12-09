# Plan: migrate to Biff 2 (keeping XTDB)

Status: agreed with Oliver on 2026-12-09, nothing built yet.
Delete this file once the migration is live and `CLAUDE.md` is updated.

## Decision and background

- The app runs on a pre-release Biff git SHA (`cbc0be3`, 2025-11-22, namespaces
  `com.biffweb` + `com.biffweb.experimental`) and a dated XTDB 2.x **snapshot**.
  The snapshot dependency caused the one real outage (see `CLAUDE.md`,
  "XTDB snapshot pin").
- Biff 2.0.0 was released 2026-09-10 (now 2.0.7): a set of separate libraries on
  Clojars (`com.biffweb/core`, `config`, `ring`, `authenticate`, `background`,
  `xtdb`, `sqlite`, …). SQLite is its default database; `biff.xtdb` is the
  supported alternative.
- **Decided:** full migration to the Biff 2 libraries, **keeping XTDB** through
  `com.biffweb/xtdb`. Do not switch to SQLite and do not re-open that question.
- The booking site (`fewo-booking` branch, `FEWO_PLAN.md`) is paused until this
  is live. It gets rebased onto the migrated `main` afterwards.

Reference material (read before starting):

- Biff repo, branch `master`: `README.md`, `docs/migrating-from-biff1.md`,
  `docs/db-adapters.md`, and the `README.md` + `docs/` of `libs/core`,
  `libs/config`, `libs/ring`, `libs/authenticate`, `libs/background`,
  `libs/xtdb`, `libs/tasks`.
- Starter project: `https://github.com/jacobobryant/biff-starter` (SQLite, but
  shows the wiring: `src/com/example.clj`, `app/auth.clj`, `resources/config.edn`).

## Scope and limits

- Work on a new branch **`biff2` off `main`** (not off `fewo-booking`).
- Build and test locally only. **Do not deploy, do not touch the server repo
  (`netcup-vps-2`) or the prod `config.env`.** Rollout happens together with
  Oliver; section "Rollout" lists what is needed there.
- Behaviour of the live sites must not change, except where "Decisions" below
  says so.
- Not adopted: `biff.fx`, `biff.graph`, `biff.datastar`, `biff.admin`. Our
  handlers stay plain Ring functions, pages stay Rum + htmx.
- No `com.biffweb.*` v1 namespace and no `com.biffweb/biff` git dependency may
  remain at the end.

## Decisions (defaults Oliver has not objected to; check with him if in doubt)

1. **Starter leftovers are deleted**, not ported: `app.clj` (demo chat with
   WebSocket, `foo`/`bar` fields, the `/about/` static page), `worker.clj`
   (usage print, new-user alert, echo queue), the `msg` schema, the sign-up and
   link pages in `home.clj`, and the commented-out `test/euporious_test.clj`.
2. **Sign-in is code-only.** Biff 2 has no sign-in links. Remove the link mail
   templates (`signin-link`, `signin-link-email`) and `:biff.auth/invalid-link-path`.
3. **Secrets site (admin-only sign-in):** keep a German sign-in page in the
   shared `ui/base` frame (the reduced `home.clj`), with reCAPTCHA through
   `biff.auth/recaptcha-config`. After sign-in go to `/` (there is no `/app`
   any more).
4. **No data is carried over.** The new database starts empty; users are
   created again at their next sign-in and the family access log starts fresh.
   Everyone signs in once more. To make sure of that, **`COOKIE_SECRET` is
   rotated at rollout**: old session cookies must never stay valid against an
   empty user table, because `family.clj` only checks `(some? (:uid session))`.
5. **XTDB version: 2.1.0**, the version `biff.xtdb` 2.0.7 is built and tested
   against. Moving to 2.2.x is a separate, later step.
6. **CSRF stays token-based** (`ring.middleware.anti-forgery`, as now). Do not
   switch to `biff.ring/wrap-csrf-protection`; all forms already send
   `__anti-forgery-token`.
7. The deps alias stays named **`:dev`** (Biff 2 calls it `:run`), so
   `clj -M:dev dev`, `clj -M:dev uberjar` and the server's redeploy script keep
   working unchanged.

## Verified facts (2026-12-09)

- `core`, `config`, `ring`, `authenticate`, `background`, `xtdb` at 2.0.7
  resolve together. Jetty core comes out at a single 12.1.8 line, **but**
  `xtdb-core` 2.1.0 still pulls `info.sunng/ring-jetty9-adapter` 0.38.0 with
  `jetty-websocket-*` 12.1.1 and `jetty-alpn-server` 10.0.15. Keep the
  exclusion (section 1).
- `biff.config` still supports `BIFF_PROFILE`, `#profile`, `#biff/env`,
  `#biff/secret`, reads `config.env` from the working directory, and still
  puts a backwards-compatible `:biff/secret` function into the system map.
  Secrets are now `secret-delay` values: use `(force v)`.
- `biff.authenticate`: routes are `POST /_biff/auth/send-code`,
  `/_biff/auth/verify-code`, `/_biff/auth/signout` (were `/auth/...`).
  Config can be passed to `biff.auth/routes` per call, which is what our
  per-site auth needs. It has `:biff.auth/code-expiry-minutes` (default 10),
  `:biff.auth/skip-captcha`, `:biff.auth/email-valid?`,
  `:biff.auth/max-failed-attempts` (default 5), `:biff.auth/signin-page`,
  `:biff.auth/include-signin-page`, `:biff.auth/skip-csrf-protection`. Codes
  are stored through `:biff.core/kv-get`/`kv-set`, which `biff.xtdb/module`
  provides. `create-user` is called synchronously and returns the user id.
  Redirect parameters are `sent-to=<email>` and `error=invalid-email|captcha|
  send-failed|invalid-code`.
- `biff.xtdb`: `q` (HoneySQL), `submit-tx`, `execute-tx`; local storage under
  `storage/xtdb2/` relative to the working directory; calls `:biff.core/on-tx`.
  Needs Java < 25 and the JVM flag `--enable-native-access=ALL-UNNAMED` in
  addition to the two flags we already pass.
- `biff.tasks` `uberjar` writes `target/jar/app.jar` (same path as now) and
  wipes `target/resources` first. The `css` task uses a `tailwindcss` binary
  from `PATH` only if its version equals `:biff.tasks/tailwind-version`;
  otherwise it downloads a standalone binary, **which does not run on NixOS**.

## Steps

Each step ends with the app starting in dev and the tests passing. Commit per
step. Steps 1 to 3 are the risky ones; do them first and stop to report if any
of their checks fail.

### 0. Smoke test before touching the app

In a scratch directory outside the repo: a `deps.edn` with the six libraries
(with the exclusion from step 1), start `biff.xtdb/module` with
`:biff.xtdb/storage :local`, write and read one doc, start Jetty through
`biff.ring`, serve one request. Check:

- no `NoSuchFieldError`/`NoClassDefFoundError` in the log during or after the
  request (the old Jetty conflict only showed at request completion);
- startup time and resident memory of the JVM (`ps -o rss`) with the node
  running. Report the numbers; vps-2 is a small aarch64 box.

### 1. Dependencies (`deps.edn`)

- Remove `com.biffweb/biff` (git), the three `com.xtdb/*` snapshot entries and
  the `sonatype-snapshots` repo. Keep the explanatory comments only where they
  still apply.
- Add at `2.0.7`: `com.biffweb/core`, `config`, `ring`, `authenticate`,
  `background`, `xtdb`. Do not use `com.biffweb/defaults` (it drags in SQLite,
  Datastar, admin).
- Add `com.xtdb/xtdb-core {:mvn/version "2.1.0" :exclusions [info.sunng/ring-jetty9-adapter]}`
  as a top-level dependency so the exclusion applies.
- Add as direct dependencies whatever the old Biff brought in transitively and
  our code uses: at least `rum`, `tick`, `ring/ring-anti-forgery`, `nrepl`,
  `cider-nrepl`, `refactor-nrepl`, `org.clojure/tools.namespace`,
  `org.clojure/tools.logging`. Compile every namespace to find the rest.
- `:dev` alias: `com.biffweb/tasks {:mvn/version "2.0.7"}`, main-opts
  `["-m" "tasks"]` (our own `dev/tasks.clj`, step 6). Add
  `--enable-native-access=ALL-UNNAMED` to the jvm-opts of `:dev` and `:prod`.
- Check: `clj -A:dev -Stree | grep -i jetty` shows one 12.1.x line and no
  `ring-jetty9-adapter`.

### 2. System start (`src/euporious.clj`), config (`resources/config.edn`)

- Replace the `components` reduce with `biff.core/start` / `biff.core/stop`:
  `modules` vector plus `start-order`
  `[:biff.config/module :biff.xtdb/module :biff.background/module :biff.ring/module]`.
- Our Ring handler is built by `euporious.sites`, not from module routes. Pass
  it as `:biff.ring/handler #'handler` in the `initial-system` argument of
  `biff.core/start` (initial-system overrides what `biff.ring/module` computes).
  Feature modules keep their own keys (`:routes`, `:api-routes`) for
  `sites.clj`; do **not** rename them to `:biff.ring/routes`, or `biff.ring`
  would serve every route on every host.
- `biff.ring/module` merges the system map into each request; verify
  `:biff.xtdb/node`, config keys and `:biff/secret` arrive in handlers.
- Rename config keys: `:biff/host`/`:biff/port` → `:biff.ring/host`/`port`;
  `:biff.middleware/cookie-secret`, `secure`, `session-max-age` →
  `:biff.ring/cookie-secret`, `:biff.ring/secure`, `:biff.ring/session-max-age`;
  `:biff.xtdb2/*` → `:biff.xtdb/storage` (`:local`); `:biff.nrepl/*` →
  `:biff.tasks/nrepl-port`; `:biff.system-properties/*` →
  `:biff.config/system-properties`. Drop `:biff.beholder/*`, `:biff.refresh/*`,
  `:biff.add-libs/*`, `:biff/eval-paths`, `:biff/jwt-secret`, the vestigial
  `:biff.tasks/*` deploy keys and the `XTDB_STORAGE_*` keys.
  Add `:biff.tasks/main-ns euporious`, `:biff.tasks/css-input-path`,
  `:biff.tasks/css-output-path`, `:biff.tasks/tailwind-version`,
  `:biff.tasks/skip-project-files true`.
- Keep the env var **names** in `config.env` unchanged wherever possible, so
  the prod `config.env` needs no edit. List every name that does change for
  the rollout section.
- `-main`: keep the UTC default time zone, start nREPL on
  `:biff.tasks/nrepl-port`, add a shutdown hook calling `stop`.
- `refresh`: `biff.core/stop`, then `tn-repl/refresh :after`.
- Schema: the Malli registry assembled from `:schema` keys goes away. Register
  our document schemas with `biff.core/register` (or
  `biff.xtdb/columns->schema`), so `biff.xtdb/submit-tx` validates writes.
  Tables left: `user`, `family-access`.

### 3. Sign-in (`sites.clj`, `auth.clj`, `email.clj`, `family.clj`, `home.clj`)

- `sites/auth-module` builds per-site routes with `biff.auth/routes`, passing:
  `:biff.auth/email-valid?` (default check **and** allowlist, as now),
  `:biff.auth/code-expiry-minutes` (site's `:code-minutes`, default 10),
  `:biff.auth/skip-captcha` (true when the site has `:recaptcha? false`;
  otherwise merge `biff.auth/recaptcha-config`),
  `:biff.auth/app-path`, `:biff.auth/signin-page`,
  `:biff.auth/include-signin-page false` (all sites render their own),
  `:biff.auth/skip-csrf-protection true` (our site middleware already applies
  anti-forgery; confirm it wraps these routes), `:biff.auth/send-email`,
  `:biff.auth/get-user-id`, `:biff.auth/create-user`.
- `get-user-id` / `create-user`: plain functions on `biff.xtdb`. `create-user`
  must be safe against a double submit (use `:biff/upsert` on `:user/email`,
  see `libs/xtdb/docs/transaction-ops.md`) and return the id.
- Delete from `auth.clj`: `verify-code-handler`, `replace-verify-code`,
  `wrap-no-recaptcha`. All three only worked around Biff 1 limits that are
  gone. Delete the file if nothing is left.
- `email/send-email`: new signature `(fn [ctx {:keys [to subject html text code]}])
  -> boolean`. Build subject/html/text from `:code` with the site's own
  template (`:email-templates {:signin-code f}`); Biff's default text is
  English and hard-codes "10 minutes". Keep: SMTP via Angus only, failures are
  caught, logged and return false. Replace the old "real mail only when
  reCAPTCHA is configured" heuristic by: send over SMTP when host, user and
  pass are set, otherwise print to the console. Resolve the SMTP password with
  `force`.
- Sign-in pages (`family.clj`, `home.clj`): post to `/_biff/auth/send-code`
  and `/_biff/auth/verify-code`, sign-out to `/_biff/auth/signout`. Adapt to
  the new redirects: after `send-code` Biff redirects to the signin page with
  `sent-to=<email>` (there is no separate `/verify-code` page redirect), and
  errors come as `error=…` on the same page. Keep all German texts, including
  an explicit message for `send-failed` and `invalid-code`. The old hidden
  `on-error` fields are no longer used.
- Check the settings that changed silently: max failed attempts is now 5 (was
  3); set `:biff.auth/max-failed-attempts 3` to keep today's behaviour.
- Read `impl/backend.clj` once: the handlers are `biff.fx` pipelines and read
  parameters from `:biff.stuff/params`. Confirm they work behind our
  middleware stack without `biff.fx` being set up by us (the routes returned
  by `biff.auth/routes` should be self-contained). If they need the system's
  `:biff.fx/handlers`, add what is missing and note it in `CLAUDE.md`.

### 4. Middleware and helpers (`middleware.clj`, `ui.clj`, feature files)

- `biff/wrap-session`, `wrap-resource`, `wrap-internal-error`, `wrap-ssl`,
  `wrap-log-requests` → the same-named functions in `com.biffweb.ring`. They
  read their options from the request (`:biff.ring/secure`,
  `:biff.ring/cookie-secret`, `:biff.ring/on-error`, …): `sites.clj` must set
  `:biff.ring/on-error` per site where it now passes `:on-error`.
- No Biff 2 equivalent; write small local versions in a `euporious.lib`
  namespace (look at the Biff 1 source for each, they are a few lines):
  `wrap-render-rum`, `wrap-https-scheme` (trust `X-Forwarded-Proto` from
  nginx), `reitit-handler`, `form`, `render`, `base-html`, `normalize-email`,
  `safe-merge`, `pprint`. Drop `wrap-anti-forgery-websockets` (only the demo
  chat used WebSockets) and the reCAPTCHA helpers that the deleted sign-up
  pages used.
- Keep the multipart `byte-array-store` setup, the 20 MiB cap and
  `wrap-site-session` exactly as they are.
- `family.clj` and the rest: `biffx/q` → `biff.xtdb/q` (takes `ctx`, not the
  node; `:from` takes a vector), `biffx/submit-tx` → `biff.xtdb/submit-tx`,
  `(secret :k)` → `(force (:k ctx))` or keep using the compat `:biff/secret`.
- `secrets.clj`: the purge task moves from `:tasks` to
  `:biff.background/tasks` (same `{:schedule … :task …}` shape; check the
  schema). `sites/all-modules` must pass that key through.

### 5. Removals

Delete what "Decisions" 1 and 2 list, plus `server-setup.sh`, the `Dockerfile`
and `.dockerignore` if they only served the old Biff deploy (check they are not
referenced anywhere), `:euporious/chat-clients`, `static-pages`,
`generate-assets!` and `on-save`. Remove `app/module` from the secrets site and
every link to `/app`.

### 6. Dev tooling (`dev/tasks.clj`, `dev/repl.clj`, `flake.nix`)

- `dev/tasks.clj`: merge `com.biffweb.tasks/app-tasks` with our custom tasks
  and add `-main` calling `biff.run/main` (see `libs/tasks/README.md`,
  "Custom tasks").
- Tailwind on NixOS: set `:biff.tasks/tailwind-version` to exactly the version
  `tailwindcss --version` prints inside `nix develop`, so the task uses the
  nixpkgs binary. Add a comment in `config.edn` and `CLAUDE.md`: a `flake.lock`
  update that changes Tailwind must change this value too, otherwise the task
  tries to download a binary and the build fails. DaisyUI still comes from
  `node_modules` (`@plugin "daisyui"`).
- Pin the JDK: add `pkgs.jdk21` (and `pkgs.clojure` built against it) to the
  devShell so local runs and the server build do not depend on the system JDK
  (XTDB 2.1 needs Java < 25). Keep the tomato prompt.
- `clj -M:dev test` now runs Kaocha: add `tests.edn` (`#kaocha/v1 {}`), check
  it finds the tests, and replace the long test command in `CLAUDE.md`.
- `dev/repl.clj`: rewrite for the new API (`@main/system` is the context).
- Hot reload: the Biff 2 `dev` task evaluates changed files itself; confirm a
  saved change in a handler is live without restart, and that
  `(euporious/refresh)` still works for startup-time changes.

### 7. Data (Decision 4)

Nothing to export or import. Make sure a session whose `:uid` has no user
document is treated as signed out on the family site (today `user-email`
returns nil but the video routes only check `:uid`); add a test for it. This
is the safety net in case a `COOKIE_SECRET` rotation is ever forgotten.

### 8. Tests

- Port `test/euporious/family_test.clj` and `sites_test.clj` (they reference
  `com.biffweb.experimental.auth` and `:biff.middleware/cookie-secret`).
- Add tests, using an in-memory node (`:biff.xtdb/storage :memory`,
  `:biff.xtdb/log :memory`):
  - full sign-in on the family site: allowlisted address gets a code, wrong
    code fails, right code sets `:uid` and the site tag; a non-allowlisted
    address gets `invalid-email` and no mail;
  - a brand-new user is signed in on the first attempt (the bug `auth.clj`
    worked around);
  - an expired code is rejected;
  - a session from one site is not accepted on another;
  - unknown host → 404; `/protokoll` stays admin-only.
- Manual check in dev on every dev host (`tv.localhost`, `ots.localhost`,
  `family.localhost`, `decap.localhost`): pages render, CSS loads, OTS text and
  file secret round trip (including a file near 20 MiB), family sign-in with
  the code from the console, video playback with range requests, sign-out.
- `clj -M:dev uberjar`, then run the jar with `BIFF_PROFILE=prod` and a local
  `config.env` on port 5000 and repeat one request per site. Watch the log for
  errors **after** responses complete.

### 9. Documentation

Update `CLAUDE.md` (commands, architecture, the XTDB section: the snapshot
story becomes history, the exclusion and the Java < 25 limit stay), and
`MULTI_DOMAIN_SETUP.md`. Update the Biff-specific parts of `FEWO_PLAN.md` on
the `fewo-booking` branch only after this is merged.

## Rollout (with Oliver, not part of the build)

Prepare these as a checklist in the final report; do not execute them.

Server repo (`netcup-vps-2/euporious_public.nix`, commit and push, then
`nix run .#deploy`):

- nginx: the family vhost rate-limits `location /auth/`. Add the same
  `limit_req` for `/_biff/auth/` (keep `/auth/` until the new app is live).
- systemd `ExecStart`: add `--enable-native-access=ALL-UNNAMED`; replace
  `pkgs.jre_headless` by an explicit Java 21 runtime.
- The redeploy script builds with `nix develop --command clj -M:dev uberjar`:
  unchanged, but confirm `nix develop` now provides Java 21.

On the box:

- Find out where prod XTDB data lives today (`PROD_XTDB_STORAGE` in the prod
  `config.env`: local directory or S3) and whether it is backed up. The new
  node uses `storage/xtdb2/` under `/home/phylax/projects/euporious_public`.
  **The old storage must be moved aside before the first start**; XTDB 2.1.0
  must not open files written by the 2.2 pre-release snapshot.
- Order: stop service → move old storage aside (keep it) → set a new
  `COOKIE_SECRET` in the prod `config.env` → deploy → start → sign in on each
  site.
- `config.env`: also apply the renamed variables listed in step 2, if any.
- Tell the family that everyone has to sign in once more.
- Keep `app.jar.prev` and the old storage until the new version has run for a
  few days; rollback is the previous tag plus moving the storage back.
- In-memory OTS secrets are lost at the restart, as on every deploy.

## Report at the end

- What was done per step, what deviates from this plan and why.
- The numbers from step 0 (startup time, memory).
- The rollout checklist with the concrete diff for the server repo and the
  list of changed env var names.
- Anything in `biff.xtdb` or `biff.authenticate` that behaved differently from
  its documentation.
