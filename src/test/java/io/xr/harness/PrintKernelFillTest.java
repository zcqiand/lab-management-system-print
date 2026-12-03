package io.xr.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xr.harness.junit.Fn;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.openpdf.text.Document;
import org.openpdf.text.Paragraph;
import org.openpdf.text.pdf.AcroFields;
import org.openpdf.text.pdf.PdfArray;
import org.openpdf.text.pdf.PdfDictionary;
import org.openpdf.text.pdf.PdfName;
import org.openpdf.text.pdf.PdfNumber;
import org.openpdf.text.pdf.PdfObject;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.PdfString;
import org.openpdf.text.pdf.PdfWriter;

/**
 * 渲染内核·填域阶段测试（fn-ID: M01.F01.I01，Task 5）。
 *
 * <p>真实 105 模板（classpath 资产，Task 4 产物：89 text 字段，/Annots 0 死引用） 直测——TS 内核 {@code
 * pdfReportRender.test.ts} 填域/字体意图的 JUnit 移植。断言面：
 *
 * <ul>
 *   <li>填域回归：89 值全 setField，产物反读提取「值N混排」恰一次（双渲染指纹防线）
 *   <li>逐域字号：cfg.daFontSizes 覆写落 DA；未覆写域 DA 自带字号全保留（不拍默认）
 *   <li>水平居中：q=1 落 merged dict
 *   <li>CJK 嵌入：substitution 字体 Identity-H + FontFile2 嵌入 + ToUnicode，字形可提取
 *   <li>fail-fast：未知字段键 / 无域模板 / 非法字体字节，一律 throw（禁兜底）
 * </ul>
 *
 * <p>测量面分两条线：结构断言（DA/merged dict/AP 字体）读未拍平中间态——用 kernel package-private {@code renderReport(...,
 * false)}；值提取断言走拍平产物 + KernelLens 逐域 rect 夹取（R11 正解法）。 断言前空白全归一——CJK 有断行伪象，禁朴素全文位置计数。
 */
class PrintKernelFillTest {

  private static final String TEMPLATE_RESOURCE = "/print/templates/105_混凝土抗压强度检测报告.pdf";
  private static final String FONT_RESOURCE = "/print/assets/fonts/NotoSerifSC-Regular.ttf";
  private static final Pattern TF_SIZE = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s+Tf");

  /** OpenPDF PdfName 无 Identity-H 常量——按值构造（PdfName equals 逐字节）。 */
  private static final PdfName IDENTITY_H_NAME = new PdfName("Identity-H");

  // —— 资源与探针工具 ——

