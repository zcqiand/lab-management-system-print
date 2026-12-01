# export-template-pdf.ps1
# Word COM export pipeline for report blank templates.
# Input : src/main/resources/print/templates/<BaseName>.docx
# Output: src/main/resources/print/templates/<BaseName>.pdf          (placeholders stripped, layout untouched)
#         src/main/resources/print/templates/<BaseName>.coords.json  (placeholder coordinates, PDF origin bottom-left)
#
# Order matters: collect coordinates FIRST, then delete placeholders, then export PDF.
# Reversing the order would leave literal "{tag}" text in the PDF.
#
# Usage: powershell -NoProfile -ExecutionPolicy Bypass -File scripts/export-template-pdf.ps1 -BaseName <basename>
# Exit : 0 ok / 2 busy (another export running) / 1 failure (message on stderr)

param(
    [Parameter(Mandatory = $true)][string]$BaseName
)

$ErrorActionPreference = 'Stop'

# ---- resolve paths (absolute, repo root = parent of scripts/) ----
$repoRoot = Split-Path -Parent $PSScriptRoot
$templatesDir = Join-Path $repoRoot 'src\main\resources\print\templates'
$docxPath = Join-Path $templatesDir ($BaseName + '.docx')
$pdfPath = Join-Path $templatesDir ($BaseName + '.pdf')
$jsonPath = Join-Path $templatesDir ($BaseName + '.coords.json')

if (-not (Test-Path -LiteralPath $docxPath)) {
    Write-Error ("docx not found: " + $docxPath)
    exit 1
}

# ---- single-instance guard ----
$mutex = New-Object System.Threading.Mutex($false, 'Global\export-template-pdf-word-com')
if (-not $mutex.WaitOne(0)) {
    Write-Error 'another export-template-pdf run is already holding the Word COM mutex'
    exit 2
}

# ---- WINWORD residue guard: remember pre-existing PIDs, only touch new ones ----
$preExistingWordPids = @()
try {
    $preExistingWordPids = @(Get-Process WINWORD -ErrorAction SilentlyContinue | ForEach-Object { $_.Id })
} catch { }

$word = $null
$doc = $null
$succeeded = $false

