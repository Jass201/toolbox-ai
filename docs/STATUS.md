# TOOLBOX AI — Implementation status

This is an honest account of what this codebase contains. "Implemented" means real code that performs the
function, not a placeholder screen. **Nothing in the Android app has been compiled or run yet:** the
environment it was written in had no Android SDK and no access to Google Maven/Maven Central. Expect a round
of compile fixes (typically imports, deprecated APIs and small signature mismatches) on first build in Android
Studio. The spec's own rule applies: **do not mark any feature as supported until its tests pass on a device.**

What *was* verified:
- All 60+ Kotlin files pass a structural check (balanced brackets, strings, templates) and every internal import
  resolves to a declared symbol.
- The backend typechecks with `tsc --strict` and its unit tests pass (3/3).
- Test fixtures (e.g. the JWT sample) were checked independently.

Legend: ✅ implemented · 🟡 partial (limits stated) · ❌ not implemented

## 1–3 Vision, design, navigation
| Item | Status | Notes |
|---|---|---|
| Material 3, dynamic colour, light/dark, rounded shapes | ✅ | `ui/theme/Theme.kt`, purple seed palette fallback |
| Six sections, bar on phones / rail-drawer on larger screens | ✅ | `NavigationSuiteScaffold` (adaptive) |
| Global search | ✅ | Tools, built-ins, recent files, conversations |
| Settings | ✅ | All groups from §20 |
| Localisation | 🟡 | English strings only; language setting is stored but no translations exist |

## 4 AI assistant
| Item | Status | Notes |
|---|---|---|
| Chat, history, new conversations, delete, retention purge | ✅ | Room |
| File attachments with explicit consent dialog | ✅ | Content extracted on-device; only text / downscaled images are sent |
| Tool creation & modification ("Edit with AI") | ✅ | JSON-envelope protocol, current definition passed for edits |
| Validate → repair (≤2) → self-test → repair → publish | ✅ | `ai/Orchestrator.kt`; tools with failing tests cannot be saved |
| Run an operation from chat | ✅ | Text-only ops; file/permission ops are redirected to the tool UI |
| App-spec handoff to App Builder | ✅ | |
| Voice input / text-to-speech | ✅ | System `RecognizerIntent` / `TextToSpeech` |
| Progress, errors, cancel, suggestions | ✅ | |

## 5–6 Tool generation engine & runtime
| Item | Status | Notes |
|---|---|---|
| Declarative mini-app schema | ✅ | `miniapp/Schema.kt` |
| All listed components | ✅ | text, number, file(s), image(s), dropdown, checkbox, switch, slider, date, buttons, progress, cards, tables, charts, tabs, dialogs, result panels |
| Validator | ✅ | Unknown ops/components/params, undeclared permissions, dangling or forward bindings, size limits |
| Runtime: permissions, input/output validation, file-size & batch limits, timeouts, retries, error boundaries, cancellation | ✅ | No generated code is ever executed |
| Saved configuration, history, update/delete, version history + rollback | ✅ | |
| Mode B standalone Android projects | ✅ | See §App Builder below |

## 7 File manager
✅ SAF folders (persisted grants), browse, open, preview, rename, copy, move, delete (confirmed), share, recursive search,
sort, filter, favourites, recents, batch selection, new folder, details, storage overview, categories.
🟡 Images/Audio/Video categories use MediaStore (scoped READ_MEDIA_* asked on demand). Documents/Archives/Other are found by
scanning the folders you added (bounded). Android 11+ does not allow granting the root of Downloads, so the Downloads
category lists a Downloads *subfolder* you add.

## 8 Viewer
See `docs/FormatSupport.kt` (shown in-app as a banner). Summary:
✅ PDF, TXT, CSV, images (JPG/PNG/WEBP/GIF/SVG), audio & video (Media3; MKV/WEBM depend on device codecs), ZIP listing, all developer text formats, Markdown/HTML preview (JS disabled).
🟡 DOCX/ODT (text, headings, lists, tables, basic inline styles — no images/layout), XLSX/ODS (values & formulas), PPTX/ODP (slide text only), RTF (text only), TAR/GZ (via extract tool).
❌ DOC, XLS, PPT (legacy binary), 7Z. These show an explanation and "Open with another app".

## 9 Editors
| Editor | Status | Notes |
|---|---|---|
| Word processor | 🟡 | Headings, bold/italic/underline, alignment, lists, tables, images, links, page settings, undo/redo, autosave, version history, DOCX + PDF export, overwrite-original with confirmation. **Formatting applies per paragraph**, not per character range. Images export to PDF but appear as placeholders in DOCX. |
| Spreadsheet | ✅/🟡 | Sheets, cells, formulas (arithmetic, SUM/AVERAGE/MIN/MAX/COUNT/IF/…, ranges, cycle detection), bold & number formats, sort, filter, bar chart, CSV/XLSX import & export. Cell styles other than bold aren't written to XLSX. |
| Presentation | 🟡 | Slides, layouts, text, images, shapes, backgrounds, reorder/duplicate/delete, full-screen preview, PDF export. **PPTX export is not implemented.** |
| PDF editor | ✅/🟡 | Reorder, rotate, delete, extract, text notes & highlights (stamped), drawn signatures, AcroForm filling; always saves a copy. Highlights are drawn boxes, not text-selection highlight annotations. Standard fonts only (non-Latin-1 characters are replaced). |
| Text editor | ✅ | All listed formats, JSON/XML formatting, undo/redo, save copy / overwrite with confirmation |

