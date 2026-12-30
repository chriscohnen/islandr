# ADR-0038 — The bucket backup carries stored secrets readable, inside the encrypted file

- **Status:** Accepted
- **Date:** 2026-12-30
- **Deciders:** Christian Cohnen
- **Supersedes / amended by:** —

## Context

Islandr encrypts some values before it stores them, with a key from the server's environment, `ISLANDR_ENCRYPTION_KEY`: device keys kept in the retention mode "encrypted" ([ADR-0007](0007-private-key-retention.md)), the private key of the certificate for Microsoft Entra ID, the Google service account. A backup to a bucket copied them as the database holds them, and then encrypted the file as a whole with the backup key.

So these values were locked twice, and the second lock had a key nobody had been told to keep. The installer makes a new `ISLANDR_ENCRYPTION_KEY` for every server. After a restore on a replacement server, devices connected again and everything looked complete. Only later did it show that stored device configurations and the Entra certificate could not be read, as an error 500. By then the old server, and the key with it, was gone.

## Decision

**The bucket backup holds these values readable. The file around them is encrypted with the backup key, and the hub that restores it encrypts them again with its own key.**

- This applies to the bucket backup only. The configuration export from the settings is a plain JSON file and keeps such values encrypted, as before.
- `ISLANDR_ENCRYPTION_KEY` itself is never part of a backup.
- The backup has format version 4. An older Islandr refuses it and changes nothing.
- A hub without an encryption key stores the restored Entra and Google secrets as they are, as it does with new ones. It does not store device keys: the setting "encrypted" promises that none lies readable in the database.
- Backups from before 1.9.0 can still be restored. Values from a hub with another key are kept as they are, so that starting Islandr with the old key is enough to read them again.
- After a restore or an import, Islandr says at once which values it cannot use, and how many. Where one is needed later, the answer names the encryption key as the cause (409) instead of failing with 500. A device whose key cannot be read keeps working and can still be edited.

## Alternatives considered (Pugh Matrix)

Baseline: **copy the values as the database holds them**, and document that the old encryption key is needed (as before).

| Criterion | As the database holds them (baseline) | Readable inside the encrypted file (decision) | As before, with a reminder on the backup page | Put the encryption key into the backup |
|---|---|---|---|---|
| A restore on a new server brings everything back | 0 | +1 | 0 | +1 |
| One thing fewer to keep and to find in an emergency | 0 | +1 | 0 | +1 |
| Works for someone who learns about it only after the loss | 0 | +1 | 0 | +1 |
| The backup key opens as little as possible | 0 | -1 | 0 | -1 |
| The encryption key stays on its server | 0 | 0 | 0 | -1 |
| Little to build and to test | 0 | -1 | 0 | -1 |
| **Total** | **0** | **+1** | **0** | **0** |

Reading: a reminder helps only those who act on it before the server is lost. Carrying the encryption key along would restore the same values, but that key also opens every raw copy of the old database, and with it secrets a backup leaves out on purpose, such as the TLS key.

## Consequences

**Positive**

- A replacement server needs the hub's WireGuard key and the backup key. The encryption key can be a new one.
- Unreadable values are reported when they can still be fixed, not when somebody needs them.

**Negative**

- Going back to an Islandr before 1.9.0 needs a backup made by that version.
- Until the last backup from before 1.9.0 has expired, the old encryption key is still worth keeping. The same holds for raw copies of the database, such as those of `backup.sh`.

**Risks created**

- **R-207** — Whoever has a backup file and the backup key can now read stored device keys, the Entra certificate's key and the Google service account without the encryption key.

## References

- `ConfigTables`, `ConfigService`, `BackupService`, `UnreadableSecretException`; BR-055
- `scripts/hub-check/restore_check.py` plays a lost server through, with a new encryption key
- [ADR-0007](0007-private-key-retention.md)
- [arc42 chapter 11](../arc42/11-risks-and-technical-debt.md) — R-207
