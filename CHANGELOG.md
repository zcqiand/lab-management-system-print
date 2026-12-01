# CHANGELOG — lab-management-system-print

格式参照 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)。

## [Unreleased]
- chore(templates): **模板建库管线迁移完成 + nextjs 退役面收口（print 立项批次 Task 12 收官段；nextjs 侧同批 commit e8fd6c2）**：
  ①**T3 Minor 清偿**：迁入脚本三件的注释头旧 nextjs 路径字面量清偿——`scripts/export-template-pdf.mjs`（stdout 产物路径两行）、`scripts/export-template-pdf.ps1`（Input/Output 三行）、`scripts/build-template-fields.mjs`（覆写回写路径一行），`src/data/templates/…` → `src/main/resources/print/templates/…`（脚本可执行行在迁移时就已指 print 路径，本批只对齐注释头与真源一致）。
  ②**退役面收口**：旧「docx→背景 PDF+坐标叠印」本地渲染管线在 nextjs 仓整体退役——`pdfReportRender.ts` 内核 + 内核测、CJK 字体资产（src/assets/fonts 三件 + public/fonts 分发副本）、建库期脚本本仓副本三件 + subset-report-font.py（GB2312 预子集生成器随管线退役；字体资产本仓已有同源件 `src/main/resources/print/assets/fonts/NotoSerifSC-Regular.ttf`，如需扩字改 RANGES 重生成时从 nextjs git 历史取回脚本或在本仓重建）、gen-template-index.mjs 字体分发段退役；**105 建库产物校验面（templateFields/templateCoords 两测 + 105 pdf/coords 产物 + public 分发副本）仍在 nextjs 仓保留**，退役边界挂账待人裁（详见 nextjs 仓 CHANGELOG Task 12 段⑥）。
  ③**R16 收口**：nextjs requireTenant 401/403 对齐本仓语义（401=无/坏 token，403=有效 token 缺 tenant_id claim 含空白，AuthConfig/GlobalExceptionHandler/PrintApiTest 同款形状），本仓鉴权代码零改动。
