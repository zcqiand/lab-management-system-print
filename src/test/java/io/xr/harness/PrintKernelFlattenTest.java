package io.xr.harness;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xr.harness.KernelLens.FieldRect;
import io.xr.harness.junit.Fn;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.openpdf.text.pdf.PdfArray;
import org.openpdf.text.pdf.PdfName;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.parser.RectCaptureHandler.Capture;

/**
 * 渲染内核·拍平与确定性测试（fn-ID: M01.F01.I02，Task 6）。
 *
 * <p>真实 105 模板直测（89 text 字段）。断言面：
 *
 * <ul>
 *   <li>拍平回归：产物反读 AcroForm 域残留 0 + /Annots widget 残留 0 + 每域值 rect±2pt 夹取恰一次 （0=漏印——Task 4 治本后须为
 *       0；2=双渲染指纹）——R11 逐域夹取法，禁朴素全文计数
 *   <li>确定性回归：同输入两次渲染字节等价（跨 JVM 进程由两次 gate 循环产物 cmp 取证）
 *   <li>钉版落位：子集字体随机 tag 等长钉死（恰 3 处，spike 定位面）+ 文件 /ID 后半 16 字节等长钉死 + CreationDate/ModDate/Producer
 *       钉版
 *   <li>逐域字号：拍平不丢 textsize（bbox 高比 = 字号比）
 * </ul>
 *
 * <p>钉版契约值（brief/spike 定位面）：等长替换，字节数严格不变（PDF xref 偏移依赖字节位置）。
 */
class PrintKernelFlattenTest {

  /** 元数据钉版目标值（kernel 内同值，测试侧独立持有防漂移双锁）。 */
  private static final String PIN_DATE = "D:20260101000000Z00'00'";

  private static final String PIN_PRODUCER = "print-kernel";
  private static final String PIN_TAG = "PRNTSC";
  private static final String PIN_ID_HEX = "00000000000000000000000000000000";

  /** 子集字体随机 tag：6 大写字母 + +NotoSerifSC（产物未压缩 dict 内，spike 定位 3 处）。 */
  private static final Pattern SUBSET_TAG = Pattern.compile("([A-Z]{6})\\+NotoSerifSC");

  private static final Pattern TRAILER_ID =
      Pattern.compile("/ID \\[<([0-9a-f]{32})><([0-9a-f]{32})>\\]");

  // —— ① 拍平回归：0 widget 残留 + 每域值 rect 夹取恰一次（漏印/双渲染防线） ——

  @Test
  @Fn({"M01.F01.I02"})
  void flattenLeavesZeroWidgetResidueAndEachValueExactlyOncePerField() throws IOException {
    byte[] template = KernelLens.templateBytes();
    List<String> names = KernelLens.textFieldNames(template);
    Map<String, FieldRect> rects = KernelLens.fieldRects(template);
    byte[] out =
        PrintKernel.renderReport(template, KernelLens.fill89(), new PrintKernel.TemplateConfig());
    try (PdfReader reader = new PdfReader(out)) {
      assertTrue(reader.getAcroFields().getAllFields().isEmpty(), "拍平后 AcroForm 域残留必须为 0");
      for (int p = 1; p <= reader.getNumberOfPages(); p++) {
        PdfArray annots = reader.getPageN(p).getAsArray(PdfName.ANNOTS);
        assertTrue(annots == null || annots.isEmpty(), "第 " + p + " 页 /Annots widget 残留必须为 0");
      }
    }
    assertEquals(89, names.size(), "资产契约面：105 模板 89 个 text 域");
    for (int i = 0; i < names.size(); i++) {
      String name = names.get(i);
      String marker = KernelLens.probe89(rects, name, i);
      assertEquals(
          1,
          KernelLens.countInRect(out, rects.get(name), marker),
          "域 " + name + " 的值「" + marker + "」rect 夹取须恰一次（0=漏印，2=双渲染）");
    }
  }

  // —— ② 确定性回归：同输入两次渲染字节等价（跨 JVM 证据=两次 gate 循环产物 cmp） ——

