package io.xr.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.util.TreeMap;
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
import org.openpdf.text.pdf.PdfStamper;
import org.openpdf.text.pdf.PdfString;
import org.openpdf.text.pdf.PdfWriter;
import org.openpdf.text.pdf.parser.PdfTextExtractor;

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
 * <p>值文本活在 widget 外观流（AP）里，PdfTextExtractor 只走页面内容流——测试内先拍平 副本作读取透镜再提取（拍平归 Task
 * 6，此处仅测量透镜非内核特性）；断言前空白全归一—— 有断行伪象，禁朴素全文位置计数（R11 同源纪律）。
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

  /** 全页文本提取（先拍平副本作读取透镜——值文本在 AP 外观流），空白全归一（断行伪象防线）。 */
  private static String squashedText(byte[] pdf) throws IOException {
    // Flatten a throwaway copy first: filled values live in widget appearance
    // streams (AP), which PdfTextExtractor never reads. Flattening is Task 6
    // kernel work, but here it is only a reading lens, not a kernel feature.
    PdfReader lensReader = new PdfReader(pdf);
    ByteArrayOutputStream lensOut = new ByteArrayOutputStream();
    PdfStamper lensStamper = new PdfStamper(lensReader, lensOut);
    lensStamper.setFormFlattening(true);
    lensStamper.close();
    lensReader.close();
    PdfReader reader = new PdfReader(lensOut.toByteArray());
    try {
      PdfTextExtractor extractor = new PdfTextExtractor(reader);
      StringBuilder sb = new StringBuilder();
      for (int page = 1; page <= reader.getNumberOfPages(); page++) {
        sb.append(extractor.getTextFromPage(page));
      }
      return sb.toString().replaceAll("\\s+", "");
    } finally {
      reader.close();
    }
  }

  private static int count(String hay, String needle) {
    int n = 0;
    int i = 0;
    while ((i = hay.indexOf(needle, i)) >= 0) {
      n++;
      i += needle.length();
    }
    return n;
  }

  /** 89 域全填「值N混排」（N=索引；混排探针字面全模板唯一）。 */
  private static Map<String, PrintKernel.FieldValue> fill89() throws IOException {
    List<String> names = textFieldNames(templateBytes());
    Map<String, PrintKernel.FieldValue> fields = new TreeMap<>();
    for (int i = 0; i < names.size(); i++) {
      fields.put(names.get(i), PrintKernel.FieldValue.of("值" + i + "混排"));
    }
    return fields;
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

  // —— ① 填域回归：89 值全 setField，提取「值N混排」恰一次（双渲染指纹防线） ——

  @Test
  @Fn({"M01.F01.I01"})
  void fillAll89FieldsValueExtractedExactlyOnce() throws IOException {
    byte[] template = templateBytes();
    List<String> names = textFieldNames(template);
    assertEquals(89, names.size(), "资产契约面：105 模板 89 个 text 域");
    byte[] out = PrintKernel.renderReport(template, fill89(), new PrintKernel.TemplateConfig());
    String text = squashedText(out);
    assertEquals(89, count(text, "混排"), "「混排」探针字面全产物恰 89 次（双渲染=翻倍必炸）");
    for (int i = 0; i < names.size(); i++) {
      assertEquals(1, count(text, "值" + i + "混排"), "域 " + names.get(i) + " 的值恰提取一次");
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
            new PrintKernel.TemplateConfig());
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
            new PrintKernel.TemplateConfig(Map.of(overridden, newSize)));
    assertEquals(newSize, daFontSize(out, overridden), 0.001f, "覆写域字号按 cfg 生效");
    assertEquals(daFontSize(template, untouched), daFontSize(out, untouched), 0.001f, "未覆写域不受影响");
  }

  // —— ③ 水平居中：q=1 落 merged dict ——

  @Test
  @Fn({"M01.F01.I01"})
  void horizontalCenteringQ1LandsInMergedDict() throws IOException {
    byte[] template = templateBytes();
    byte[] out = PrintKernel.renderReport(template, fill89(), new PrintKernel.TemplateConfig());
    PdfReader reader = new PdfReader(out);
    try {
      AcroFields form = reader.getAcroFields();
      for (String name : textFieldNames(template)) {
        PdfNumber q = form.getFieldItem(name).getMerged(0).getAsNumber(PdfName.Q);
        assertNotNull(q, "域 " + name + " 的 /Q 缺失");
        assertEquals(1, q.intValue(), "域 " + name + " 未水平居中（q=1）");
      }
    } finally {
      reader.close();
    }
  }

  // —— ④ CJK 嵌入：Identity-H 子集字体 + ToUnicode，字形可提取 ——

  @Test
  @Fn({"M01.F01.I01"})
  void cjkIdentityHSubsetEmbeddedAndGlyphsExtractable() throws IOException {
    String cjk1 = "混凝土C30";
    String cjk2 = "质检部";
    byte[] out =
        PrintKernel.renderReport(
            templateBytes(),
            Map.of(
                "gcmc", PrintKernel.FieldValue.of(cjk1),
                "sylr", PrintKernel.FieldValue.of(cjk2)),
            new PrintKernel.TemplateConfig());
    assertTrue(
        hasEmbeddedIdentityHFont(out),
        "产物缺我们字体（BaseFont 含 NotoSerifSC）的 Type0/Identity-H/ToUnicode/FontFile2 嵌入");
    String text = squashedText(out);
    assertTrue(text.contains(cjk1), "CJK 值「混凝土C30」不可提取（ToUnicode 断裂指纹）");
    assertTrue(text.contains(cjk2), "CJK 值「质检部」不可提取（ToUnicode 断裂指纹）");
  }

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
            new PrintKernel.TemplateConfig());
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
