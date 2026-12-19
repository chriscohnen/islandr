# ADR-0035 — SQLite is the only supported database

**Status:** Accepted
**Date:** 2026-12-19
**Deciders:** Christian Cohnen
**Supersedes:** [ADR-0004](0004-sqlite-dev-postgres-prod.md)
**Relates to:** [ADR-0001](0001-quarkus-backend.md) (one binary), [ADR-0033](0033-what-1-0-promises.md) (what 1.0 promises)

## Context

ADR-0004 promised two backends from one code path: SQLite for development and small installations, PostgreSQL for team deployments. It also promised CI on both. The code never kept that promise, and the 1.x line is where it has to be honest.

What is true today:

- CI runs SQLite only. No job starts a PostgreSQL server.
- Several parts are SQLite-specific by construction: `ConfigTables` reads `sqlite_master` and `PRAGMA`s, the migrations V65 and V80 rebuild tables the SQLite way, the configuration export and the S3 backup restore into a SQLite file, and the tests clean up around SQLite's shared-cache locking.
- Every installation, the company hub included, runs on SQLite. Nobody has asked for PostgreSQL.
- `quarkus-jdbc-postgresql` is still in the build and `application.properties` still documents the `QUARKUS_DATASOURCE_*` switch. An operator who follows it gets a start that nobody has tested.

What the workload is: one hub, one process, one WireGuard interface. The data is users, devices, networks, resources, roles, grants, an audit log and activity samples. That is megabytes, not gigabytes. What grows with an installation is the ruleset and the apply time, not the database. Running a second Islandr process against the same database does not work for a different reason: the hub's kernel and key state is local.

The one place SQLite hurts is concurrent writers. We have seen `SQLITE_LOCKED_SHAREDCACHE` in production (a save that stalled behind the firewall apply) and in tests. Those were fixed by serialising the writers and keeping transactions short, not by a different engine.

## Decision

**SQLite is the only supported database.** PostgreSQL is not supported and not tested.

- The documentation, the README and the architecture chapters say so. They no longer name PostgreSQL as an option.
- The reasons to look at this again are named: a high-availability design with more than one Islandr process, or write contention that serialising and short transactions cannot contain. Either would be a new ADR, and it would start with a CI job that runs the suite on the second engine.
- This ADR changes no code. The PostgreSQL driver and the `QUARKUS_DATASOURCE_*` comments stay until a separate commit removes them, so that the removal can be reverted on its own.

## Alternatives considered (Pugh Matrix)

Baseline: **SQLite and PostgreSQL, one code path** (ADR-0004 as written).

| Criterion | SQLite and PostgreSQL (baseline) | SQLite only (decision) | PostgreSQL only |
|---|---|---|---|
| Matches what is built and tested | 0 | +1 | -1 |
| Single-binary, no-agent install ([ADR-0001](0001-quarkus-backend.md)) | 0 | +1 | -1 |
| Backup and restore story (one file, the S3 backup) | 0 | +1 | -1 |
| Honest external claims | 0 | +1 | +1 |
| Fit for a large operator who runs PostgreSQL anyway | 0 | -1 | +1 |
| Room for high availability later | 0 | -1 | +1 |
| Cost of keeping it true (CI job, portable migrations) | 0 | +1 | 0 |
| **Total** | **0** | **+3** | **0** |

Reading: the baseline is not a real option while nothing tests PostgreSQL. Keeping it means either building the CI matrix and the portable layer now, for no known user, or leaving a claim that is false. PostgreSQL only gives up the install story that is Islandr's niche. The two criteria where the decision loses are the two reasons given above to revisit it.

## Consequences

**Positive**

- The documentation matches the product. An ADR is the shop window; it no longer promises what the code cannot do.
- Migrations and queries may use SQLite features without a dialect check. A contributor no longer has to guess which of two engines a change has to run on.
- Backup and restore have one target, which the S3 backup and the configuration export already assume.

**Risks created**

- **R-200** — An operator whose policy allows only PostgreSQL cannot adopt Islandr, and the installation grows past what one SQLite file serves comfortably. Mitigation: the named triggers above, and the limit stated in the documentation; the activity-sample write rate (R-033) is the first figure to watch.

**Closes**

- **R-030** (portable-SQL constraint erodes) and **R-032** (migrations differ between dialects) no longer apply: there is one dialect.

**Changes**

- **R-031** (SQLite single file, no backup strategy) is no longer answered by "use PostgreSQL" but by the S3 backup and the documented `sqlite3 .backup` copy.
- **R-033** (activity-sample write rate) loses its escape hatch; the mitigation is the retention setting and the writer serialisation.
- **R-034** (SQLite is not a Quarkus extension) stays as it was.

## References

- [ADR-0004](0004-sqlite-dev-postgres-prod.md) — superseded
- [docs/install/backup-s3.md](../install/backup-s3.md)
