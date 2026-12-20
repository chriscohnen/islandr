# Security Policy

## Supported versions

Security fixes go into the **latest release** only. Islandr ships a new minor
version every few weeks and upgrades are in place, so there are no long-lived
maintenance branches. If you run an older version, upgrade first; a report
against it is still welcome and will be checked against the latest release.

Release candidates (`-rc.N`) are pre-releases and are not covered separately.

## Reporting a vulnerability

Please report security issues **privately**, not in a public issue:

- through GitHub: [report a vulnerability](https://github.com/chriscohnen/islandr/security/advisories/new), or
- by mail to chris@chriscohnen.de

Helpful in a report:

- the Islandr version and how it is deployed (native binary, behind a reverse proxy or not)
- what you did, what you expected, what happened
- whether the issue needs a signed-in user, an administrator, or no account at all

Do not include real keys, tokens or personal data. If you need to send
something sensitive, say so in a first mail and we agree on a way.

## What to expect

Islandr is maintained by one person. Reports are read personally; there is no
service-level agreement. You will get an answer, and a confirmed issue is fixed
in a release of its own and named in the changelog once the fix is out.

## Scope

In scope: the Islandr application and its release binaries, including how it
drives WireGuard and nftables, authentication and sessions, access control
(roles, grants, firewall rules), backup and restore, and the update check.

Out of scope: weaknesses of WireGuard, nftables, the operating system or a
reverse proxy in front of Islandr, and issues that need an attacker who already
controls the host or holds an administrator account.

## Disclosure

Please give a fix time to reach users before you publish details. Credit goes
to whoever reports it, if you want it.
