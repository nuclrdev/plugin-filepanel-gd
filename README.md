# Google Drive for Nuclr Commander

A file panel for Google Drive that is also a share destination (Ctrl+Shift+S).

## What it does

**Share (Ctrl+Shift+S from any panel).** Uploads the selected files to the user's own Drive and
gives a link to each, for anyone with the link or for named people.

**Panel (Alt+F1 / Alt+F2, Google Drive).** Accounts, then My Drive, Shared drives, Shared with me,
Starred and Trash.

| Key | Action |
|---|---|
| Enter, F3 | View. Google Docs, Sheets and Slides open in the browser |
| F4 | Edit a copy on disk; every save goes back to the same Drive file |
| F5 | Copy to the other panel: a folder on disk or another Drive folder |
| F5 in the other panel | Upload into the Drive folder open here |
| F6 | Move to the other panel's folder, or rename when there is none |
| F7 | Make folder |
| F8 | Move to the Drive trash; Shift+Delete, or F8 inside Trash, deletes for good |

The context menu adds Restore from trash, Rename, Open in browser, Copy link, Copy share link and
Stop sharing.

- Google Docs, Sheets and Slides are exported on copy out: Office files, or PDF. Google exports at
  most 10 MB; a document it refuses is named in the summary and the rest of the copy carries on.
- A copy or move inside one account is done by Google; the bytes do not come to the computer.
- Each action follows the capabilities Drive lists with a file, so a role in a shared drive that
  does not allow something says so. A folder is not moved from one drive into another.
- Name clashes are settled once per copy: skip, overwrite or keep both.

Not in this version: editing Google Docs, uploading with conversion to Google formats, moving
files from disk into Drive (copy, then delete), moving between two accounts, sorting keys and
find.

## Sign-in

The user signs in to Google in their own browser (authorization code with PKCE over a loopback
redirect). The refresh token is kept in the operating system's credential store.

| Signed in through | Scope | Sees |
|---|---|---|
| Nuclr's client (`oauth-client.properties`) | `drive.file` | Only the files this client uploaded |
| The user's own Google client | `drive` | The whole Drive |

Nuclr's client is not in this repository. The tracked
`src/main/resources/dev/nuclr/plugin/core/panel/gdrive/oauth-client.properties` is empty, and a
build that finds `local/oauth-client.properties` (same two keys, ignored by git) ships that
file in its place. The release workflow writes it from the repository secrets
`GDRIVE_OAUTH_CLIENT_ID` and `GDRIVE_OAUTH_CLIENT_SECRET`. A build without it still works: the
sign-in dialog then offers only "my own Google client".

## Build

```bash
mvn clean package      # tests + target/filepanel-gdrive-<version>.zip
```

The tests run against a fake Google on localhost (`FakeGoogle`); no account is needed.