  @Test
  @Fn({"M01.F01.I02"})
  void determinismRegressionTwoRendersByteEqual() throws IOException {
    byte[] template = KernelLens.templateBytes();
    Map<String, PrintKernel.FieldValue> fields = KernelLens.fill89();
    byte[] out1 = PrintKernel.renderReport(template, fields, new PrintKernel.TemplateConfig());
    byte[] out2 = PrintKernel.renderReport(template, fields, new PrintKernel.TemplateConfig());
    assertArrayEquals(out1, out2, "同输入两次渲染须字节等价（子集 tag /ID /元数据全钉死）");
    // 跨 JVM 取证：产物落盘，两次 mvn test（两个 JVM 进程）产物 cmp——报告附 hash 对照
    Files.write(Path.of("target/determinism-artifact.pdf"), out1);
  }

  // —— ③ 钉版落位：子集 tag ×3 + /ID 后半 + 元数据三键 ——

  @Test
  @Fn({"M01.F01.I02"})
  void pinsLandedSubsetTagTrailerIdAndMetadata() throws IOException {
    byte[] out =
        PrintKernel.renderReport(
            KernelLens.templateBytes(), KernelLens.fill89(), new PrintKernel.TemplateConfig());
    String latin1 = new String(out, StandardCharsets.ISO_8859_1);
    Matcher m = SUBSET_TAG.matcher(latin1);
    int seen = 0;
    while (m.find()) {
      assertEquals(PIN_TAG, m.group(1), "子集字体随机 tag 必须等长钉死为 " + PIN_TAG);
      seen++;
    }
    assertEquals(3, seen, "子集 tag 落点须恰 3 处（spike 定位面）");
    Matcher id = TRAILER_ID.matcher(latin1);
    assertTrue(id.find(), "trailer /ID[<h1><h2>] 形状缺失");
    assertEquals(PIN_ID_HEX, id.group(2), "文件 /ID 后半 16 字节必须等长钉死");
    try (PdfReader reader = new PdfReader(out)) {
      Map<String, String> info = reader.getInfo();
      assertEquals(PIN_PRODUCER, info.get("Producer"), "Producer 钉版");
      assertEquals(PIN_DATE, info.get("CreationDate"), "CreationDate 钉版");
      assertEquals(PIN_DATE, info.get("ModDate"), "ModDate 钉版");
    }
  }

  // —— ④ 逐域字号在拍平产物中恢复（拍平不丢 textsize） ——

  @Test
  @Fn({"M01.F01.I02"})
  void perFieldFontSizeSurvivesFlattening() throws IOException {
    byte[] template = KernelLens.templateBytes();
    String overridden = "bgbh";
    String untouched = "wtdw";
    float origOverridden = KernelLens.daSize(template, overridden);
    float origUntouched = KernelLens.daSize(template, untouched);
    double newSize = origOverridden + 3.0;
    String marker = "字号锚";
    byte[] out =
        PrintKernel.renderReport(
            template,
            Map.of(
                overridden, PrintKernel.FieldValue.of(marker),
                untouched, PrintKernel.FieldValue.of(marker)),
            new PrintKernel.TemplateConfig(Map.of(overridden, newSize)));
    List<Capture> hitOver =
        KernelLens.findInRect(out, KernelLens.fieldRects(template).get(overridden), marker);
    List<Capture> hitUntouched =
        KernelLens.findInRect(out, KernelLens.fieldRects(template).get(untouched), marker);
    assertEquals(1, hitOver.size(), "覆写域「字号锚」夹取恰一次");
    assertEquals(1, hitUntouched.size(), "未覆写域「字号锚」夹取恰一次");
    assertEquals(newSize, hitOver.get(0).fontSize, 0.001f, "拍平产物中覆写域实际绘制字号 = cfg 覆写值");
    assertEquals(origUntouched, hitUntouched.get(0).fontSize, 0.001f, "拍平产物中未覆写域字号 = DA 自带值");
  }

  // —— ⑤ 纯 ASCII 渲染：无子集字体 → tag 落点 0 合法，不炸（其余钉照常落） ——
  // （API 不得因「无 CJK 值」抛钉版异常——Task 6 实现批补的回归锚；⑤测试体见文末
  // asciiOnlyRenderStaysDeterministicWithoutSubsetFont）

  // —— ⑥ PDF /Title = 报告编号（2026-12-02 修复批 ③）：manifest titleField → kernel → 元数据 ——

  /** 红证挂点：titleField 机制 + 确定性回归（/Title 值 = 域值本身，同输入双渲染字节等价）。 */
  private static final String TITLE_FIELD = "bgbh";

