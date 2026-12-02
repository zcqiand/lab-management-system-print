// M03.F09.I03（v2 AcroForm 翻案批，任务 9）：
//   coords.json + 背景 PDF → 单件 AcroForm 模板 PDF（版式 + 域一体）。
// coords.json 是建库期中间件（export-template-pdf.mjs 产物），本脚本据它建域后
// 覆写写回 src/main/resources/print/templates/<basename>.pdf——单件正式件，coords 不分发运行时。
//
// 探针纪律（_work/probe-acroform-v2.mjs 目检过，设计文档 v2 节）：
//   - 先 addToPage（空值）再写值/外观——反序触发内置外观生成，WinAnsi 编 CJK 炸
//   - widget 删 MK /BG /BC（默认白底黑框盖背景表格线）
//   - AP.N 自绘空外观（模板期无值）；运行时逐域按真字宽换行重算 AP.N
//   - 拍平属运行时（flatten updateFieldAppearances:false），建库期不拍平
//
// 用法：node scripts/build-template-fields.mjs <basename>
import { readFileSync, writeFileSync, existsSync } from "node:fs";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import {
  PDFArray,
  PDFDocument,
  PDFBool,
  PDFDict,
  PDFName,
  PDFRawStream,
  decodePDFRawStream,
} from "pdf-lib";

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, "..");

const basename = process.argv[2];
if (!basename) {
  console.error("用法：node scripts/build-template-fields.mjs <basename>");
  process.exit(1);
}

const templatesDir = join(root, "src/main/resources/print/templates");
const pdfPath = join(templatesDir, `${basename}.pdf`);
const coordsPath = join(templatesDir, `${basename}.coords.json`);
for (const p of [pdfPath, coordsPath]) {
  if (!existsSync(p)) {
    console.error(`缺产物：${p}——先跑 export-template-pdf.mjs`);
    process.exit(1);
  }
}

const raw = JSON.parse(readFileSync(coordsPath, "utf8"));
// _meta 是生成端元信息，建域只吃 tag 键；页高留作 cell 模式换算用
const coords = Object.fromEntries(Object.entries(raw).filter(([k]) => k !== "_meta"));
const pageHeight = raw._meta?.pageHeightPt;
if (typeof pageHeight !== "number" || !(pageHeight > 0)) {
  throw new Error("coords.json 缺 _meta.pageHeightPt——cell 模式格底换算必需（禁兜底）");
}

const doc = await PDFDocument.load(readFileSync(pdfPath));
const form = doc.getForm();
const pages = doc.getPages();

// 幂等重建路径已证坏（105 抗渗试点实锤）：在已建域 PDF 上 removeField 后保存，
// pdf-lib 产出的 xref 丢对象——92 域全死引用，内核拍平 NPE。fail-fast：拒收已建域
// PDF，先重跑 export-template-pdf.mjs 产干净背景 PDF 再建域。
if (form.getFields().length > 0) {
  console.error(
    `PDF 已含 ${form.getFields().length} 个 AcroForm 域——禁止在已建域 PDF 上重建` +
      `（removeField 后 xref 坏，105 抗渗试点实锤）。先重跑 export-template-pdf.mjs。`,
  );
  process.exit(1);
}

