// Node wrapper for the Word COM template export pipeline.
// Usage: node scripts/export-template-pdf.mjs <basename>
//   e.g. node scripts/export-template-pdf.mjs 105_混凝土抗压强度检测报告
//
// Runs scripts/export-template-pdf.ps1 (Word COM automation) with a hard 60s timeout.
// Prints the two artifact paths to stdout on success:
//   src/main/resources/print/templates/<basename>.pdf
//   src/main/resources/print/templates/<basename>.coords.json
//
// Exit codes: 0 ok / 1 usage or export failure / 2 timeout (WINWORD residue killed)

import { spawn } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import pizzip from "pizzip"; // docxtemplater dep, already in node_modules - no new dependency

const TIMEOUT_MS = 60_000;

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const ps1Path = path.join(repoRoot, "scripts", "export-template-pdf.ps1");

const basename = process.argv[2];
if (!basename) {
  console.error("usage: node scripts/export-template-pdf.mjs <basename>");
  process.exit(1);
}

const docxPath = path.join(repoRoot, "src", "main", "resources", "print", "templates", `${basename}.docx`);
if (!existsSync(docxPath)) {
  console.error(`docx not found: ${docxPath}`);
  process.exit(1);
}

const listWordPids = () =>
  new Promise((resolve) => {
    const p = spawn("tasklist", ["/FI", "IMAGENAME eq WINWORD.EXE", "/FO", "CSV", "/NH"], {
      shell: false,
    });
    let out = "";
    p.stdout.on("data", (d) => (out += d));
    p.on("close", () => {
      const pids = [];
      for (const line of out.split(/\r?\n/)) {
        const m = line.match(/^"WINWORD\.EXE","(\d+)"/i);
        if (m) pids.push(Number(m[1]));
      }
      resolve(pids);
    });
    p.on("error", () => resolve([]));
  });

const killPids = (pids) => {
  for (const pid of pids) {
    try {
      spawn("taskkill", ["/PID", String(pid), "/F"], { shell: false });
    } catch {
      /* best effort */
    }
  }
};

const preExisting = await listWordPids();

const child = spawn(
  "powershell.exe",
  [
    "-NoProfile",
    "-ExecutionPolicy",
    "Bypass",
    "-File",
    ps1Path,
    "-BaseName",
    basename,
  ],
  { cwd: repoRoot, stdio: ["ignore", "pipe", "pipe"] },
);

let stdout = "";
let stderr = "";
child.stdout.on("data", (d) => (stdout += d));
child.stderr.on("data", (d) => (stderr += d));

const timedOut = await new Promise((resolve) => {
  const timer = setTimeout(() => {
    try {
      child.kill();
    } catch {
      /* already gone */
    }
    resolve(true);
  }, TIMEOUT_MS);
  child.on("close", () => {
    clearTimeout(timer);
    resolve(false);
  });
  child.on("error", () => {
    clearTimeout(timer);
    resolve(true);
  });
});

if (timedOut) {
  // abnormal path: hard-kill WINWORD processes spawned by this run
  const now = await listWordPids();
  killPids(now.filter((pid) => !preExisting.includes(pid)));
  console.error(`export-template-pdf timed out after ${TIMEOUT_MS}ms; WINWORD residue killed`);
  process.exit(2);
}

if (child.exitCode !== 0) {
  console.error(`export-template-pdf.ps1 failed (exit ${child.exitCode})`);
  if (stderr.trim()) console.error(stderr.trim());
  process.exit(1);
}

const pdfPath = path.join(repoRoot, "src", "main", "resources", "print", "templates", `${basename}.pdf`);
const coordsPath = path.join(repoRoot, "src", "main", "resources", "print", "templates", `${basename}.coords.json`);

if (!existsSync(pdfPath) || !existsSync(coordsPath)) {
  console.error("ps1 reported success but artifacts are missing on disk");
  if (stderr.trim()) console.error(stderr.trim());
  process.exit(1);
}