  private static byte[] resource(String path) throws IOException {
    try (InputStream in = PrintKernelFillTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("缺测试资源 " + path);
      }
      return in.readAllBytes();
    }
  }

  private static byte[] templateBytes() throws IOException {
    return resource(TEMPLATE_RESOURCE);
  }

  /** 模板全部 text 域名（升序，测试内确定性）。 */
  private static List<String> textFieldNames(byte[] pdf) throws IOException {
    PdfReader reader = new PdfReader(pdf);
    try {
      return textFieldNames(reader.getAcroFields());
    } finally {
      reader.close();
    }
  }

  private static List<String> textFieldNames(AcroFields form) {
    List<String> names = new ArrayList<>();
    for (String name : form.getAllFields().keySet()) {
      if (form.getFieldType(name) == AcroFields.FIELD_TYPE_TEXT) {
        names.add(name);
      }
    }
    Collections.sort(names);
    return names;
  }

  /** 域 merged dict 的 DA 字号（建库期钉入）。 */
  private static float daFontSize(byte[] pdf, String field) throws IOException {
    PdfReader reader = new PdfReader(pdf);
    try {
      AcroFields form = reader.getAcroFields();
      AcroFields.Item item = form.getFieldItem(field);
      if (item == null || item.size() == 0) {
        throw new IllegalStateException("探针：域不存在 " + field);
      }
      PdfString da = item.getMerged(0).getAsString(PdfName.DA);
      String s = da == null ? "" : da.toString();
      Matcher m = TF_SIZE.matcher(s);
      if (!m.find()) {
        throw new IllegalStateException("探针：域 DA 无字号 " + field);
      }
      return Float.parseFloat(m.group(1));
    } finally {
      reader.close();
    }
  }

  /** 89 域全填探针值（委托 KernelLens.fill89——窄域自动降短探针，见 probe89）。 */
  private static Map<String, PrintKernel.FieldValue> fill89() throws IOException {
    return KernelLens.fill89();
  }

  /** OpenPDF getAsDict 不解引用——先 getPdfObjectRelease 解引用再 cast（探针实证）。 */
  private static PdfDictionary resolvableDict(PdfObject obj) {
    PdfObject direct = PdfReader.getPdfObjectRelease(obj);
    return direct instanceof PdfDictionary ? (PdfDictionary) direct : null;
  }

  /**
   * 「我们字体」嵌入证据：BaseFont 含 NotoSerifSC 的 Type0/Identity-H 字体，带 ToUnicode 与
   * DescendantFonts[0]/FontDescriptor/FontFile2。落点=widget AP /N /Resources /Font （OpenPDF 填域产物
   * AcroForm 无 /DR；页级 /Resources 只有模板自带子集字体，同为 Type0/Identity-H——须锚 BaseFont 名防假绿）。
   */
  private static boolean hasEmbeddedIdentityHFont(byte[] pdf) throws IOException {
    PdfReader reader = new PdfReader(pdf);
    try {
      AcroFields form = reader.getAcroFields();
      for (String name : form.getAllFields().keySet()) {
        AcroFields.Item item = form.getFieldItem(name);
        if (item == null) {
          continue;
        }
        for (int w = 0; w < item.size(); w++) {
          PdfDictionary widget = item.getWidget(w);
          PdfDictionary ap = widget.getAsDict(PdfName.AP);
          if (ap == null) {
            continue;
          }
          PdfDictionary n = resolvableDict(ap.get(new PdfName("N")));
          if (n == null) {
            continue;
          }
          PdfDictionary resources = resolvableDict(n.get(PdfName.RESOURCES));
          PdfDictionary fonts = resources == null ? null : resources.getAsDict(PdfName.FONT);
          if (fonts == null) {
            continue;
          }
          for (PdfName key : fonts.getKeys()) {
            PdfDictionary font = resolvableDict(fonts.get(key));
            if (font == null) {
              continue;
            }
            if (!PdfName.TYPE0.equals(font.getAsName(PdfName.SUBTYPE))) {
              continue;
            }
            if (!IDENTITY_H_NAME.equals(font.getAsName(PdfName.ENCODING))) {
              continue;
            }
            if (!font.contains(PdfName.TOUNICODE)) {
              continue;
            }
            PdfArray descendants = font.getAsArray(PdfName.DESCENDANTFONTS);
            if (descendants == null || descendants.isEmpty()) {
              continue;
            }
            PdfDictionary child = resolvableDict(descendants.getPdfObject(0));
            if (child == null) {
              continue;
            }
            PdfDictionary descriptor = child.getAsDict(PdfName.FONTDESCRIPTOR);
            PdfName baseFont = font.getAsName(PdfName.BASEFONT);
            boolean ourFont = baseFont != null && baseFont.toString().contains("NotoSerifSC");
            if (descriptor != null && descriptor.contains(PdfName.FONTFILE2) && ourFont) {
              return true;
            }
          }
        }
      }
      return false;
    } finally {
      reader.close();
    }
  }

  // —— ① 填域回归：89 值全 setField，逐域 rect 夹取恰一次（双渲染指纹防线，R11 正解法） ——

  @Test
  @Fn({"M01.F01.I01"})
  void fillAll89FieldsValueExtractedExactlyOnce() throws IOException {
    byte[] template = templateBytes();
    List<String> names = textFieldNames(template);
    assertEquals(89, names.size(), "资产契约面：105 模板 89 个 text 域");
    byte[] out =
        PrintKernel.renderReport(template, KernelLens.fill89(), new PrintKernel.TemplateConfig());
    Map<String, KernelLens.FieldRect> rects = KernelLens.fieldRects(template);
    for (int i = 0; i < names.size(); i++) {
      String name = names.get(i);
      String marker = KernelLens.probe89(rects, name, i);
      assertEquals(
          1,
          KernelLens.countInRect(out, rects.get(name), marker),
          "域 " + name + " 的值「" + marker + "」rect 夹取须恰一次（0=漏印，2=双渲染）");
    }
  }

  // —— ② 逐域字号：DA 自带全保留（不拍默认），cfg 覆写按域生效 ——

  @Test
  @Fn({"M01.F01.I01"})
  void daFontSizesPreservedWhenNoOverride() throws IOException {
    byte[] template = templateBytes();
    String probe = "bgbh";
    float original = daFontSize(template, probe);
    assertTrue(original > 0, "探针前置：模板 DA 自带字号存在");
    byte[] out =
        PrintKernel.renderReport(
            template,
            Map.of(probe, PrintKernel.FieldValue.of("X"), "jzdw", PrintKernel.FieldValue.of("Y")),
            new PrintKernel.TemplateConfig(),
            false);
    assertEquals(original, daFontSize(out, probe), 0.001f, "未覆写域 DA 字号原样保留");
  }

  @Test
  @Fn({"M01.F01.I01"})
  void daFontSizesOverrideAppliesPerField() throws IOException {
    byte[] template = templateBytes();
    String overridden = "bgbh";
    String untouched = "wtdw";
    float original = daFontSize(template, overridden);
    double newSize = original + 3.0;
    byte[] out =
        PrintKernel.renderReport(
            template,
            Map.of(
                overridden, PrintKernel.FieldValue.of("X"),
                untouched, PrintKernel.FieldValue.of("Y")),
            new PrintKernel.TemplateConfig(Map.of(overridden, newSize)),
            false);
    assertEquals(newSize, daFontSize(out, overridden), 0.001f, "覆写域字号按 cfg 生效");
    assertEquals(daFontSize(template, untouched), daFontSize(out, untouched), 0.001f, "未覆写域不受影响");
  }

  // —— ③ 对齐语义（轮 2 翻案）：仅 pageCenterTags（jgmc/bgmc，nextjs PAGE_CENTER_TAGS 逐字）页心居中，其余 87 域左对齐 ——

  /** 页心居中名单（nextjs pdfReportRender.ts PAGE_CENTER_TAGS 逐字拷贝，2026-11-30 用户认可形态）。 */
  private static final List<String> PAGE_CENTER_TAGS = List.of("jgmc", "bgmc");

  @Test
  @Fn({"M01.F01.I01"})
  void horizontalCenteringQOnlyForPageCenterTags() throws IOException {
    byte[] template = templateBytes();
    byte[] out =
        PrintKernel.renderReport(
            template, fill89(), new PrintKernel.TemplateConfig(Map.of(), PAGE_CENTER_TAGS), false);
    PdfReader reader = new PdfReader(out);
    try {
      AcroFields form = reader.getAcroFields();
      for (String name : textFieldNames(template)) {
        PdfNumber q = form.getFieldItem(name).getMerged(0).getAsNumber(PdfName.Q);
        if (PAGE_CENTER_TAGS.contains(name)) {
          assertNotNull(q, "页心域 " + name + " 的 /Q 缺失");
          assertEquals(1, q.intValue(), "页心域 " + name + " 未居中（q=1）");
        } else {
          assertNull(q, "非页心域 " + name + " 不得写 /Q（须回落模板默认左对齐）");
        }
      }
    } finally {
      reader.close();
    }
  }

  /**
   * 对齐 AP 语义断言（轮 2 + R25 收紧）：① pageCenterTags 两域行中心 = 页宽中心 ±0.5pt（nextjs 语义=Rect 横向归一化整页宽带
   * [0,pageW] 后居中——轴是页心，不是各自 rect 中心；轮 1 rect 中心居中把 值12(jgmc) 推到页右侧，目检红二实锤；R25 2026-12-02
   * 终验裁定「真页心」， CenterProbe 真路径 fitz 实测 101/105 两域 off=0.00pt，容差自 ±2pt 收紧至 ±0.5pt 钉死裁定）； ② 其余 87
   * 域左对齐：值文本 x0 ≈ rect x0 + 内边距（容差覆盖 OpenPDF 左对齐起画 margin）。
   *
   * <p>指纹防线（承轮 1）：dict 回读是假绿面，断言全走拍平产物透镜几何。
   */
  @Test
  @Fn({"M01.F01.I01"})
  void pageCenterTagsCenterOnPageAxisOthersStayLeft() throws IOException {
    byte[] template = templateBytes();
    List<String> names = textFieldNames(template);
    Map<String, KernelLens.FieldRect> rects = KernelLens.fieldRects(template);
    Map<String, PrintKernel.FieldValue> fills = KernelLens.fill89();
    byte[] out =
        PrintKernel.renderReport(
            template, fills, new PrintKernel.TemplateConfig(Map.of(), PAGE_CENTER_TAGS));
    assertEquals(89, names.size(), "资产契约面：105 模板 89 个 text 域");
    float pageW = pageWidth(template);
    // ① 页心轴：jgmc/bgmc（夹取带用归一化后的整页宽带盒，y 承模板 rect）
    for (String tag : PAGE_CENTER_TAGS) {
      KernelLens.FieldRect r = rects.get(tag);
      KernelLens.FieldRect band = new KernelLens.FieldRect(r.page(), 0f, r.y0(), pageW, r.y1());
      float[] ext = KernelLens.extentInRect(out, band, fillText(fills, tag));
      assertTrue(ext[0] <= ext[1], "页心域 " + tag + " 的值未被透镜捕获");
      double textCenter = (ext[0] + ext[1]) / 2.0;
      assertEquals(pageW / 2.0, textCenter, 0.5, "页心域 " + tag + " 行中心须真页心（轴=页心，R25 终验裁定）");
    }
    // ② 其余 87 域左对齐
    for (int i = 0; i < names.size(); i++) {
      String name = names.get(i);
      if (PAGE_CENTER_TAGS.contains(name)) {
        continue;
      }
      KernelLens.FieldRect rect = rects.get(name);
      float[] ext = KernelLens.extentInRect(out, rect, KernelLens.probe89(rects, name, i));
      assertTrue(ext[0] <= ext[1], "域 " + name + " 的值未被透镜捕获（rect 夹取 0 命中）");
      assertTrue(
          Math.abs(ext[0] - rect.x0()) <= 4.0,
          "域 " + name + " 值文本 x0 " + ext[0] + " 偏离 rect 左缘 " + rect.x0() + "（须左对齐=模板默认；居中外溢指纹）");
    }
  }

  /** 页宽（user space pt；105 两页同宽）。 */
  private static float pageWidth(byte[] pdf) throws IOException {
    PdfReader reader = new PdfReader(pdf);
    try {
      return reader.getPageSize(1).getWidth();
    } finally {
      reader.close();
    }
  }

  /**
   * R25 真页心端到端钉（2026-12-02 终验裁定）：走真实 manifest 装载（{@link
   * TemplateRegistry#loadTemplatesFromClasspath}）取 pageCenterTags/titleField——与 PrintController 生产
   * 接线同构——渲染后拍平产物透镜量两域行中心，须 ±0.5pt 真页心。 防线对象=manifest 名单接进内核的整条链（名单断链/传空清单即红）。
   *
   * <p>指纹：KernelFillProbe 型探针渲染传空 pageCenterTags（保 rect 夹取审计语义），其产物两行偏右是探针形状，不是内核形状。
   */
  @Test
  @Fn({"M01.F01.I01"})
  void manifestPageCenterTagsTrueCenterViaRealRegistryPath() throws Exception {
    TemplateRegistry registry = TemplateRegistry.loadTemplatesFromClasspath();
    List<String> tags = registry.pageCenterTags("105");
    assertEquals(List.of("jgmc", "bgmc"), tags, "105 manifest 页心名单");
    byte[] tpl = registry.get("105").orElseThrow().templateBytes();
    Map<String, KernelLens.FieldRect> rects = KernelLens.fieldRects(tpl);
    Map<String, PrintKernel.FieldValue> fills = KernelLens.fill89();
    byte[] out =
        PrintKernel.renderReport(
            tpl, fills, new PrintKernel.TemplateConfig(Map.of(), tags, registry.titleField("105")));
    float pageW = pageWidth(tpl);
    for (String tag : tags) {
      KernelLens.FieldRect r = rects.get(tag);
      KernelLens.FieldRect band = new KernelLens.FieldRect(r.page(), 0f, r.y0(), pageW, r.y1());
      float[] ext = KernelLens.extentInRect(out, band, fillText(fills, tag));
      assertTrue(ext[0] <= ext[1], "页心域 " + tag + " 的值未被透镜捕获");
      double off = Math.abs((ext[0] + ext[1]) / 2.0 - pageW / 2.0);
      assertTrue(off <= 0.5, tag + " 真页心偏差 " + off + "pt 超容差（R25 终验裁定）");
    }
  }

  @Test
  @Fn({"M01.F01.I01"})
  void unknownPageCenterTagFailsFast() {
    Exception ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                PrintKernel.renderReport(
                    templateBytes(),
                    Map.of("bgbh", PrintKernel.FieldValue.of("X")),
                    new PrintKernel.TemplateConfig(Map.of(), List.of("no_such_tag"))));
    assertTrue(ex.getMessage().contains("no_such_tag"), "报错须点名不存在的页心域");
  }

  // —— ④ CJK 嵌入：Identity-H 子集字体 + ToUnicode，字形可提取 ——

  @Test
  @Fn({"M01.F01.I01"})
  void cjkIdentityHSubsetEmbeddedAndGlyphsExtractable() throws IOException {
    String cjk1 = "混凝土C30";
    String cjk2 = "质检部";
    Map<String, PrintKernel.FieldValue> fields =
        Map.of(
            "gcmc", PrintKernel.FieldValue.of(cjk1),
            "sylr", PrintKernel.FieldValue.of(cjk2));
    byte[] unflattened =
        PrintKernel.renderReport(templateBytes(), fields, new PrintKernel.TemplateConfig(), false);
    assertTrue(
        hasEmbeddedIdentityHFont(unflattened),
        "产物缺我们字体（BaseFont 含 NotoSerifSC）的 Type0/Identity-H/ToUnicode/FontFile2 嵌入");
    // 字形可提取：拍平产物逐域 rect 夹取（ToUnicode 断裂指纹防线；R11 正解法）
    byte[] flat =
        PrintKernel.renderReport(templateBytes(), fields, new PrintKernel.TemplateConfig());
    Map<String, KernelLens.FieldRect> rects = KernelLens.fieldRects(templateBytes());
    assertEquals(
        1,
        KernelLens.countInRect(flat, rects.get("gcmc"), cjk1),
        "CJK 值「混凝土C30」不可提取（ToUnicode 断裂指纹）");
    assertEquals(
        1, KernelLens.countInRect(flat, rects.get("sylr"), cjk2), "CJK 值「质检部」不可提取（ToUnicode 断裂指纹）");
  }

  // —— ⑤ 值字号：模板 boilerplate DA 众数档取代为内核默认 9pt（比标签实测 10.45 小半档），刻意分档保留 ——

  /**
   * 值字号断言（2026-12-01 目检字号红：值比模板标签大一号，用户令调小）。
   *
   * <p>模板实测（PyMuPDF span size / DA 探针）：静态标签 10.45pt；text 域 DA 分布 68×10.5（boilerplate
   * 众数档，与标签同档即目检红人群）、19×9.0、1×12（jgmc）、1×16（bgmc）。内核钉定：默认 9pt（比 10.45 小半档） 作用于 DA 缺省/0 域 ∪ 模板 DA
   * 众数档域（取代 boilerplate）；非众数刻意 DA（12/16）保留；TemplateConfig.daFontSizes 逐域覆盖最优先（R8 形状不动）。断言面=拍平产物透镜
   * span size（渲染语义，非 dict 假绿）。
   *
   * <p><b>红→绿证据</b>：初版抽查域误取 bgbh——DA 探针实锤 bgbh 属 19 个 DA=9.0 域（本就在目标字号）， 测试首跑即绿=无效红样本；换
   * p0_cxrq/p1_dbz（DA10.5 众数档真红人群）后取红。
   */
  @Test
  @Fn({"M01.F01.I01"})
  void valuesRenderAtPinnedDefaultFontSize() throws IOException {
    byte[] template = templateBytes();
    Map<String, PrintKernel.FieldValue> fills = KernelLens.fill89();
    Map<String, KernelLens.FieldRect> rects = KernelLens.fieldRects(template);
    // 代表域抽查：p0_cxrq=众数档 10.5（→9）、bgmc=16/jgmc=12（刻意大字号保留）、wtdw=cfg 覆盖
    byte[] out = PrintKernel.renderReport(template, fills, new PrintKernel.TemplateConfig());
    assertEquals(
        9.0f,
        KernelLens.sizeInRect(out, rects.get("p0_cxrq"), fillText(fills, "p0_cxrq")),
        "众数档域（DA10.5）值字号须钉 9pt（标签实测 10.45 小半档）");
    assertEquals(
        9.0f,
        KernelLens.sizeInRect(out, rects.get("p1_dbz"), fillText(fills, "p1_dbz")),
        "众数档域（DA10.5）值字号须钉 9pt（第二抽查域）");
    assertEquals(
        16.0f,
        KernelLens.sizeInRect(out, rects.get("bgmc"), fillText(fills, "bgmc")),
        "刻意大字号域（DA16）保留不缩");
    assertEquals(
        12.0f,
        KernelLens.sizeInRect(out, rects.get("jgmc"), fillText(fills, "jgmc")),
        "刻意大字号域（DA12）保留不缩");
    // cfg 覆盖按实渲染生效（R8 语义不动）
    Map<String, PrintKernel.FieldValue> overrideFields =
        Map.of("wtdw", PrintKernel.FieldValue.of("覆盖值锚"));
    byte[] overridden =
        PrintKernel.renderReport(
            template, overrideFields, new PrintKernel.TemplateConfig(Map.of("wtdw", 11.0)));
    assertEquals(
        11.0f,
        KernelLens.sizeInRect(overridden, rects.get("wtdw"), "覆盖值锚"),
        "cfg.daFontSizes 逐域覆盖按实渲染生效");
  }

  /** fill89 表里指定域的探针值字面。 */
  private static String fillText(Map<String, PrintKernel.FieldValue> fills, String name) {
    return ((PrintKernel.FieldValue.TextValue) fills.get(name)).value();
  }

  // —— ⑥ 值超宽自动换行（2026-12-02 修复批 ②）：按值超宽判定设 multiline（/Ff bit13）——
  //
  // spike 结论（_work/fix-batch-2026-12-02/spike-multiline/）：OpenPDF 3.0.6 对 /Ff bit13=4096 的
  // text 域，setField 自动生成按 rect 宽折行的 AP 流；/Ff 须 widget dict + merged 快照双写
  // （merged-only 在 setField 后快照重建即丢标志，widget-only 对外观生成无效——/Q 双写指纹同款）。

  /**
   * 超宽探针值（50 字，9pt 值宽 450pt，最窄域 p0_lq rect 宽 30.75pt，超宽比 ≈15×）。 用「曦鑫淼焱壹」罕见字循环——字体面 NotoSerifSC
   * 实测全覆盖（宽度 0 = 缺字，装机探针已验），且不出现在模板静态文本， 段筛选「compact ⊆ 值」判据不会误收邻域静态段（常见字版本实锤误收 x1=585.68 伪段）。
   */
  private static final String OVERWIDE_VALUE = "曦鑫淼焱壹曦鑫淼焱壹曦鑫淼焱壹曦鑫淼焱壹曦鑫淼焱壹曦鑫淼焱壹曦鑫淼焱壹曦鑫淼焱壹曦鑫淼焱壹曦鑫淼焱壹";

  @Test
  @Fn({"M01.F01.I01"})
  void overwideValueFlagsMultilineDictMergedDoubleWrite() throws IOException {
    byte[] template = templateBytes();
    byte[] out =
        PrintKernel.renderReport(
            template,
            Map.of("p0_lq", PrintKernel.FieldValue.of(OVERWIDE_VALUE)),
            new PrintKernel.TemplateConfig(),
            false);
    PdfReader reader = new PdfReader(out);
    try {
      AcroFields.Item item = reader.getAcroFields().getFieldItem("p0_lq");
      assertNotNull(item, "探针前置：域存在");
      PdfNumber mergedFf = item.getMerged(0).getAsNumber(PdfName.FF);
      PdfNumber widgetFf = item.getWidget(0).getAsNumber(PdfName.FF);
      assertNotNull(mergedFf, "超宽值须设 /Ff（merged 快照面）");
      assertEquals(4096, mergedFf.intValue(), "超宽值须设 multiline（/Ff bit13=4096，merged）");
      assertNotNull(widgetFf, "超宽值须设 /Ff（widget dict 面——merged-only 在 setField 后丢失）");
      assertEquals(4096, widgetFf.intValue(), "超宽值须设 multiline（/Ff bit13=4096，widget dict）");
    } finally {
      reader.close();
    }
  }

  @Test
  @Fn({"M01.F01.I01"})
  void overwideValueWrapsWithinRectWithoutOverflow() throws IOException {
    byte[] template = templateBytes();
    KernelLens.FieldRect rect = KernelLens.fieldRects(template).get("p0_lq");
    // 前置自证：9pt 值宽确超 rect 宽（超宽判定面真值，防测试域选错假红）
    byte[] fontBytes = resource(FONT_RESOURCE);
    org.openpdf.text.pdf.BaseFont cjk =
        org.openpdf.text.pdf.BaseFont.createFont(
            FONT_KEY_PLACEHOLDER,
            org.openpdf.text.pdf.BaseFont.IDENTITY_H,
            org.openpdf.text.pdf.BaseFont.EMBEDDED,
            false,
            fontBytes,
            null);
    float valueWidth = cjk.getWidthPoint(OVERWIDE_VALUE, 9.0f);
    assertTrue(
        valueWidth > (rect.x1() - rect.x0()),
        "探针前置：值宽 " + valueWidth + " 须超 rect 宽 " + (rect.x1() - rect.x0()));

    byte[] out =
        PrintKernel.renderReport(
            template,
            Map.of("p0_lq", PrintKernel.FieldValue.of(OVERWIDE_VALUE)),
            new PrintKernel.TemplateConfig());
    // 拍平产物透镜：值段（行起点落在 rect x 带内 + 内容属值探针）按基线分组——换行存在（≥2 独立基线）
    // 且全部段完整落在 rect x 带内（不出格）。行起点判据排除邻域静态标签（跨带横穿的段起点在带外）。
    java.util.TreeSet<Float> baselines = new java.util.TreeSet<>();
    int valueSegments = 0;
    float maxX1 = -Float.MAX_VALUE;
    try (PdfReader reader = new PdfReader(out)) {
      for (int p = 1; p <= reader.getNumberOfPages(); p++) {
        for (org.openpdf.text.pdf.parser.RectCaptureHandler.Capture c :
            org.openpdf.text.pdf.parser.RectCaptureHandler.capturePage(reader, p)) {
          boolean lineStartsInBand =
              c.x0 >= rect.x0() - 2f
                  && c.x0 <= rect.x1() + 2f
                  && c.baseline >= rect.y0() - 2f
                  && c.baseline <= rect.y1() + 2f;
          if (!lineStartsInBand) {
            continue;
          }
          String s = c.text.replaceAll("\\s+", "");
          if (s.isEmpty() || !OVERWIDE_VALUE.contains(s)) {
            continue;
          }
          valueSegments++;
          baselines.add(Math.round(c.baseline * 10f) / 10f);
          maxX1 = Math.max(maxX1, c.x1);
        }
      }
    }
    assertTrue(valueSegments > 0, "值段未被透镜捕获（rect 带内 0 命中）");
    assertTrue(baselines.size() >= 2, "超宽值须换行（独立基线数 " + baselines.size() + " < 2）");
    assertTrue(
        maxX1 <= rect.x1() + 2f,
        "超宽值折行后须不出格：最右段 x1 " + maxX1 + " > rect 右缘 " + rect.x1() + " +2pt");
  }

  /**
   * multiline 折行块垂直居中（2026-12-03 用户令）：OpenPDF multiline 外观天生顶锚（TextField multiline 分支
   * h=boxH−extraMarginTop、首基线=offsetX+h−BBOXURY → 折行块钉在盒顶），目检红：样品牌号/工程部位/日期/
   * 养护条件等折行域全部内容居上、下方大片空白。内核对 multiline 域 setField 前设 extraMarginTop=dy=（rectH−块高）/2 把外观整体下移
   * dy（块高与折行判定同模型：wrappedLineCount×fs×AWT_ASCENT）；单行域零触碰（extraMarginTop 用后即复位）。断言：折行块墨迹顶隙≈底隙（±3pt，容
   * leading 因子 AWT_ASCENT vs OpenPDF BBOXURY−BBOXLLY 的 ~1pt 因子差）。
   */
  @Test
  @Fn({"M01.F01.I01"})
  void overwideMultilineValueVerticallyCenteredInTallRect() throws IOException {
    byte[] template = templateBytes();
    KernelLens.FieldRect rect = KernelLens.fieldRects(template).get("p0_lq");
    byte[] fontBytes = resource(FONT_RESOURCE);
    org.openpdf.text.pdf.BaseFont cjk =
        org.openpdf.text.pdf.BaseFont.createFont(
            FONT_KEY_PLACEHOLDER,
            org.openpdf.text.pdf.BaseFont.IDENTITY_H,
            org.openpdf.text.pdf.BaseFont.EMBEDDED,
            false,
            fontBytes,
            null);
    // 探针值=恰好折 2 行（截图实况人群：日期/养护条件折两行，块高 2×9×1.151≈20.7 ≪ 盒高
    // 62.1，顶锚空隙大）。50 字 OVERWIDE_VALUE 会被 R23 缩到块高≈盒高（dy≈0 无居中空间），
    // 不是本断言人群。
    int perLine =
        (int) Math.floor(((rect.x1() - rect.x0()) - PrintKernel.MULTILINE_WIDTH_MARGIN_PT) / 9.0f);
    assertTrue(perLine >= 1, "探针前置：p0_lq 单行容量 " + perLine + " 字，须 ≥1");
    String twoLineValue = "甲".repeat(perLine + 1);
    float valueWidth = cjk.getWidthPoint(twoLineValue, 9.0f);
    assertTrue(
        valueWidth > (rect.x1() - rect.x0()) - PrintKernel.MULTILINE_WIDTH_MARGIN_PT,
        "探针前置：值宽 " + valueWidth + " 须超折行宽");

    float[] pos = {1f, rect.x0(), rect.y0(), rect.x1(), rect.y1()};
    float fs = PrintKernel.fitFontSize(cjk, twoLineValue, 9.0f, pos);
    int lines =
        PrintKernel.wrappedLineCount(
            cjk, twoLineValue, (rect.x1() - rect.x0()) - PrintKernel.MULTILINE_WIDTH_MARGIN_PT, fs);
    assertTrue(lines == 2, "探针前置：值须恰折 2 行（实折 " + lines + " 行，fs=" + fs + "）");
    float leadingFactor = cjk.getFontDescriptor(org.openpdf.text.pdf.BaseFont.AWT_ASCENT, 1);
    float bboxUry = cjk.getFontDescriptor(org.openpdf.text.pdf.BaseFont.BBOXURY, 1);
    float bboxLly = cjk.getFontDescriptor(org.openpdf.text.pdf.BaseFont.BBOXLLY, 1);

    byte[] out =
        PrintKernel.renderReport(
            template,
            Map.of("p0_lq", PrintKernel.FieldValue.of(twoLineValue)),
            new PrintKernel.TemplateConfig());
    java.util.TreeSet<Float> baselines = new java.util.TreeSet<>();
    int valueSegments = 0;
    try (PdfReader reader = new PdfReader(out)) {
      for (int p = 1; p <= reader.getNumberOfPages(); p++) {
        for (org.openpdf.text.pdf.parser.RectCaptureHandler.Capture c :
            org.openpdf.text.pdf.parser.RectCaptureHandler.capturePage(reader, p)) {
          boolean lineStartsInBand =
              c.x0 >= rect.x0() - 2f
                  && c.x0 <= rect.x1() + 2f
                  && c.baseline >= rect.y0() - 2f
                  && c.baseline <= rect.y1() + 2f;
          if (!lineStartsInBand) {
            continue;
          }
          String s = c.text.replaceAll("\\s+", "");
          if (s.isEmpty() || !twoLineValue.contains(s)) {
            continue;
          }
          valueSegments++;
          baselines.add(c.baseline);
        }
      }
    }
    assertTrue(valueSegments > 0, "值段未被透镜捕获（rect 带内 0 命中）");
    assertTrue(baselines.size() >= 2, "前置：超宽值须换行（独立基线数 " + baselines.size() + " < 2）");
    float topInkGap = rect.y1() - (baselines.last() + fs * bboxUry);
    float bottomInkGap = (baselines.first() + fs * bboxLly) - rect.y0();
    assertTrue(
        Math.abs(topInkGap - bottomInkGap) <= 3f,
        "折行块须垂直居中：墨迹顶隙 "
            + topInkGap
            + "pt vs 底隙 "
            + bottomInkGap
            + "pt（fs="
            + fs
            + " 行数="
            + lines
            + " 块高="
            + lines * fs * leadingFactor
            + " rectH="
            + (rect.y1() - rect.y0())
            + "）");
  }

  @Test
  @Fn({"M01.F01.I01"})
  void shortValueLeavesFieldFlagsUntouched() throws IOException {
    byte[] template = templateBytes();
    Map<String, Float> templateFf = templateFieldFlags(template);
    // 全域填单字符「X」（9pt ≈6.7pt 宽，最窄域 30.75pt 也装得下）——不超宽 → 无一域设 /Ff。
    // 注：fill89 探针「值N混排」对最窄几域本身就是超宽值（修复批 ② 语义：超宽即折行），
    // 故「短值零触碰」面用真短值验，不用 fill89。
    Map<String, PrintKernel.FieldValue> fills = new java.util.TreeMap<>();
    for (String name : textFieldNames(template)) {
      fills.put(name, PrintKernel.FieldValue.of("X"));
    }
    byte[] out = PrintKernel.renderReport(template, fills, new PrintKernel.TemplateConfig(), false);
    Map<String, Float> renderedFf = templateFieldFlags(out);
    assertEquals(templateFf, renderedFf, "短值（不超宽）不得触碰任何域的 /Ff——零字节影响（字节等价确定性测试的前提）");
  }

  /** 全部 text 域的 /Ff（merged 面；缺 → null）。模板基线 vs 渲染产物对照用。 */
  private static Map<String, Float> templateFieldFlags(byte[] pdf) throws IOException {
    Map<String, Float> flags = new java.util.TreeMap<>();
    PdfReader reader = new PdfReader(pdf);
    try {
      AcroFields form = reader.getAcroFields();
      for (String name : textFieldNames(form)) {
        AcroFields.Item item = form.getFieldItem(name);
        PdfNumber ff = item == null ? null : item.getMerged(0).getAsNumber(PdfName.FF);
        flags.put(name, ff == null ? null : Float.valueOf(ff.floatValue()));
      }
    } finally {
      reader.close();
    }
    return flags;
  }

  // —— ⑦ 窄域字号步进缩减（2026-12-02 修复批 ④，控制器裁定 R23）——
  //
  // 窄域超长值：从生效字号起 0.5pt 步进向下缩，floor=6.0pt；缩到 floor 仍容不下才接受
  // OpenPDF 外观垂直裁剪（现状行为）。理由：检测报告值必须可见，缩字号是 PDF 表单标准
  // 行为；超出 widget 高扩行会叠邻行更不可取。收偿挂账⑧折行钉值完整性断言。

  /**
   * floor 行为钉：50 字超长值（9pt 恒装不下，任意可用字号都装不下）字号步进须止于 6.0pt—— floor 以下不再缩，接受外观垂直裁剪。DA 面（未拍平）断言，落点=step
   * 期 setFieldProperty。
   */
  @Test
  @Fn({"M01.F01.I01"})
  void overwideNarrowValueShrinksToFloorFontSize() throws IOException {
    byte[] template = templateBytes();
    byte[] out =
        PrintKernel.renderReport(
            template,
            Map.of("p0_lq", PrintKernel.FieldValue.of(OVERWIDE_VALUE)),
            new PrintKernel.TemplateConfig(),
            false);
    assertEquals(6.0f, daFontSize(out, "p0_lq"), "R23 floor：窄域超长值字号步进须止于 6.0pt（DA 面）");
  }

  /**
   * 值完整性断言（挂账⑧收偿）：28 罕见字（5 字族循环，{@link #OVERWIDE_VALUE} 同族——字体 实测全覆盖、不出现在模板静态文本）。p1_dbz（rect
   * 45.6×62.1pt）：9pt 下折 7 行、盒高只容 6 行（现状=第 7 行 4 字被裁，实装探针在案：9pt 容量=6 行，leading=fs×AWT_ASCENT 1.151）；
   * R23 步进后须全 28 字可见（rect 夹取逐字计数守恒：曦/鑫/淼 各 6 次、焱/壹 各 5 次）且字号 确有步进（<9pt）、floor 未破（≥6.0pt）。
   */
  @Test
  @Fn({"M01.F01.I01"})
  void overwideValueShrinkKeepsAllCharsVisibleAndConserved() throws IOException {
    byte[] template = templateBytes();
    KernelLens.FieldRect rect = KernelLens.fieldRects(template).get("p1_dbz");
    String value = "曦鑫淼焱壹".repeat(5) + "曦鑫淼";
    byte[] out =
        PrintKernel.renderReport(
            template,
            Map.of("p1_dbz", PrintKernel.FieldValue.of(value)),
            new PrintKernel.TemplateConfig());
    assertEquals(6, KernelLens.countInRect(out, rect, "曦"), "曦 须全可见（6 次）");
    assertEquals(6, KernelLens.countInRect(out, rect, "鑫"), "鑫 须全可见（6 次）");
    assertEquals(6, KernelLens.countInRect(out, rect, "淼"), "淼 须全可见（6 次）");
    assertEquals(5, KernelLens.countInRect(out, rect, "焱"), "焱 须全可见（5 次）");
    assertEquals(5, KernelLens.countInRect(out, rect, "壹"), "壹 须全可见（5 次）");
    float size = KernelLens.sizeInRect(out, rect, "曦鑫");
    assertTrue(size >= 6.0f && size < 8.99f, "字号须步进（<9pt，实得 " + size + "）且不破 floor（≥6.0pt）");
  }

  private static final String FONT_KEY_PLACEHOLDER = "NotoSerifSC-Regular.ttf";

  // —— 值类型：Number / List 收敛 ——

  @Test
  @Fn({"M01.F01.I01"})
  void numberAndListValuesConvertToString() throws IOException {
    byte[] out =
        PrintKernel.renderReport(
            templateBytes(),
            Map.of(
                "sgdw", PrintKernel.FieldValue.of(42.5),
                "jzdw",
                    PrintKernel.FieldValue.ofList(
                        List.of(
                            PrintKernel.FieldValue.of("line-a"),
                            PrintKernel.FieldValue.of("line-b")))),
            new PrintKernel.TemplateConfig(),
            false);
    PdfReader reader = new PdfReader(out);
    try {
      AcroFields form = reader.getAcroFields();
      assertEquals("42.5", form.getField("sgdw"));
      assertEquals("line-a\nline-b", form.getField("jzdw"));
    } finally {
      reader.close();
    }
  }

  // —— fail-fast：未知字段键 / 无域模板 / 非法字体字节（禁兜底） ——

  @Test
  @Fn({"M01.F01.I01"})
  void unknownFieldKeyFailsFast() {
    Exception ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                PrintKernel.renderReport(
                    templateBytes(),
                    Map.of("no_such_field", PrintKernel.FieldValue.of("X")),
                    new PrintKernel.TemplateConfig()));
    assertTrue(ex.getMessage().contains("no_such_field"), "报错须点名缺失字段");
  }

  @Test
  @Fn({"M01.F01.I01"})
  void templateWithoutAcroFormFailsFast() throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    Document doc = new Document();
    PdfWriter.getInstance(doc, bos);
    doc.open();
    doc.add(new Paragraph("probe"));
    doc.close();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            PrintKernel.renderReport(
                bos.toByteArray(),
                Map.of("a", PrintKernel.FieldValue.of("X")),
                new PrintKernel.TemplateConfig()),
        "无 AcroForm 域的模板不许出厂");
  }

  @Test
  @Fn({"M01.F01.I01"})
  void invalidFontBytesFailFast() {
    assertThrows(
        Exception.class,
        () ->
            PrintKernel.renderReport(
                templateBytes(),
                Map.of("bgbh", PrintKernel.FieldValue.of("X")),
                new PrintKernel.TemplateConfig(),
                "not-a-font".getBytes(StandardCharsets.US_ASCII)));
  }
}