// 域几何双模式（任务 12 标定）：
//  - cell 模式（表内纯值格，coords 带 height>0 + cellLeft/cellWidth + XML 拓扑
//    row/rowSpan/tableRows + hAlign/vAlign）：Rect 纵向边界从背景 PDF 栅格线定格
//    ——Word COM 的 Information(6) 对右列纯值格系统性上移一格（T12 debug-marker
//    探针定量在案，marker y 只能当窗口 seed 不能当边界）；行合并拓扑来自 docx
//    XML（w:vMerge，PS1 pass e）。widget 打 /CellM /CA /CV（对齐，true=居中），
//    运行时按 Word 单元格对齐语义绘制。coords.y 来自单字符标记行位（PS1 把
//    占位符换成 ¤ 再读：占位符比典型值宽会在窄格自己换行，位置被顶出格顶）。
//  - baseline 模式（表外/表头域，无 height）：首行 baseline 钉 coords.y，
//    Rect 底边容 DEFAULT_MAX_LINES 行——rectY 必须扣 (maxLines−1) 行容量补偿，
//    内核首行 baseline = rectY + (DESCENT + LH·(maxLines−1))·fs，两处同式抵消。
const LINE_HEIGHT = 1.4;
const DEFAULT_MAX_LINES = 2;
const DESCENT = 0.3;
/** marker y 作窗口 seed 的容差：COM 谎报至多一格高（~21pt），给 35pt 上限。 */
const GRID_SEED_TOL = 35;
/**
 * baseline 模式标签吸附容差（pt）：marker y 与背景标签 baseline 的实测偏差逐页漂移
 * （105 p1 −3.9 / p2 +1.8），6pt 覆盖全部实测漂移。带内远线（如 102 机械连接/105
 * 拌合用水页眉杂字「（）」距 bgmc marker 20.8pt）不得吸附——2026-12-02 修复批 bgmc
 * 被吸走 20.8pt 致页心值叠写 jgmc 行实锤。
 */
const LABEL_SNAP_TOL_PT = 6;

// ---- 背景 PDF 栅格线提取（Word 导出的表格线 = 精确行/列边界，域几何真源）----
// 解码各页内容流，跟踪 q/Q/cm 矩阵栈与路径算子：m/l 水平段（|Δy|<0.5）/竖直段
// （|Δx|<0.5）与细 re 矩形（高<1.5→横线、宽<1.5→竖线）分别收进横/竖线段表，
// 再按 y（横）/x（竖）聚类合并共线段。
// 同栈跟踪文本算子（BT/Tm/Td/TD/T*/' '/Tj/TJ）收「背景文字 baseline 位置表」
// （2026-12-01 表外域标签行实测：marker y 与标签 baseline 偏差逐页漂移——105
// p1 标签在 marker 下 3.9pt、p2 在 marker 上 1.8pt——内核拿矩形盲猜必然
// 此页对彼页歪，标签行真源只能是背景文字本身；文字不解码，只取位置）。
function pageContentTexts(pdfDoc, page) {
  const contents = page.node.Contents();
  const streams = [];
  if (contents == null) return streams;
  const items = contents instanceof PDFArray ? contents.asArray() : [contents];
  for (const item of items) {
    const s = pdfDoc.context.lookup(item);
    if (s instanceof PDFRawStream) {
      streams.push(new TextDecoder("latin1").decode(decodePDFRawStream(s).decode()));
    }
  }
  return streams;
}