// ---- completeness reconciliation ----
// Source of truth: unique `{tag}` occurrences in word/document.xml of the source
// docx vs coords.json keys (excluding _meta). Any mismatch = partial coordinate
// loss (silent value drop) and must fail the run.
// Note: the docx on disk is never saved back, so the post-deletion residual
// check runs inside the ps1 against the live document (exit != 0 on residue).
// · U+00B7 在册（102 钢筋焊接接头 wq· 族值域）
const PLACEHOLDER_RE = /\{[a-zA-Z_][a-zA-Z0-9_·]*\}/g;

const docTags = new Set();
try {
  const zip = pizzip(readFileSync(docxPath));
  const xml = zip.file("word/document.xml").asText();
  // 占位符可能被 Word 跨 run 切裂（同一 {tag} 拆进多个 w:t——103 建设用砂实测 42/127
  // 切裂，105 全连续仅属幸存）：按段落拼回逻辑文本再匹配，与 ps1 侧 Word Find
  // （逻辑文本搜索）与 pass e（.//w:t InnerText 拼接）同语义。裸 XML 正则比对账
  // Word 坐标面少键 = 假失败，已实证。
  for (const p of xml.match(/<w:p[ >][\s\S]*?<\/w:p>/g) ?? []) {
    const text = [...p.matchAll(/<w:t[^>]*>([^<]*)<\/w:t>/g)].map((m) => m[1]).join("");
    for (const m of text.matchAll(PLACEHOLDER_RE)) {
      const inner = m[0].slice(1, -1);
      // docxtemplater 结构循环标记 {#x}/{/x}：非值域，不进对账面（ps1 pass b 同批
      // 跳过——108_砂浆抗压 {#rows} 实测在案；收尾通配删除照删，不产 coords 键）
      if (/^[#/]/.test(inner)) continue;
      docTags.add(inner);
    }
  }
} catch (err) {
  console.error(`failed to read placeholders from docx: ${err.message}`);
  process.exit(1);
}

let coordsTags;
try {
  const coordsDoc = JSON.parse(readFileSync(coordsPath, "utf-8"));
  coordsTags = new Set(Object.keys(coordsDoc).filter((k) => k !== "_meta"));
} catch (err) {
  console.error(`failed to parse coords.json: ${err.message}`);
  process.exit(1);
}

const missing = [...docTags].filter((t) => !coordsTags.has(t));
const extra = [...coordsTags].filter((t) => !docTags.has(t));
if (docTags.size !== coordsTags.size || missing.length > 0 || extra.length > 0) {
  console.error(
    `coords reconciliation failed: docx has ${docTags.size} unique placeholder tags, ` +
      `coords.json has ${coordsTags.size}` +
      (missing.length ? `; missing from coords: ${missing.join(", ")}` : "") +
      (extra.length ? `; unexpected in coords: ${extra.join(", ")}` : ""),
  );
  process.exit(1);
}

// ---- probe gate (docx-fix batch D, 2026-12-02): background clean check ----
// (1) background zero-marker (值<N> 0 hits) + (2) page-ledger bookkeeping
// (_meta.pagesFromDocx = docx clean-export page count; enforced at build).
{
  const probe = spawn(
    "python",
    ["-I", path.join(repoRoot, "scripts", "probe-background-clean.py"), pdfPath, coordsPath],
    { stdio: ["ignore", "pipe", "pipe"] },
  );
  let probeOut = "";
  probe.stdout.on("data", (d) => (probeOut += d));
  probe.stderr.on("data", (d) => (probeOut += d));
  const rc = await new Promise((resolve) => probe.on("close", resolve));
  if (rc !== 0) {
    console.error(probeOut.trim());
    console.error("probe-background-clean gate failed");
    process.exit(1);
  }
  console.log(probeOut.trim());
}

console.log(pdfPath);
console.log(coordsPath);
console.log(`reconciled: ${coordsTags.size}/${docTags.size} placeholder tags, 0 residual`);