  @Test
  @Fn({"M01.F01.I02"})
  void titleFieldSetsDocumentTitleFromFieldValue() throws IOException {
    String reportNo = "BG-2026-TITLE-001";
    byte[] out =
        PrintKernel.renderReport(
            KernelLens.templateBytes(),
            Map.of(
                TITLE_FIELD,
                PrintKernel.FieldValue.of(reportNo),
                "wtdw",
                PrintKernel.FieldValue.of("X")),
            new PrintKernel.TemplateConfig(Map.of(), List.of(), TITLE_FIELD));
    try (PdfReader reader = new PdfReader(out)) {
      assertEquals(reportNo, reader.getInfo().get("Title"), "/Title 须 = titleField 指名域的值（报告编号）");
    }
  }

  @Test
  @Fn({"M01.F01.I02"})
  void noTitleFieldConfigLeavesTitleUnset() throws IOException {
    byte[] out =
        PrintKernel.renderReport(
            KernelLens.templateBytes(),
            Map.of(TITLE_FIELD, PrintKernel.FieldValue.of("X")),
            new PrintKernel.TemplateConfig());
    try (PdfReader reader = new PdfReader(out)) {
      String title = reader.getInfo().get("Title");
      assertTrue(
          title == null || title.isEmpty(), "未声明 titleField → 不设 /Title（保持现状；现值=" + title + "）");
    }
  }

  @Test
  @Fn({"M01.F01.I02"})
  void titleFieldMissingFromFieldsLeavesTitleUnset() throws IOException {
    // cfg 声明了 titleField 但 fields 不含该键 → 不设 /Title、不报错（brief 语义）
    byte[] out =
        PrintKernel.renderReport(
            KernelLens.templateBytes(),
            Map.of("wtdw", PrintKernel.FieldValue.of("X")),
            new PrintKernel.TemplateConfig(Map.of(), List.of(), TITLE_FIELD));
    try (PdfReader reader = new PdfReader(out)) {
      String title = reader.getInfo().get("Title");
      assertTrue(
          title == null || title.isEmpty(),
          "titleField 指名域不在 fields → 不设 /Title（不报错；现值=" + title + "）");
    }
  }

  @Test
  @Fn({"M01.F01.I02"})
  void renderWithTitleFieldStaysByteDeterministic() throws IOException {
    Map<String, PrintKernel.FieldValue> fields =
        Map.of(
            TITLE_FIELD,
            PrintKernel.FieldValue.of("BG-DET-001"),
            "wtdw",
            PrintKernel.FieldValue.of("X"));
    byte[] out1 =
        PrintKernel.renderReport(
            KernelLens.templateBytes(),
            fields,
            new PrintKernel.TemplateConfig(Map.of(), List.of(), TITLE_FIELD));
    byte[] out2 =
        PrintKernel.renderReport(
            KernelLens.templateBytes(),
            fields,
            new PrintKernel.TemplateConfig(Map.of(), List.of(), TITLE_FIELD));
    assertArrayEquals(out1, out2, "带 titleField 渲染两次须字节等价（/Title 值=域值，确定性面）");
  }

  // （API 不得因「无 CJK 值」抛钉版异常——Task 6 实现批补的回归锚）

  @Test
  @Fn({"M01.F01.I02"})
  void asciiOnlyRenderStaysDeterministicWithoutSubsetFont() throws IOException {
    byte[] out =
        PrintKernel.renderReport(
            KernelLens.templateBytes(),
            Map.of("bgbh", PrintKernel.FieldValue.of("X"), "wtdw", PrintKernel.FieldValue.of("Y")),
            new PrintKernel.TemplateConfig());
    assertTrue(out.length > 0, "纯 ASCII 渲染须正常出片（不得因无子集字体抛钉版异常）");
    byte[] out2 =
        PrintKernel.renderReport(
            KernelLens.templateBytes(),
            Map.of("bgbh", PrintKernel.FieldValue.of("X"), "wtdw", PrintKernel.FieldValue.of("Y")),
            new PrintKernel.TemplateConfig());
    assertArrayEquals(out, out2, "纯 ASCII 渲染两次同样字节等价（/ID 钉版不依赖子集字体）");
    try (PdfReader reader = new PdfReader(out)) {
      Map<String, String> info = reader.getInfo();
      assertEquals(PIN_PRODUCER, info.get("Producer"), "Producer 钉版照常");
      assertEquals(PIN_DATE, info.get("ModDate"), "ModDate 钉版照常");
    }
  }
}
