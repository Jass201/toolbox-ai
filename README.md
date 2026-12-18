# Ferry

Send files, photos, documents, apps and text between your Android phone and your Windows PC —
at home or anywhere, end-to-end encrypted.

| Part | What it does |
|---|---|
| **Android app** (`android/`) | Send photos, files, installed apps and text; "Share → Send to PC" from any app; received files land in *Downloads/Ferry*; received text is copied to the clipboard |
| **Windows app** (`desktop/`) | Tray app with drag-and-drop, Explorer *Send to → Ferry*, clipboard sending, notifications; received files land in *Downloads\Ferry* |
| **Relay** (`server/`) | Tiny server that forwards encrypted transfers between your devices and deletes them after delivery or 24 h |

Files are encrypted on the sending device with a key that only your devices know (it's in the pairing QR code).
The relay stores scrambled data it can't read. Details: [docs/PROTOCOL.md](docs/PROTOCOL.md).

## Download

The latest builds are on the [Releases page](../../releases/tag/latest): `Ferry.apk` for the phone and
`Ferry-Setup-….exe` for Windows. Both apps check that page and offer updates.

Windows will show a SmartScreen warning because the installer isn't code-signed: click **More info → Run anyway**.

## 1. Run the relay

Android only talks to the relay over **HTTPS**, so it needs a domain name. Any small Linux VPS with Docker works.

```bash
# on your server
mkdir ferry && cd ferry
curl -O https://raw.githubusercontent.com/Jass201/toolbox-ai/main/server/docker-compose.yml
cat > .env <<EOF
FERRY_DOMAIN=ferry.yourdomain.com
FERRY_ACCESS_KEY=$(openssl rand -base64 24)
EOF
cat .env            # note the access key — you'll type it once in the Windows app
docker compose up -d
```

Point the domain's DNS A record at the server first; Caddy then fetches a free HTTPS certificate automatically.
The relay image is published to GitHub Container Registry by the build. If `docker compose` can't pull it,
make the `ferry-relay` package public under your GitHub profile → Packages, or run `docker login ghcr.io`.

Settings (environment variables): `FERRY_MAX_FILE_MB` (default 4096), `FERRY_GROUP_QUOTA_MB` (10240),
`FERRY_TTL_HOURS` (24).

## 2. Pair

1. On the PC, open Ferry, enter `https://ferry.yourdomain.com` and the access key, click **Pair a phone**.
2. On the phone, open Ferry → **Scan to pair** and scan the QR code.

To add another phone, click **+ Pair another phone** on the PC.

## Building

GitHub Actions builds everything on every push to `main` (`.github/workflows/build.yml`): relay tests and Docker
image, Windows app tests (including an end-to-end transfer through a real relay) and installer, Android unit
tests (including a cross-platform encryption test vector) and APK.

Local: `cd server && npm test` · `cd desktop && npm test && npm run dist` (on Windows) · `cd android && ./gradlew assembleRelease`.

The APK is signed with the permanent key from the repository secrets `SIGNING_KEYSTORE_BASE64`,
`SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`, so new builds install over old ones.
