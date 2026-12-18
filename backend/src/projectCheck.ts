import yauzl from "yauzl";

export interface CheckResult { ok: boolean; errors: string[]; files: string[] }

const MAX_ENTRIES = 2000;
const MAX_TOTAL = 50 * 1024 * 1024;

/** Dependencies generated projects may use. Anything else fails the build before Gradle runs. */
export const ALLOWED_DEPENDENCIES = new Set([
  "androidx.compose:compose-bom", "androidx.core:core-ktx", "androidx.activity:activity-compose",
  "androidx.lifecycle:lifecycle-viewmodel-compose", "androidx.compose.ui:ui", "androidx.compose.material3:material3",
  "androidx.compose.material:material-icons-extended", "androidx.compose.ui:ui-tooling-preview", "androidx.compose.ui:ui-tooling",
  "androidx.compose.ui:ui-test-manifest", "junit:junit", "androidx.test.ext:junit", "androidx.compose.ui:ui-test-junit4",
]);
export const ALLOWED_PLUGINS = new Set(["com.android.application", "org.jetbrains.kotlin.android", "org.jetbrains.kotlin.plugin.compose"]);

/** Pure checks on file paths and build scripts (unit tested). */
export function checkPath(name: string): string | null {
  if (name.includes("\0")) return "null byte in path";
  if (name.startsWith("/") || /^[A-Za-z]:/.test(name) || name.split(/[\\/]/).includes("..")) return `unsafe path ${name}`;
  if (/\.(jar|so|dex|aar|class|apk|keystore|jks|p12)$/i.test(name)) return `binary/key file not allowed: ${name}`;
  if (/(^|\/)(local\.properties|gradlew|gradlew\.bat|init\.gradle(\.kts)?)$/.test(name)) return `file not allowed: ${name}`;
  if (/\.gradle(\.kts)?$/.test(name) && !["settings.gradle.kts", "build.gradle.kts", "app/build.gradle.kts"].includes(name)) return `unexpected build script ${name}`;
  return null;
}

export function checkBuildScript(name: string, content: string): string[] {
  const errors: string[] = [];
  for (const m of content.matchAll(/(?:implementation|testImplementation|androidTestImplementation|debugImplementation|ksp|kapt)\s*\(\s*(?:platform\(\s*)?"([^":]+:[^":]+)(?::[^"]*)?"/g)) {
    if (!ALLOWED_DEPENDENCIES.has(m[1])) errors.push(`${name}: dependency ${m[1]} is not on the allowlist`);
  }
  for (const m of content.matchAll(/id\(\s*"([^"]+)"\s*\)/g)) if (!ALLOWED_PLUGINS.has(m[1])) errors.push(`${name}: plugin ${m[1]} is not allowed`);
  if (/\b(exec|ProcessBuilder|Runtime\.getRuntime|maven\s*\{|url\s*=|files\(|fileTree\()/.test(content)) errors.push(`${name}: custom repositories, file dependencies or exec are not allowed`);
  return errors;
}

export function inspectProject(zipPath: string): Promise<CheckResult> {
  return new Promise((resolve, reject) => {
    yauzl.open(zipPath, { lazyEntries: true, validateEntrySizes: true }, (err, zip) => {
      if (err || !zip) return reject(err ?? new Error("Cannot open zip"));
      const errors: string[] = []; const files: string[] = []; let total = 0;
      zip.on("entry", (e: yauzl.Entry) => {
        files.push(e.fileName);
        if (files.length > MAX_ENTRIES) { errors.push("too many files"); zip.close(); return resolve({ ok: false, errors, files }); }
        total += e.uncompressedSize;
        if (total > MAX_TOTAL) { errors.push("project too large"); zip.close(); return resolve({ ok: false, errors, files }); }
        const pe = checkPath(e.fileName); if (pe) errors.push(pe);
        if (/\.gradle\.kts$/.test(e.fileName) && !pe) {
          zip.openReadStream(e, (er, stream) => {
            if (er || !stream) { errors.push(`cannot read ${e.fileName}`); return zip.readEntry(); }
            const chunks: Buffer[] = [];
            stream.on("data", (c: Buffer) => chunks.push(c));
            stream.on("end", () => { errors.push(...checkBuildScript(e.fileName, Buffer.concat(chunks).toString("utf8"))); zip.readEntry(); });
          });
        } else zip.readEntry();
      });
      zip.on("end", () => {
        for (const req of ["settings.gradle.kts", "app/build.gradle.kts", "app/src/main/AndroidManifest.xml"]) if (!files.includes(req)) errors.push(`missing ${req}`);
        resolve({ ok: errors.length === 0, errors, files });
      });
      zip.on("error", reject);
      zip.readEntry();
    });
  });
}
