# euporious_public

One Biff 2 process serving several small sites (TV archive, one-time secrets,
family videos, Decap CMS OAuth). See `CLAUDE.md` for commands, architecture and
deployment, and `MULTI_DOMAIN_SETUP.md` for adding a site.

    nix develop
    cp resources/config.template.env config.env   # fill in COOKIE_SECRET
    clj -M:dev dev