## 10 Conversion engine
✅ DOCX→PDF/TXT, XLSX→CSV, CSV→XLSX, images→PDF, PDF page extraction/split/merge, image format conversion, batch, quality, progress, cancellation, history, layout-change warnings.
🟡 PDF→DOCX (text paragraphs only), PPTX→PDF (text on a clean template), audio conversion (WAV/AAC/Opus out; **no MP3 or FLAC encoding**), video conversion (**MP4 output only**).

## 11–12 Media & image toolkit
✅ Video convert/compress/resize/trim, audio extraction, metadata, thumbnails (Media3 Transformer, a maintained library); audio trim, peak normalisation, WAV; MP3 tag + album-art editing (ID3v2.3).
🟡 Normalisation is peak-based, not LUFS. Tag editing is MP3-only.
✅ Images: resize, compress, crop (ratio/margins), rotate/flip, convert, watermark, EXIF inspection & removal, batch rename (as copies), on-device OCR (ML Kit, Latin script), thumbnails, previews.
No functionality downloads from streaming services or bypasses DRM.

## 13–14 Developer tools & calculators
✅ Everything listed in §13 (QR scanner uses the Google code scanner — no camera permission) and §14. Currency rates are
fetched live from the ECB via frankfurter.app and labelled "LIVE"; everything else is computed on-device.
🟡 Salary calculator uses your own flat rates — it does not contain country tax tables.

## 15 Workflow engine
✅ Multi-step, conditions (`runIf`), input/output mapping, fallbacks, retries, continue-on-error, cancellation, progress,
confirmation gates with preview, saved workflows, templates, manual builder, AI-generated workflows, background runs.

## 16 Cloud/local
✅ All processing listed as local runs on-device; files go to the AI only after explicit consent.

## 17–19 Discover, My Tools, Activity
✅ Categories, search, featured, user-created/imported tools, versions, self-tested badges, install, import/export (imported tools are untrusted and get no permissions until you allow them); My Tools actions and collections; Activity with retry/cancel/open/remove backed by Room + WorkManager.
🟡 Ratings and a shared online marketplace are not implemented (no server-side catalogue exists).

## App Builder (§5 Mode B, §8 phase)
| Step | Status | Notes |
|---|---|---|
| Spec generation & review | ✅ | AI proposes; you edit name/package/permissions/template |
| Source generation | ✅ | Fixed, known-good template (Gradle, manifest, icon, theme, nav, tests, README) + AI-written screens and tests |
| Dependency validation & generated-code inspection | ✅ | On device (`CodeInspector`) and again on the server (`projectCheck.ts`) |
| Isolated cloud build, lint, tests, APK, integrity check | ✅ (code) | `backend/` — **not yet deployed or run end-to-end**; requires Docker host + builder image |
| Signing | ✅ | On-device with apksig and your PKCS#12 key (Keystore-encrypted, never sent anywhere) |
| Verify, view logs, download, install (with warning), request changes, new versions | ✅ | |
| Unsigned-release flow | 🟡 | The server builds debug + unsigned release; Play upload (AAB) is not produced |

## 22 Security
✅ Keystore-encrypted secrets excluded from backups; no keys in the APK; HTTPS gateway; input/file-type/size validation; zip-slip & zip-bomb protection; XXE-hardened XML; JS-disabled WebViews; permission isolation per tool; sandboxed builds; dependency allowlist; code inspection; rate limiting; audit log (server).
❌ Malware scanning of user files is not implemented (no on-device scanning engine is bundled).

## 23 Play compliance notes
- `REQUEST_INSTALL_PACKAGES` is restricted on Google Play; you'll need to justify it in the Play Console declaration or ship
  the APK installer only in a non-Play build flavour.
- `READ_MEDIA_*` are requested only when opening media categories.

## 24 Tests present
- JVM: expression evaluator, formula engine (cycles, ranges), CSV, dev functions (Base64, URL, SHA-256, JSON, XML, XXE, JWT, colour, case, Markdown escaping), calculators, units, zip-slip, page ranges, validator (8 cases + **every built-in tool must validate**), bindings & conditions, AI JSON extraction.
- Built-in tool self-tests (run by the runtime) for pure operations.
- Instrumented Compose tests: input components, six-section navigation smoke test, calculator end-to-end.
- Backend: path/dependency/plugin allowlist tests.
- **Missing:** instrumented tests for PDF/DOCX rendering, conversions, media, background jobs, APK signing; these need device fixtures.

## Remaining work, in priority order
1. First compile in Android Studio and fix compile errors; run `testDebugUnitTest` and the instrumented tests.
2. Device-test every format in `FormatSupport` and downgrade any that fail.
3. Deploy the backend + builder image; run a full generate → build → sign → install cycle.
4. PPTX export; FLAC/MP3 encoding (needs a licence-compatible encoder); 7z; legacy DOC/XLS/PPT.
5. Character-level rich text in the word processor; images inside DOCX export.
6. Translations; ratings/marketplace backend; malware scanning.