try {
    $word = New-Object -ComObject Word.Application
    $word.Visible = $false
    $word.DisplayAlerts = 0   # wdAlertsNone

    # ReadOnly=$false: we will edit (delete placeholders) and export, never save back to docx
    $doc = $word.Documents.Open($docxPath, $false, $false)
    $doc.Repaginate()

    $pageSetup = $doc.PageSetup
    $pageHeight = [double]($pageSetup.PageHeight)     # measured, never hardcode
    $pageWidth = [double]($pageSetup.PageWidth)
    $paraFallbackWidth = [Math]::Round($pageWidth - [double]($pageSetup.LeftMargin) - [double]($pageSetup.RightMargin), 2)

    # ---- pass a: table cell enumeration (cell geometry + alignment ONLY) ----
    # 位置不从表格取：Cell.Range Information(6) 回的是首 LINE top，占位符在窄格
    # 换行时被顶出格顶（T12 实测 6.24pt 偏差）；坐标一律走 pass c 单字符标记。
    # 本 pass 只记：
    #   纯值格（格内除 {tag} 外无文字）→ height（容量）+ cellLeft/cellWidth
    #   （整格横向边界）+ hAlign/vAlign（Word 对齐语义，build 期烘 /CA /CV）；
    #   带标签格（如 "委托单位：{wtdw}"）→ 只记 cellLeft（pass d 宽度精化用）。
    # Range.Cells（不是 Rows/Cells）才能在 vMerge 合并表上不炸；首出现优先。
    $coords = [ordered]@{}
    $cellPropsByTag = @{}      # 纯值格：cell 模式契约键
    $labelCellLeftByTag = @{}  # 带标签格：格左缘（宽度精化）
    foreach ($tbl in $doc.Tables) {
        foreach ($cell in $tbl.Range.Cells) {
            try {
                $cellText = $cell.Range.Text
                # strip end-of-cell marks (CR + BEL); -replace, not String.Replace(Char,Char):
                # that overload rejects '' as newChar and would throw per cell
                $cellText = $cellText -replace '[\r\a]', ''
                # · = ·（102 钢筋焊接接头 wq· 族值域实测在册）
                $matchesFound = [regex]::Matches($cellText, '\{[A-Za-z0-9_#/\-·]+\}')
                if ($matchesFound.Count -eq 0) { continue }
                # 纯值格判定：剥掉 {tag} 后无残余文字（含空白）
                $stripped = $cellText
                foreach ($m in $matchesFound) { $stripped = $stripped.Replace($m.Value, '') }
                $isPureCell = ($stripped.Trim().Length -eq 0)
                $cellLeft = [double]($cell.Range.Information(5))
                $cellTop = [double]($cell.Range.Information(6))   # 行判定参考（有偏，仅粗用）
                $page = [int]($cell.Range.Information(3))
                $cellW = [double]$cell.Width
                $cellH = [double]$cell.Height
                # wdUndefined (9999999，表头布局表) 与 <=0 不作 cell 模式——build 落 baseline 模式
                if ($cellH -ge 9999999 -or $cellH -le 0) { $cellH = 0 }
                # 对齐语义不从 COM 取（T12 debug-marker 探针实证：ParagraphFormat
                # 直排值读 0、Information(6) 系统性上移一行）——w:jc / w:vAlign /
                # 行合并拓扑走 pass e 的 document.xml，XML 直排值是权威。
                foreach ($m in $matchesFound) {
                    $tag = $m.Value.Trim('{', '}', '#', '/')
                    if ($isPureCell) {
                        if (-not $cellPropsByTag.ContainsKey($tag)) {
                            # 首出现优先
                            $cellPropsByTag[$tag] = @{
                                page = $page; left = $cellLeft; top = $cellTop
                                width = $cellW; height = $cellH
                            }
                        }
                    } else {
                        if (-not $labelCellLeftByTag.ContainsKey($tag)) {
                            $labelCellLeftByTag[$tag] = @{ page = $page; left = $cellLeft; width = $cellW; top = $cellTop }
                        }
                    }
                }
            } catch {
                # a single hostile cell must not abort the whole harvest
                continue
            }
        }
    }

    # ---- pass e: docx XML topology + effective alignment (COM lies, XML is SSOT) ----
    # COM 证据（T12 debug-marker 探针在案）：右列纯值格 Information(6) 系统性上移
    # 一行（恰一格高）、ParagraphFormat.Alignment 直排居中却读 0（样式继承不回读）。
    # document.xml 直排值是权威：w:jc（水平对齐）/ w:vAlign（垂直对齐）/ w:vMerge
    # （行合并 restart/continue）/ w:tr 序（行号）。产出行几何键（纯值格）：
    # row=0 基行号、rowSpan=vMerge 合并行数、tableRows=表总行数——build 脚本
    # 据此到背景 PDF 栅格线上定格边界（行高是自动排版，XML 里没有，PDF 里有）。
    Add-Type -AssemblyName System.IO.Compression
    $wNs = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
    $fs = [System.IO.FileStream]::new($docxPath, 'Open', 'Read', 'ReadWrite')
    $zip = [System.IO.Compression.ZipArchive]::new($fs, 'Read')
    $entry = $zip.GetEntry('word/document.xml')
    $sr = New-Object System.IO.StreamReader($entry.Open(), [System.Text.Encoding]::UTF8)
    [xml]$docXml = $sr.ReadToEnd()
    $sr.Close(); $zip.Dispose(); $fs.Dispose()
    $ns = New-Object System.Xml.XmlNamespaceManager($docXml.NameTable)
    $ns.AddNamespace('w', $wNs)
    # 嵌套表不支持：外层 tc 的 .//w:t 会吞内层 tag，拓扑错位——fail-fast
    if ($docXml.SelectNodes('//w:tbl//w:tbl', $ns).Count -gt 0) {
        throw 'nested tables are not supported by the export pipeline (w:tbl inside w:tc)'
    }
    function Convert-Jc([string]$v) {
        switch ($v) { 'center' { 1 } 'right' { 2 } default { 0 } }   # left/both/缺省=0
    }
    function Convert-VAlign([string]$v) {
        switch ($v) { 'center' { 1 } 'bottom' { 2 } default { 0 } }  # top/缺省=0
    }
    $xmlPropsByTag = @{}
    foreach ($tbl in $docXml.SelectNodes('//w:tbl', $ns)) {
        $grid = @()
        # 列起点登记：colStart → 该列发生「格起点」（非 continue）的行号清单。
        # 行边界在窄列里不是每条都画（合并区域内部无线）——列的第 k 个格
        # 对应该列栅格线表的第 k 区间（build 脚本按此定格），起点计数是映射键。
        $startsByCol = @{}
        foreach ($tr in $tbl.SelectNodes('w:tr', $ns)) {
            $rowCells = @()
            $colStart = 0
            foreach ($tc in $tr.SelectNodes('w:tc', $ns)) {
                $gridSpan = 1
                $vmerge = ''
                $vAlign = 0
                $jc = 0
                $tcPr = $tc.SelectSingleNode('w:tcPr', $ns)
                if ($null -ne $tcPr) {
                    $gs = $tcPr.SelectSingleNode('w:gridSpan', $ns)
                    if ($null -ne $gs) { $gridSpan = [int]$gs.GetAttribute('val', $wNs) }
                    $vm = $tcPr.SelectSingleNode('w:vMerge', $ns)
                    if ($null -ne $vm) {
                        $vmVal = $vm.GetAttribute('val', $wNs)
                        $vmerge = if ($vmVal -eq 'restart') { 'restart' } else { 'continue' }  # 无 val 属性=continue
                    }
                    $va = $tcPr.SelectSingleNode('w:vAlign', $ns)
                    if ($null -ne $va) { $vAlign = Convert-VAlign ($va.GetAttribute('val', $wNs)) }
                }
                $pNode = $tc.SelectNodes('w:p', $ns) | Select-Object -First 1
                if ($null -ne $pNode) {
                    $jcNode = $pNode.SelectSingleNode('w:pPr/w:jc', $ns)
                    if ($null -ne $jcNode) { $jc = Convert-Jc ($jcNode.GetAttribute('val', $wNs)) }
                }
                $text = ($tc.SelectNodes('.//w:t', $ns) | ForEach-Object { $_.InnerText }) -join ''
                $rowCells += @{ colStart = $colStart; gridSpan = $gridSpan; vmerge = $vmerge; jc = $jc; vAlign = $vAlign; text = $text }
                $colStart += $gridSpan
            }
            $grid += , $rowCells
            foreach ($cell in $rowCells) {
                if ($cell.vmerge -ne 'continue') {
                    if (-not $startsByCol.ContainsKey($cell.colStart)) { $startsByCol[$cell.colStart] = @() }
                    $startsByCol[$cell.colStart] += ($grid.Count - 1)
                }
            }
        }
        # 展开行合并：restart 格向下数 continue 同列格；同时按列起点计数产出
        # colCellIdx（该列第几个格，0 基）/ colCells（该列总格数）/
        # rowBounds（本格覆盖行界的栅格列号升序集合——竖线窗口映射键。宽合并格
        # 所在行不画内部竖线，行界集合≠全表栅格，必须按本格覆盖行的实际格端计）
        for ($r = 0; $r -lt $grid.Count; $r++) {
            foreach ($cell in $grid[$r]) {
                $ms = [regex]::Matches($cell.text, '\{[A-Za-z0-9_#/\-·]+\}')
                if ($ms.Count -eq 0) { continue }
                $starts = $startsByCol[$cell.colStart]
                $colCellIdx = 0
                foreach ($sRow in $starts) { if ($sRow -lt $r) { $colCellIdx++ } }
                # 本格纵向覆盖的行（restart 向下数 continue 同列格）
                $rows = @($r)
                if ($cell.vmerge -eq 'restart') {
                    for ($r2 = $r + 1; $r2 -lt $grid.Count; $r2++) {
                        $cont = $false
                        foreach ($c2 in $grid[$r2]) {
                            if ($c2.colStart -eq $cell.colStart -and $c2.vmerge -eq 'continue') { $cont = $true; break }
                        }
                        if (-not $cont) { break }
                        $rows += $r2
                    }
                }
                # 覆盖行的格端边界集合（0 = 表左缘，各格 colStart+gridSpan = 格右端）
                $bounds = New-Object System.Collections.Generic.HashSet[int]
                [void]$bounds.Add(0)
                foreach ($r2 in $rows) {
                    foreach ($c2 in $grid[$r2]) { [void]$bounds.Add([int]($c2.colStart + $c2.gridSpan)) }
                }
                $rowBounds = @($bounds | Sort-Object)
                foreach ($m in $ms) {
                    $tag = $m.Value.Trim('{', '}', '#', '/')
                    if (-not $xmlPropsByTag.ContainsKey($tag)) {
                        # 首出现优先（docx XML 顺序 = 文档顺序，与 Word 扫描一致）
                        $xmlPropsByTag[$tag] = @{
                            colCellIdx = $colCellIdx
                            colCells = $starts.Count
                            colStart = [int]$cell.colStart
                            gridSpan = [int]$cell.gridSpan
                            rowBounds = $rowBounds
                            hAlign = [int]$cell.jc; vAlign = [int]$cell.vAlign
                        }
                    }
                }
            }
        }
    }

    # ---- pass b: doc-wide tag scan (names only, document order) ----
    # 坐标读取挪到 pass c（单字符标记）；这里只收集 tag 清单。Find 扫不到的
    # 占位符（跨 run 切裂）会留在文档里，被收尾 residual check 拦下（throw）。
    $tagList = @()
    $scan = $doc.Content
    $scanFind = $scan.Find
    $scanFind.ClearFormatting()
    $scanFind.MatchWildcards = $true
    $scanFind.Forward = $true
    $scanFind.Wrap = 1   # wdFindStop
    $null = $scanFind.Execute('\{[!\{]@\}', $false, $false, $true, $false, $false, $true, 1, $false, '', 0)
    while ($scanFind.Found) {
        # docxtemplater 结构循环标记 {#x}/{/x}（非值域）：不进 tagList——pass c 会把
        # 剥壳后的 \{x\} 拿去搜坐标，文档里不存在必 fail-fast（108_砂浆抗压 {#rows}
        # 实测在案）。收尾通配删除照删，不产 coords 键。
        if ($scan.Text -notmatch '^\{[#/]') {
            $tag = $scan.Text.Trim('{', '}', '#', '/')
            if ($tagList -notcontains $tag) { $tagList += $tag }
        }
        $scan.Collapse(0)   # wdCollapseEnd
        $null = $scanFind.Execute('\{[!\{]@\}', $false, $false, $true, $false, $false, $true, 1, $false, '', 0)
    }
    if ($tagList.Count -eq 0) {
        throw 'no placeholders found - aborting before PDF export'
    }

    # ---- pass c: marker coordinates (single-char marker kills placeholder wrap) ----
    # 占位符 {tag} 比典型值宽、窄格里自己换行 → 直接读占位符 = 换行首行 top
    # （被顶出格顶，T12 定量在案）。先把首个 {tag} 换成单字符标记 ¤（U+00A4，
    # 永不换行，Word 按真实值线排版：居中格排格心线上，左贴格排在标签后），
    # 读坐标后即删。同 tag 二次出现留给收尾删除 pass 处理。
    $marker = [string][char]0xA4
    $preExisting = $doc.Content.Find
    $preExisting.ClearFormatting(); $preExisting.MatchWildcards = $false; $preExisting.Wrap = 1
    $null = $preExisting.Execute($marker, $false, $false, $false, $false, $false, $true, 1, $false, '', 0)
    if ($preExisting.Found) {
        throw ("template already contains the marker char U+00A4 - pick another marker")
    }
    $coords = [ordered]@{}
    $markerFailures = @()
    foreach ($tag in $tagList) {
        $repRange = $doc.Content
        $repFind = $repRange.Find
        $repFind.ClearFormatting()
        $repFind.Replacement.ClearFormatting()
        $repFind.MatchWildcards = $true   # wildcard 模式 { 是量词——FindText 侧 \{tag\} 转义
        $repFind.Forward = $true
        $repFind.Wrap = 1
        # Replace=1 (wdReplaceOne)：只换首个出现，位置语义与"首出现优先"一致
        $null = $repFind.Execute(('\{' + $tag + '\}'), $false, $false, $true, $false, $false, $true, 1, $false, $marker, 1)
        if (-not $repFind.Found) { $markerFailures += $tag; continue }
        $mkRange = $doc.Content
        $mkFind = $mkRange.Find
        $mkFind.ClearFormatting()
        $mkFind.MatchWildcards = $false
        $mkFind.Forward = $true
        $mkFind.Wrap = 1
        $null = $mkFind.Execute($marker, $false, $false, $false, $false, $false, $true, 1, $false, '', 0)
        if (-not $mkFind.Found) { $markerFailures += $tag; continue }
        $size = [double]($mkRange.Font.Size)
        if ($size -ge 9999999) { $size = [double]($mkRange.Characters.First.Font.Size) }
        $coords[$tag] = @{
            page = [int]($mkRange.Information(3))       # wdActiveEndPageNumber
            x = [Math]::Round([double]($mkRange.Information(5)), 2)
            yTop = [Math]::Round([double]($mkRange.Information(6)), 2)  # 行顶（自页顶）
            width = $paraFallbackWidth
            fontSize = [Math]::Round($size, 2)
        }
        $null = $mkRange.Delete()
    }
    if ($markerFailures.Count -gt 0) {
        throw ("marker coordinate harvest failed for " + $markerFailures.Count + " placeholder(s): " + ($markerFailures -join ', '))
    }

    # ---- pass d: width refinement ----
    # 纯值格 tag：宽 = 整格 cellWidth（内核格内居中/左贴吃整格几何）。
    # 带标签格 / 表外 tag：可用宽 = 到下一同排 cell 左缘的距离（上限 cellWidth /
    # 段落宽）；行判定用标记真位置 ±2pt（两边都是标记行位，无占位符换行偏差）。
    foreach ($tag in $tagList) {
        if ($cellPropsByTag.ContainsKey($tag)) {
            $coords[$tag]['width'] = [Math]::Round([double]$cellPropsByTag[$tag]['width'], 2)
            continue
        }
        $g = $coords[$tag]
        $tagX = [double]$g['x']
        $minNext = $null
        foreach ($other in $tagList) {
            if ($other -eq $tag) { continue }
            $cellLeft = $null
            if ($cellPropsByTag.ContainsKey($other)) { $cellLeft = [double]$cellPropsByTag[$other]['left'] }
            elseif ($labelCellLeftByTag.ContainsKey($other)) { $cellLeft = [double]$labelCellLeftByTag[$other]['left'] }
            if ($null -eq $cellLeft) { continue }
            $og = $coords[$other]
            if ($og['page'] -ne $g['page']) { continue }
            if ([Math]::Abs([double]$og['yTop'] - [double]$g['yTop']) -gt 2) { continue }
            $dx = $cellLeft - $tagX
            if ($dx -lt 1) { continue }
            if ($null -eq $minNext -or $dx -lt $minNext) { $minNext = $dx }
        }
        $refined = [double]$g['width']
        if ($null -ne $minNext) { $refined = [Math]::Min($minNext, $refined) }
        if ($labelCellLeftByTag.ContainsKey($tag)) {
            # 带标签格：上限 = 格右缘 − 标记 x（标签后的可用宽）
            $lp = $labelCellLeftByTag[$tag]
            $refined = [Math]::Min($refined, [double]$lp['left'] + [double]$lp['width'] - $tagX)
        }
        $coords[$tag]['width'] = [Math]::Round($refined, 2)
    }

    # ---- convert to PDF-origin (bottom-left): y = pageHeight - y_word ----
    $out = [ordered]@{}
    $out['_meta'] = [ordered]@{
        unit = 'pt'
        origin = 'bottom-left'
        note = 'x/y in points. Coordinates are read from a single-char marker (each {tag} is replaced by U+00A4 before reading, then deleted): y = PageHeight - marker_line_top - 0.8*fontSize (baseline approximation); x = marker start (labeled cell: right after the label; pure cell: cell-centered single char - the build script re-derives cell geometry from cellLeft/cellWidth for cell-mode fields, so marker x is informational there). width = refined per tag: pure value cells take the whole cell width; labeled/out-of-table tags take distance to the next same-row cell left edge (marker-true positions, +/-2pt), capped. Cell-mode contract keys (pure value cells only): height = table cell height in pt (wdUndefined/invalid -> omitted -> baseline mode at build); cellLeft/cellWidth = whole-cell horizontal bounds; hAlign = first-paragraph alignment (0 left / 1 center / 2 right); vAlign = cell vertical alignment (0 top / 1 center / 2 bottom). page is 1-based.'
        source = ($BaseName + '.docx')
        pageHeightPt = [Math]::Round($pageHeight, 2)
        placeholderCount = $coords.Count
        generatedAt = (Get-Date -Format 'o')
    }
    foreach ($key in $coords.Keys) {
        $g = $coords[$key]
        $entry = [ordered]@{
            page = $g.page
            x = $g.x
            # baseline approximation: the marker line TOP from page top, converted
            # to PDF bottom-up baseline = pageHeight - yTop - 0.8 x fontSize
            y = [Math]::Round($pageHeight - $g.yTop - [double]($g.fontSize) * 0.8, 2)
            width = $g.width
            fontSize = $g.fontSize
        }
        # cell-mode contract keys: pure value cells only. Alignment + row topology
        # come from document.xml (pass e); horizontal bounds + height from Word COM.
        # build-template-fields.mjs turns them into Rect from background-PDF
        # gridlines + /CellM /CA /CV alignment markers.
        if ($cellPropsByTag.ContainsKey($key)) {
            $p = $cellPropsByTag[$key]
            if ([double]$p['height'] -gt 0) {
                $entry['height'] = [Math]::Round([double]$p['height'], 2)
            }
            $entry['cellLeft'] = [Math]::Round([double]$p['left'], 2)
            $entry['cellWidth'] = [Math]::Round([double]$p['width'], 2)
            if ($xmlPropsByTag.ContainsKey($key)) {
                $x = $xmlPropsByTag[$key]
                $entry['hAlign'] = [int]$x['hAlign']
                $entry['vAlign'] = [int]$x['vAlign']
                $entry['colCellIdx'] = [int]$x['colCellIdx']
                $entry['colCells'] = [int]$x['colCells']
                $entry['colStart'] = [int]$x['colStart']
                $entry['gridSpan'] = [int]$x['gridSpan']
                $entry['rowBounds'] = @($x['rowBounds'])
            } else {
                # 纯值格却在 XML 里找不到拓扑（跨 run 切裂等）——禁兜底，宁可不产
                throw ("pure-cell tag '" + $key + "' has no XML topology - aborting")
            }
        }
        $out[$key] = $entry
    }

    $json = ConvertTo-Json -InputObject $out -Depth 4
    [System.IO.File]::WriteAllText($jsonPath, $json, (New-Object System.Text.UTF8Encoding($false)))

    # ---- delete ALL placeholder text ({tag}, {#loop}, {/loop}), keep layout ----
    $repRange = $doc.Content
    $rep = $repRange.Find
    $rep.ClearFormatting()
    $rep.Replacement.ClearFormatting()
    $rep.Forward = $true
    $rep.Wrap = 1
    # positional Execute: FindText, MatchCase, MatchWholeWord, MatchWildcards, MatchSoundsLike,
    #                     MatchAllWordForms, Forward, Wrap, Format, ReplaceWith, Replace(2=wdReplaceAll)
    $null = $repRange.Find.Execute('\{[!\{]@\}', $false, $false, $true, $false, $false, $true, 1, $false, '', 2)

    # ---- residual check: the docx is NEVER saved back, so the on-disk document.xml
    # still holds the tags by design; verify the deletion INSIDE the live document
    # instead - any surviving {tag} means a broken strip and a tainted background PDF ----
    $residualRange = $doc.Content
    $residualFind = $residualRange.Find
    $residualFind.ClearFormatting()
    $residualFind.MatchWildcards = $true
    $residualFind.Forward = $true
    $residualFind.Wrap = 1
    $residual = 0
    $null = $residualRange.Find.Execute('\{[!\{]@\}', $false, $false, $true, $false, $false, $true, 1, $false, '', 0)
    while ($residualRange.Find.Found) {
        $residual++
        $residualRange.Collapse(0)   # wdCollapseEnd
        $null = $residualRange.Find.Execute('\{[!\{]@\}', $false, $false, $true, $false, $false, $true, 1, $false, '', 0)
    }
    if ($residual -gt 0) {
        throw ("placeholder deletion left " + $residual + " residual {tag} occurrence(s) in the document")
    }

    # ---- export PDF (never Save the docx back) ----
    $doc.ExportAsFixedFormat($pdfPath, 17)   # 17 = wdExportFormatPDF

    if (-not (Test-Path -LiteralPath $pdfPath)) {
        throw 'PDF was not produced by ExportAsFixedFormat'
    }

    $succeeded = $true
    Write-Output ("PDF: " + $pdfPath)
    Write-Output ("JSON: " + $jsonPath)
    Write-Output ("TAGS: " + $coords.Count)
    exit 0
} catch {
    Write-Error $_
    exit 1
} finally {
    if ($null -ne $doc) {
        try { $doc.Close(0) } catch { }   # 0 = wdDoNotSaveChanges
    }
    if ($null -ne $word) {
        try { $word.Quit() } catch { }
    }
    # release COM refs so WINWORD can actually exit
    if ($null -ne $doc) { try { [void][System.Runtime.InteropServices.Marshal]::ReleaseComObject($doc) } catch { } }
    if ($null -ne $word) { try { [void][System.Runtime.InteropServices.Marshal]::ReleaseComObject($word) } catch { } }
    [GC]::Collect()
    [GC]::WaitForPendingFinalizers()
    # abnormal path: hard-kill only WINWORD processes spawned by THIS run
    if (-not $succeeded) {
        try {
            Get-Process WINWORD -ErrorAction SilentlyContinue |
                Where-Object { $preExistingWordPids -notcontains $_.Id } |
                Stop-Process -Force -ErrorAction SilentlyContinue
        } catch { }
    }
    $mutex.ReleaseMutex()
    $mutex.Dispose()
}
