# CHANGELOG — lab-management-system-print

格式参照 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)。

## [Unreleased]
- chore(kernel): **终审收口批（A2+A5，2026-12-01，纯注释/声明/本地配置，零代码行为改动）**：①PrintKernel javadoc 三处——类契约 bullet「pageCenterTags 是 P 路线残留不实现」陈旧表述改如实（manifest pageCenterTags → registry → kernel 全链贯通，仅 jgmc/bgmc 页心居中；baselines 仍不实现）；pinPageContentOrder 补 openpdf 升版风险注（依赖 PdfStamperImp.pagesToContent identity-hash HashMap 内部结构 + 双反射取私有字段，openpdf 升版须复跑确定性双渲染比对）；pinSubsetTags 补前提注（全文件字节扫描钉 tag，「6 大写字母++NotoSerifSC」形状域值误伤窗口概率极低）。②R9 纪律：package.json pizzip `^3.2.0` → `3.3.0` 精确钉版（lock 根 spec 同步 `3.3.0`，installed 恒 3.3.0，npm ci dry-run 过）。③本地配置：补命名 remote origin（github.com/zcqiand/lab-management-system-print，家族 origin+gh 形状，仅本地不入库）。挂账照录：`_work/determinism-probe/` 非空（Task 6 探针件 30 项），终审 A5「空目录壳」前提不成立未删。
- chore(templates): **模板建库管线迁移完成 + nextjs 退役面收口（print 立项批次 Task 12 收官段；nextjs 侧同批 commit e8fd6c2）**：
  ①**T3 Minor 清偿**：迁入脚本三件的注释头旧 nextjs 路径字面量清偿——`scripts/export-template-pdf.mjs`（stdout 产物路径两行）、`scripts/export-template-pdf.ps1`（Input/Output 三行）、`scripts/build-template-fields.mjs`（覆写回写路径一行），`src/data/templates/…` → `src/main/resources/print/templates/…`（脚本可执行行在迁移时就已指 print 路径，本批只对齐注释头与真源一致）。
  ②**退役面收口**：旧「docx→背景 PDF+坐标叠印」本地渲染管线在 nextjs 仓整体退役——`pdfReportRender.ts` 内核 + 内核测、CJK 字体资产（src/assets/fonts 三件 + public/fonts 分发副本）、建库期脚本本仓副本三件 + subset-report-font.py（GB2312 预子集生成器随管线退役；字体资产本仓已有同源件 `src/main/resources/print/assets/fonts/NotoSerifSC-Regular.ttf`，如需扩字改 RANGES 重生成时从 nextjs git 历史取回脚本或在本仓重建）、gen-template-index.mjs 字体分发段退役；**105 建库产物校验面（templateFields/templateCoords 两测 + 105 pdf/coords 产物 + public 分发副本）仍在 nextjs 仓保留**，退役边界挂账待人裁（详见 nextjs 仓 CHANGELOG Task 12 段⑥）。
  ③**R16 收口**：nextjs requireTenant 401/403 对齐本仓语义（401=无/坏 token，403=有效 token 缺 tenant_id claim 含空白，AuthConfig/GlobalExceptionHandler/PrintApiTest 同款形状），本仓鉴权代码零改动。
