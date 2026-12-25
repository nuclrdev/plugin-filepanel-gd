# Google Drive for Nuclr Commander

A file panel for Google Drive that is also a share destination (Ctrl+Shift+S).

Status: first build. Sign-in, the share destination and read-only browsing are in; copying,
viewing and changing files in the panel are not yet. The plan is in
`commander/docs/gdrive-plugin-plan.md`.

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
