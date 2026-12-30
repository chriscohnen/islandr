# Google Workspace: directory import and account status

Signing in with Google needs only a client ID and a secret. Two more things need to read your
Google Workspace directory:

- **Importing people** from the directory (Users → **Import from Google Workspace**).
- **The account status**: a person suspended or archived in Google is switched off in Islandr too,
  with their devices.

Both use the same service account, and both only read.

## Give Islandr read access to the directory

You need a super admin for step 3.

1. **Create a service account.** In the [Google Cloud console](https://console.cloud.google.com),
   pick a project, enable the **Admin SDK API** for it, then open **IAM & Admin → Service
   Accounts → Create service account**. It needs no role in the project. Under **Show advanced
   settings**, copy its **Client ID**.
2. **Create a key.** On the service account, open **Keys → Add key → Create new key → JSON**. The
   file downloads once. Whoever has it can read your directory, so delete it when you are done.
3. **Allow it to read the directory.** In the [Google Admin console](https://admin.google.com),
   open **Security → Access and data control → API controls → Manage Domain Wide Delegation →
   Add new**. Enter the client ID and exactly this scope, then **Authorize**:

   ```
   https://www.googleapis.com/auth/admin.directory.user.readonly
   ```

   Google says this can take up to 24 hours but is usually quicker.
4. **Tell Islandr.** On the Identity page, under **Google Workspace Directory Import**, paste the
   whole content of the JSON file, enter the address of a Workspace admin and save. Google answers
   with what this admin may see. If you change the address later, leave the JSON field empty: the
   stored service account is kept. **Remove configuration** deletes both.

To check it, open Users → **Import from Google Workspace**. If your directory appears, everything
is in place; you do not have to import anyone.

The key is stored encrypted when an `ISLANDR_ENCRYPTION_KEY` is set; without one it is stored as it
is.

## Switching people off when Google suspends them

A person suspended in Google can no longer sign in to the portal, but the devices they already have
keep tunnelling until someone disables them in Islandr as well. To close that gap, tick **Take the
account status from Google Workspace** on the Identity page. The switch is there while Google is the
active provider, and the comparison runs only then.

Islandr then reads the directory every 5 minutes (5 to 60 are possible). A suspended or archived
account is disabled here with its devices, the same way a manual disable works; the audit log shows
it as `user.disable` with `via: google-sync`, and the `user.disabled` webhook fires.

Who is compared, by e-mail address:

- everyone who has signed in with Google
- people who have not signed in yet, for example after an import, unless they have a password in
  Islandr

What it will not do:

- **Act on doubt.** If Google refuses, cannot be reached or sends an empty directory, the run ends
  without touching anyone.
- **Apply a mass block.** If five or more accounts, and more than half of those checked, come back
  blocked at once, Islandr records that and changes nothing.
- **Switch people back on.** Someone active again in Google stays off in Islandr until you enable
  them, and the enable dialog lets you pick which devices return.
- **Guess at a missing account.** An account that is not in the directory may have been deleted, or
  have a new address, or belong to another domain: only the domain of the admin address is read.
  That person stays on, and the page counts them as not checked. So to end someone's access,
  suspend the account before you delete it, or disable the person in Islandr.

## When Google refuses

The page shows Google's own words.

| Message | Cause |
|---|---|
| `Client is unauthorized to retrieve access tokens using this method, or client not authorized for any of the scopes requested` | Step 3 is missing, not active yet, or has another client ID or scope. |
| `Not Authorized to access this resource/api` | The admin address belongs to an account that may not read the users. |
| `Admin SDK API has not been used in project … before or it is disabled` | The API is not enabled in the project of the service account. |
