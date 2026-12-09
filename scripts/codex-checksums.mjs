#!/usr/bin/env node
/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

// Prints what the agent SDK records for one platform's pinned Codex: the npm package's integrity, which codej checks a
// download against, then the SHA-256 of each file codej takes from it.
//
//   node scripts/codex-checksums.mjs --platform darwin-arm64|darwin-x64|linux-arm64|linux-x64

import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { parseArgs } from "node:util";
import { PLATFORMS, checkLayout, download, sha256 } from "./codex-release.mjs";

const { values } = parseArgs({ options: { platform: { type: "string" } } });
const platform = PLATFORMS[values.platform];
if (!platform) {
  console.error(`Usage: node scripts/codex-checksums.mjs --platform ${Object.keys(PLATFORMS).join("|")}`);
  process.exit(2);
}

const work = mkdtempSync(join(tmpdir(), "codex-checksums-"));
try {
  const { vendor, integrity } = await download(values.platform, work);
  checkLayout(vendor);
  console.log(`${platform.classifier}/archive=${integrity}`);
  for (const file of platform.files) {
    console.log(`${platform.classifier}/${file}=${sha256(join(vendor, file))}`);
  }
}
finally {
  rmSync(work, { recursive: true, force: true });
}