function gridlines(pdfDoc, page) {
  const segs = []; // 水平 {y, x0, x1}
  const vsegs = []; // 竖直 {x, y0, y1}
  const baselines = []; // 背景文字 baseline {y, x}（bottom-up，用户空间）
  for (const text of pageContentTexts(pdfDoc, page)) {
    const tokens = text.match(/[^ \t\r\n]+/g) ?? [];
    let operands = [];
    const cmStack = [];
    let mat = [1, 0, 0, 1, 0, 0];
    let cur = null;
    const apply = ([x, y]) => [
      mat[0] * x + mat[2] * y + mat[4],
      mat[1] * x + mat[3] * y + mat[5],
    ];
    // 文本状态：Tlm（text-line matrix）平移分量即行起点；baseline = cm × Tlm·(0,0)
    let inText = false;
    let tmE = 0;
    let tmF = 0;
    let tmA = 1;
    let tmB = 0;
    let tmC = 0;
    let tmD = 1;
    let leading = 0;
    const applyText = () => {
      // 用户空间 baseline = mat × (Tlm 平移)（Tlm 右乘 cm 同 cm 栈语义）
      return [mat[0] * tmE + mat[2] * tmF + mat[4], mat[1] * tmE + mat[3] * tmF + mat[5]];
    };
    const showText = () => {
      if (!inText) return;
      const [x, y] = applyText();
      baselines.push({ x, y });
    };
    for (const tk of tokens) {
      if (/^[-+.\d]+$/.test(tk) && Number.isFinite(parseFloat(tk))) {
        operands.push(parseFloat(tk));
        continue;
      }
      // PDF 内容流常把字符串字面量/数字与算子挤进同一空白 token（实测本仓模板
      // `<6FC4>Tj`、`841.9cm` 形态，空白分词下 case "Tj" 永不命中）——按后缀
      // 提取算子，前缀属操作数串；纯算子 token 后缀即自身，语义不变。
      const opM = tk.match(/(BT|ET|Tm|TD|Td|TL|T\*|TJ|Tj|cm|q|Q|re|l|m|')$/);
      switch (opM ? opM[1] : tk) {
        case "q":
          cmStack.push(mat);
          break;
        case "Q":
          if (cmStack.length > 0) mat = cmStack.pop();
          break;
        case "cm": {
          if (operands.length >= 6) {
            const [a, b, c, d, e, f] = operands.slice(-6);
            mat = [
              a * mat[0] + b * mat[2],
              a * mat[1] + b * mat[3],
              c * mat[0] + d * mat[2],
              c * mat[1] + d * mat[3],
              e * mat[0] + f * mat[2] + mat[4],
              e * mat[1] + f * mat[3] + mat[5],
            ];
          }
          break;
        }
        case "BT":
          inText = true;
          tmA = 1;
          tmB = 0;
          tmC = 0;
          tmD = 1;
          tmE = 0;
          tmF = 0;
          break;
        case "ET":
          inText = false;
          break;
        case "Tm":
          if (operands.length >= 6) {
            const [a, b, c, d, e, f] = operands.slice(-6);
            tmA = a;
            tmB = b;
            tmC = c;
            tmD = d;
            tmE = e;
            tmF = f;
          }
          break;
        case "Td":
          if (operands.length >= 2) {
            const [tx, ty] = operands.slice(-2);
            tmE = tmA * tx + tmC * ty + tmE;
            tmF = tmB * tx + tmD * ty + tmF;
          }
          break;
        case "TD":
          if (operands.length >= 2) {
            const [tx, ty] = operands.slice(-2);
            leading = -ty;
            tmE = tmA * tx + tmC * ty + tmE;
            tmF = tmB * tx + tmD * ty + tmF;
          }
          break;
        case "TL":
          if (operands.length >= 1) leading = operands[operands.length - 1];
          break;
        case "T*":
          tmE += tmC * -leading;
          tmF += tmD * -leading;
          break;
        case "'":
          tmE += tmC * -leading;
          tmF += tmD * -leading;
          showText();
          break;
        case "Tj":
        case "TJ":
          showText();
          break;
        case "m":
          if (operands.length >= 2) cur = apply(operands.slice(-2));
          break;
        case "l":
          if (operands.length >= 2 && cur) {
            const p = apply(operands.slice(-2));
            if (Math.abs(p[1] - cur[1]) < 0.5) {
              segs.push({
                y: (p[1] + cur[1]) / 2,
                x0: Math.min(p[0], cur[0]),
                x1: Math.max(p[0], cur[0]),
              });
            } else if (Math.abs(p[0] - cur[0]) < 0.5) {
              vsegs.push({
                x: (p[0] + cur[0]) / 2,
                y0: Math.min(p[1], cur[1]),
                y1: Math.max(p[1], cur[1]),
              });
            }
            cur = p;
          }
          break;
        case "re":
          if (operands.length >= 4) {
            const [x, y, w, h] = operands.slice(-4);
            const p1 = apply([x, y]);
            const p2 = apply([x + w, y + h]);
            if (Math.abs(p2[1] - p1[1]) < 1.5) {
              segs.push({
                y: (p1[1] + p2[1]) / 2,
                x0: Math.min(p1[0], p2[0]),
                x1: Math.max(p1[0], p2[0]),
              });
            }
            if (Math.abs(p2[0] - p1[0]) < 1.5) {
              vsegs.push({
                x: (p1[0] + p2[0]) / 2,
                y0: Math.min(p1[1], p2[1]),
                y1: Math.max(p1[1], p2[1]),
              });
            }
          }
          break;
      }
      operands = [];
    }
  }
  // 按 band（横=y/竖=x）聚类（±0.3）合并共线段（间隙<1 的接续段拼成整线）
  function clusterAxis(list, band, lo, hi) {
    list.sort((a, b) => a[band] - b[band] || a[lo] - b[lo]);
    const lines = [];
    let cluster = [];
    const flush = () => {
      if (cluster.length === 0) return;
      const bandV = cluster.reduce((acc, s) => acc + s[band], 0) / cluster.length;
      cluster.sort((a, b) => a[lo] - b[lo]);
      let cur = null;
      for (const s of cluster) {
        if (cur && s[lo] - cur[hi] < 1) {
          cur[hi] = Math.max(cur[hi], s[hi]);
        } else {
          if (cur) lines.push({ [band]: bandV, [lo]: cur[lo], [hi]: cur[hi] });
          cur = { [lo]: s[lo], [hi]: s[hi] };
        }
      }
      if (cur) lines.push({ [band]: bandV, [lo]: cur[lo], [hi]: cur[hi] });
      cluster = [];
    };
    for (const s of list) {
      if (
        cluster.length > 0 &&
        Math.abs(s[band] - cluster[cluster.length - 1][band]) > 0.3
      )
        flush();
      cluster.push(s);
    }
    flush();
    return lines;
  }
  return {
    h: clusterAxis(segs, "y", "x0", "x1"),
    v: clusterAxis(vsegs, "x", "y0", "y1"),
    baselines,
  };
}

let built = 0;
let snapped = 0;
const gridlineCache = new Map(); // pageIdx → {h, v, baselines}
const baselineCache = new Map(); // pageIdx → 背景 baseline 表（表外域标签行实测用）
for (const [tag, c] of Object.entries(coords)) {
  const page = pages[c.page - 1];
  if (!page) throw new Error(`页码越界 tag=${tag}`);
  const fs = c.fontSize;
  const isCell = typeof c.height === "number" && c.height > 0;
  if (isCell) {
    // cell 模式契约键（PS1 纯值格发射）——缺即 throw（禁兜底）
    for (const k of [
      "cellLeft",
      "cellWidth",
      "hAlign",
      "vAlign",
      "colCellIdx",
      "colCells",
      "colStart",
      "gridSpan",
    ]) {
      if (typeof c[k] !== "number") {
        throw new Error(
          `coords[${tag}] 缺 ${k}（cell 模式契约，PS1 纯值格发射）——禁兜底`,
        );
      }
    }
    if (
      !Array.isArray(c.rowBounds) ||
      c.rowBounds.length < 2 ||
      c.rowBounds.some((v) => typeof v !== "number")
    ) {
      throw new Error(
        `coords[${tag}] rowBounds 非法（须为格端栅格列号升序数组，PS1 纯值格发射）——禁兜底`,
      );
    }
  }
  let rectX = c.x;
  let rectW = c.width;
  let rectY, rectH;
  if (isCell) {
    const centerX = c.hAlign === 1; // w:jc center；左/右一律按左贴处理
    const centerY = c.vAlign === 1; // w:vAlign center；顶/底按顶贴处理
    if (!gridlineCache.has(c.page - 1)) {
      gridlineCache.set(c.page - 1, gridlines(doc, page));
    }
    // 该格所在列的行界线：横向覆盖标记 x 的水平线，按 y 降序。列内格与线区间
    // 一一对应（合并区域内部不画线——XML colCells 个格起点 ↔ colCells+1 条线）：
    // 先选连续 colCells+1 条的窗口（其区间最贴近 marker 行位者即本表），
    // 再取第 colCellIdx 个区间为本格。
    const markerY = c.y + 0.8 * fs; // 标记行顶（bottom-up）
    const colLines = (gridlineCache.get(c.page - 1) ?? {}).h
      .filter((L) => L.x0 - 2 <= c.x && c.x <= L.x1 + 2)
      .sort((a, b) => b.y - a.y);
    const need = c.colCells + 1;
    // 窗口选择在「目标格区间」上算距离（colCellIdx 那一格），不在整窗跨度上：
    // 同页多表上下堆叠且同 x 对齐时（103 建设用砂实测），整窗含 markerY 的 dist=0
    // 窗口不唯一，首窗偏向顶表——把 marker 定格进顶表同号格（118pt 实锤）。
    // 目标格区间含 markerY ⇔ dist=0 且唯一贴近真表；歧义窗口在目标格维度上不再同分。
    let best = null;
    for (let i = 0; i + need <= colLines.length; i++) {
      const top = colLines[i + c.colCellIdx].y;
      const bot = colLines[i + c.colCellIdx + 1].y;
      const dist = markerY > top ? markerY - top : markerY < bot ? bot - markerY : 0;
      if (best === null || dist < best.dist) best = { i, dist };
    }
    if (best === null || best.dist > GRID_SEED_TOL) {
      throw new Error(
        `coords[${tag}] 找不到可信格边界（覆盖 x=${c.x} 的栅格线 ` +
          `${colLines.length} 条，colCells=${c.colCells}，markerY=${markerY.toFixed(1)}）——禁兜底`,
      );
    }
    const cellTop = colLines[best.i + c.colCellIdx].y;
    const cellBottom = colLines[best.i + c.colCellIdx + 1].y;
    if (!(cellTop > cellBottom)) {
      throw new Error(
        `coords[${tag}] 格边界异常 top=${cellTop} bottom=${cellBottom}（禁兜底）`,
      );
    }
    rectH = cellTop - cellBottom;
    rectY = cellBottom;
    // 该格所在行的列界线（2026-12-02 修复批翻案：相邻线对配对法替代计数窗口）。
    // 旧计数窗口「rowBounds.length 条连续竖线」在两族真表上必炸：
    //  - vMerge 行（101 水泥 qd3z_jd 实测）：rowBounds 11 条 vs 带内只画 9 条——
    //    覆盖行里合并区内部格端不落线，计数不可能对齐；
    //  - 无内线行（103 碎（卵）石 kljp_jcz2 实测：第 25 行整行不画内部竖线，像素
    //    扫描在案；103 砂 p4_jcyj：9 vs 7）——同族。
    // 新法：真格左右界恒为**相邻**竖线对（格内不可能有别的线穿过），主锚 =
    // 标记字符 x 含于对内（marker 字符恒在真格内），次锚 = 对宽 ≈ cellWidth
    // （COM cellWidth 精确、cellLeft 谎报在案——宽校验用 cellWidth 不用 cellLeft）。
    // 候选两组：D = 覆盖格带中点的竖线（旧行为集，优先）；D2 = 纵向扩带
    // [rectY−rectH, rectY+2·rectH] 的竖线（无内线行的边界只在其上/下行落线时兜住，
    // kljp_jcz2 实测边界线在上方行 y 162.3..217.35）。D∪D2 全相邻对打分取最优，
    // 同分 D 优先；最优分 > GRID_SEED_TOL 即 throw——禁兜底。
    const rowBoundsIdx = (() => {
      const iL = c.rowBounds.indexOf(c.colStart);
      const iR = c.rowBounds.indexOf(c.colStart + c.gridSpan);
      if (iL < 0 || iR <= iL) {
        throw new Error(
          `coords[${tag}] rowBounds 不含格端（rowBounds=${JSON.stringify(c.rowBounds)} ` +
            `colStart=${c.colStart} gridSpan=${c.gridSpan}）——禁兜底`,
        );
      }
      return { iL, iR };
    })();
    const allV = gridlineCache.get(c.page - 1).v;
    const midY = rectY + rectH / 2;
    const candSets = [
      allV
        .filter((L) => L.y0 - 2 <= midY && midY <= L.y1 + 2)
        .sort((a, b) => a.x - b.x),
      allV
        .filter((L) => L.y0 < rectY + 2 * rectH && L.y1 > rectY - rectH)
        .sort((a, b) => a.x - b.x),
    ];
    let bestX = null; // { score, dist, lf, rt, fromD }
    for (let setIdx = 0; setIdx < candSets.length; setIdx++) {
      const lines = candSets[setIdx];
      for (let i = 0; i + 1 < lines.length; i++) {
        const lf = lines[i].x;
        const rt = lines[i + 1].x;
        if (rt - lf <= 0) continue;
        const contains = lf - 0.01 <= c.x && c.x <= rt + 0.01;
        const dist = contains ? 0 : c.x < lf ? lf - c.x : c.x - rt;
        const score = (contains ? 0 : 500 + dist) + Math.abs(rt - lf - c.cellWidth);
        const better =
          bestX === null ||
          score < bestX.score ||
          (score === bestX.score && setIdx === 0 && !bestX.fromD);
        if (better) bestX = { score, dist, lf, rt, fromD: setIdx === 0 };
      }
    }
    if (bestX === null || bestX.score > GRID_SEED_TOL) {
      throw new Error(
        `coords[${tag}] 找不到可信列边界（相邻线对配对：格带中点覆盖竖线 ` +
          `${candSets[0].length} 条 / 扩带 ${candSets[1].length} 条，` +
          `rowBounds=${JSON.stringify(c.rowBounds)}（格端位 ${rowBoundsIdx.iL}/${rowBoundsIdx.iR}），` +
          `cellWidth=${c.cellWidth}，markerX=${c.x.toFixed(1)}）——禁兜底`,
      );
    }
    const cellLeft = bestX.lf;
    const cellRight = bestX.rt;
    if (!(cellRight > cellLeft)) {
      throw new Error(
        `coords[${tag}] 列边界异常 left=${cellLeft} right=${cellRight}（禁兜底）`,
      );
    }
    if (centerX) {
      rectX = cellLeft;
      rectW = cellRight - cellLeft;
    } else {
      // 左对齐：标记 x = 真实文字起点（Word 左贴从行首起画），Rect 右缘=格右缘
      rectX = c.x;
      rectW = cellRight - c.x;
    }
    if (!(rectW > 0))
      throw new Error(
        `coords[${tag}] cell Rect 宽非正（cellLeft=${c.cellLeft} cellWidth=${c.cellWidth} x=${c.x}）`,
      );
  } else {
    rectH = (DESCENT + LINE_HEIGHT * DEFAULT_MAX_LINES) * fs;
    rectY = c.y - (DESCENT + LINE_HEIGHT * (DEFAULT_MAX_LINES - 1)) * fs;
    // 标签行实测钉 Rect（2026-12-01 表外域二连事故治本；2026-12-02 修复批收窄吸附带）：
    // marker y 与背景标签 baseline 的偏差逐页漂移（105 p1 −3.9 / p2 +1.8），内核按矩形
    // 排字只能二选一。这里取距 marker ≤ LABEL_SNAP_TOL_PT（6pt，实测漂移全覆盖）的
    // 背景 baseline，取最近者为本行标签线 L，rectY = L − rectH/2 + 0.38·fs——内核实墨
    // 居中落点恒等于 L：baseline = rectY + (rectH + fs)/2 − 0.88·fs = L。
    // 旧「Rect 带内取最近」在页眉杂字形状下吸错锚（102 机械连接/105 拌合用水实测：
    // 背景杂字「（）」baseline 距 bgmc marker 20.8pt，落进旧 rectY±rectH 带 → bgmc
    // 被吸离自身基线 20.8pt，页心值叠写 jgmc 行）。6pt 内无 baseline（纯空白区/无
    // 标签可对）→ 保持 marker 矩形（不吸附）。
    if (!baselineCache.has(c.page - 1)) {
      baselineCache.set(
        c.page - 1,
        (gridlineCache.get(c.page - 1) ?? gridlines(doc, page)).baselines,
      );
    }
    const band = baselineCache
      .get(c.page - 1)
      .filter((b) => Math.abs(b.y - c.y) <= LABEL_SNAP_TOL_PT);
    if (band.length > 0) {
      let bestL = band[0];
      for (const b of band) {
        if (Math.abs(b.y - c.y) < Math.abs(bestL.y - c.y)) bestL = b;
      }
      rectY = bestL.y - rectH / 2 + 0.38 * fs;
      snapped++;
    }
  }

  const field = form.createTextField(tag);
  // 空值建域：addToPage 先行（内置外观空值安全），不 setText——值属运行时
  field.addToPage(page, {
    x: rectX,
    y: rectY,
    width: rectW,
    height: rectH,
    borderWidth: 0,
    borderColor: undefined,
    backgroundColor: undefined,
  });
  // cell 模式标记：widget /CellM + /CA /CV（值按 Word 单元格对齐语义绘制；域即
  // SSOT，运行时不读 coords——居中/对齐语义必须烘进模板）
  if (isCell) {
    const widget = doc.context.lookup(field.acroField.Kids().get(0));
    widget.set(PDFName.of("CellM"), PDFBool.True);
    widget.set(PDFName.of("CA"), c.hAlign === 1 ? PDFBool.True : PDFBool.False);
    widget.set(PDFName.of("CV"), c.vAlign === 1 ? PDFBool.True : PDFBool.False);
  }
  // fontSize 钉进 DA（运行时解析 DA 取字号——域即 SSOT，运行时不读 coords；缺 DA 禁兜底）
  field.setFontSize(fs);

  const widgetDict = doc.context.lookup(field.acroField.Kids().get(0));
  const mk = widgetDict.lookupMaybe(PDFName.of("MK"), PDFDict);
  if (mk) {
    mk.delete(PDFName.of("BG"));
    mk.delete(PDFName.of("BC"));
  }
  // 自绘空外观：BBox 同 rect，无文字算子——模板期视觉零侵入
  const apStream = doc.context.flateStream("", {
    Type: "XObject",
    Subtype: "Form",
    FormType: 1,
    BBox: doc.context.obj([0, 0, rectW, rectH]),
    Matrix: doc.context.obj([1, 0, 0, 1, 0, 0]),
    Resources: doc.context.obj({}),
  });
  const apDict = doc.context.obj({});
  apDict.set(PDFName.of("N"), doc.context.register(apStream));
  widgetDict.set(PDFName.of("AP"), apDict);
  built++;
}

const out = await doc.save();
writeFileSync(pdfPath, out);

// ---- probe gate (docx-fix batch D, 2026-12-02): committed clean check ----
// (1) page ledger: committed pages == coords._meta.pagesFromDocx (docx clean
//     export page count recorded at export); (2) committed zero-marker.
{
  const { spawn } = await import("node:child_process");
  const probe = spawn(
    "python",
    ["-I", join(root, "scripts", "probe-committed-fields.py"), pdfPath, coordsPath],
    { stdio: ["ignore", "pipe", "pipe"] },
  );
  let probeOut = "";
  probe.stdout.on("data", (d) => (probeOut += d));
  probe.stderr.on("data", (d) => (probeOut += d));
  const rc = await new Promise((resolve) => probe.on("close", resolve));
  if (rc !== 0) {
    console.error(probeOut.trim());
    console.error("probe-committed-fields gate failed");
    process.exit(1);
  }
  console.log(probeOut.trim());
}

console.log(
  JSON.stringify({
    basename,
    fieldsBuilt: built,
    labelSnapped: snapped,
    coordsTotal: Object.keys(coords).length,
    bytes: out.byteLength,
    written: pdfPath,
  }),
);
