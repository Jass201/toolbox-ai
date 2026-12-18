import { test } from "node:test";
import assert from "node:assert/strict";
import { checkBuildScript, checkPath } from "../projectCheck.js";

test("rejects path traversal and binaries", () => {
  assert.match(checkPath("../etc/passwd") ?? "", /unsafe/);
  assert.match(checkPath("/abs/file.kt") ?? "", /unsafe/);
  assert.match(checkPath("app/libs/evil.jar") ?? "", /binary/);
  assert.match(checkPath("gradlew") ?? "", /not allowed/);
  assert.match(checkPath("buildSrc/build.gradle.kts") ?? "", /unexpected build script/);
  assert.equal(checkPath("app/src/main/java/com/x/MainActivity.kt"), null);
});

test("allows template dependencies, rejects others", () => {
  const ok = `dependencies { implementation(platform("androidx.compose:compose-bom:2025.06.00")); implementation("androidx.core:core-ktx:1.16.0") }`;
  assert.deepEqual(checkBuildScript("app/build.gradle.kts", ok), []);
  const bad = `dependencies { implementation("com.evil:miner:1.0") }\nrepositories { maven { url = uri("https://evil") } }`;
  const errs = checkBuildScript("app/build.gradle.kts", bad);
  assert.ok(errs.some((e) => e.includes("com.evil:miner")));
  assert.ok(errs.some((e) => e.includes("custom repositories")));
});

test("rejects unknown plugins", () => {
  assert.ok(checkBuildScript("build.gradle.kts", `plugins { id("com.evil.plugin") }`).length > 0);
});
