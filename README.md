# TOOLBOX AI

*Describe what you need. TOOLBOX AI builds it.*

A native Android app (Kotlin, Jetpack Compose, Material 3) that combines an AI assistant, a mini-app generator,
a standalone APK builder, a file manager, document viewers and editors, conversion and media tools, developer
utilities, calculators and a workflow engine. Generated tools are not code: they are declarative definitions that run
on a sandboxed runtime and can only call operations that are implemented, reviewed and tested inside the app.

**Read [docs/STATUS.md](docs/STATUS.md) first.** It says, section by section, what is implemented, what is partial
and what is not done yet, and what has and hasn't been verified.

## Repository layout

```
app/                         Android app (single module, Clean-ish layering, MVVM, Hilt)
  engine/                    Operation interface, registry, safe expression evaluator, file I/O, ops/*
  engine/ops/                Dev, Calc, Image, PDF (PdfBox-Android), Doc, Media (Media3), Archive operations
  miniapp/                   Declarative schema, validator, runtime (bindings, permissions, limits, retries,
                             confirmation gates, timeouts), built-in tools and workflow templates
  docs/                      Internal document model, DOCX/XLSX/PPTX/ODF readers, DOCX/XLSX/PDF writers,
                             spreadsheet formula engine, honest per-format support matrix
  ai/                        Provider abstraction (gateway or direct key) and the orchestrator
                             (spec → generate → validate → repair → self-test)
  builder/                   Android project generator, fixed templates, generated-code inspector,
                             build-service client, on-device APK signing/verification (apksig)
  data/                      Room DB, DataStore settings, Keystore-encrypted secrets, tool repo, WorkManager jobs
  ui/                        Assistant, My Tools, Files, App Builder, Discover, Activity, Settings, Search,
                             viewer, word processor, spreadsheet, presentation and PDF editors
backend/                     Node/TypeScript gateway: AI proxy (keys server-side), auth, rate limits, audit log,
                             sandboxed Docker build workers with dependency allowlist and APK checksums
```

## Building the app

Requirements: a current Android Studio release that supports AGP 8.10, JDK 17, Android SDK Platform 36.

```bash
./gradlew --version                       # wrapper JAR is included
./gradlew assembleDebug
./gradlew testDebugUnitTest              # JVM unit tests (engine, validator, bindings, formulas, safety)
./gradlew connectedDebugAndroidTest      # Compose UI tests on a device/emulator
```

Targets API 36 (Android 16), which Google Play requires for new apps and updates. minSdk 26.

## Connecting AI

Settings → AI:

- **TOOLBOX AI gateway (recommended for production):** deploy `backend/`, enter its HTTPS URL and a token.
  Provider keys stay on the server; nothing secret ships in the APK.
- **Anthropic API key (developer mode):** stored encrypted with the Android Keystore on the device only.

Everything except the assistant and App Builder works offline without AI.

## Backend

```bash
cd backend && npm install && npm run build && npm test
TOOLBOX_TOKEN_HASHES=$(printf '%s' "my-secret-token" | sha256sum | cut -d' ' -f1) \
ANTHROPIC_API_KEY=... BUILD_ROOT=/var/toolbox/builds node dist/server.js
```

The build worker image (`backend/builder/`) is built once with network access to warm an offline Gradle cache
for the allowlisted template dependencies, then every build runs with `--network=none`, a read-only root
filesystem, dropped capabilities, CPU/memory/PID limits and a timeout. Place the official Android command-line tools
and Gradle 8.14.3 distribution zips in `backend/builder/vendor/` (verify their published checksums), and the generated
template project in `backend/builder/warmup-project/` (export any project from the App Builder).
