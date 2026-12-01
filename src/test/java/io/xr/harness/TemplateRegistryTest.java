package io.xr.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xr.harness.junit.Fn;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.openpdf.text.pdf.AcroFields;
import org.openpdf.text.pdf.PdfReader;

/**
 * 模板装载 registry 测试（fn-ID: M01.F02.I02，Task 7）。
 *
 * <p>真实 105 模板资产（classpath 目录，Task 4 产物）直测。断言面：
 *
 * <ul>
 *   <li>get("105")：常驻 bytes 带 %PDF- 头；manifest 三字段（fileName/name/version）逐项等
 *   <li>get("999")：unknown code 返回 empty（不是 throw——查询面语义）
 *   <li>validateFields：空 provided → 全量缺失键（= 模板 AcroForm text 域全集，升序）；全量正确键 → 空清单；混入未知键 →
 *       恰好只报未知键（对称差 ∆ 双向）
 *   <li>fail-fast 装载：manifest 引用 PDF 缺失 / 字体 bytes 空，一律 throw（禁静默跳过、禁 env 兜底）
 * </ul>
 *
 * <p>模板目录 Path 由 classpath 资源 URL 反解（mvn test 下 target/classes 是实目录）； PDF AcroForm
 * 期望键由探针独立枚举（与被测实现同法不同码，防同源假绿）。
 */
class TemplateRegistryTest {

  private static final String MANIFEST_RESOURCE = "/print/templates/manifest.json";
  private static final String TEMPLATE_RESOURCE = "/print/templates/105_混凝土抗压强度检测报告.pdf";
  private static final String FONT_RESOURCE = "/print/assets/fonts/NotoSerifSC-Regular.ttf";

  // —— classpath 工厂与 fieldKeys accessor（R14，Task 8 API 接线面） ——

  @Test
  @Fn({"M01.F02.I02"})
  void loadTemplatesFromClasspathLoadsManifestAndAssets() throws IOException {
    TemplateRegistry registry = TemplateRegistry.loadTemplatesFromClasspath();
    // 模板重建波试点批（2026-12-02）：105 抗压 + 105-2 抗渗 + 103-1 建设用砂 = 3 条
    assertEquals(3, registry.list().size());
    assertEquals("105", registry.list().get(0).code());
    assertEquals("混凝土抗压强度检测报告", registry.list().get(0).name());
    assertEquals("105-2", registry.list().get(1).code());
    assertEquals("混凝土抗渗性能检测报告", registry.list().get(1).name());
    assertEquals("103-1", registry.list().get(2).code());
    assertEquals("建设用砂检测报告", registry.list().get(2).name());
    byte[] pdf = registry.get("105").orElseThrow().templateBytes();
    assertTrue(pdf.length > 4);
    assertEquals('%', pdf[0]);
    assertTrue(registry.fontBytes().length > 0);
  }

  @Test
  @Fn({"M01.F02.I02"})
  void fieldKeysAccessorReturnsDerivedKeysAndUnknownThrows() throws IOException {
    TemplateRegistry registry = TemplateRegistry.loadTemplatesFromClasspath();
    List<String> keys = registry.fieldKeys("105");
    assertTrue(keys.size() >= 89, "105 模板应有 89 个 text 域");
    assertEquals(keys, new java.util.ArrayList<>(new TreeSet<>(keys)), "键清单须升序");
    assertThrows(
        IllegalArgumentException.class, () -> registry.fieldKeys("999"), "unknown code 须 throw");
  }

  // —— 资源与装载工具 ——

  private static byte[] resource(String path) throws IOException {
    try (InputStream in = TemplateRegistryTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("缺测试资源 " + path);
      }
      return in.readAllBytes();
    }
  }

  /** 模板目录 Path：classpath manifest URL 反解（target/classes 实目录）。 */
  private static Path templatesDir() throws Exception {
    URL url = TemplateRegistryTest.class.getResource(MANIFEST_RESOURCE);
    if (url == null) {
      throw new IllegalStateException("缺测试资源 " + MANIFEST_RESOURCE);
    }
    return Path.of(url.toURI()).getParent();
  }

  private static TemplateRegistry loadReal() throws Exception {
    return TemplateRegistry.loadTemplates(templatesDir(), resource(FONT_RESOURCE));
  }

  /** 模板全部 text 域名（升序）——期望键独立枚举，防同源假绿。 */
  private static List<String> templateFieldKeys() throws IOException {
    PdfReader reader = new PdfReader(resource(TEMPLATE_RESOURCE));
    try {
      AcroFields form = reader.getAcroFields();
      Set<String> names = new TreeSet<>();
      for (String name : form.getAllFields().keySet()) {
        if (form.getFieldType(name) == AcroFields.FIELD_TYPE_TEXT) {
          names.add(name);
        }
      }
      return List.copyOf(names);
    } finally {
      reader.close();
    }
  }

  // —— ① get("105")：bytes 带 %PDF- 头 + manifest 三字段逐项等 ——

  @Test
  @Fn({"M01.F02.I02"})
  void get105ReturnsTemplateBytesWithPdfHeaderAndManifestFields() throws Exception {
    TemplateRegistry registry = loadReal();

    List<TemplateRegistry.TemplateManifestItem> items = registry.list();
    // 模板重建波试点批（2026-12-02）：3 条（105 抗压 + 105-2 抗渗 + 103-1 建设用砂），
    // 装载序 = manifest 数组序，105 抗压恒为首条（PrintApiTest $[0].code="105" 依赖）
    assertEquals(3, items.size(), "manifest 三条（试点批扩两条）");
    TemplateRegistry.TemplateManifestItem item = items.get(0);
    assertEquals("105", item.code());
    assertEquals("105_混凝土抗压强度检测报告.pdf", item.fileName());
    assertEquals("混凝土抗压强度检测报告", item.name());
    assertEquals(1, item.version());
    TemplateRegistry.TemplateManifestItem anti = items.get(1);
    assertEquals("105-2", anti.code());
    assertEquals("105_混凝土抗渗性能检测报告.pdf", anti.fileName());
    assertEquals("混凝土抗渗性能检测报告", anti.name());
    assertEquals(1, anti.version());
    assertEquals(List.of("jgmc", "bgmc"), registry.pageCenterTags("105-2"));
    TemplateRegistry.TemplateManifestItem sand = items.get(2);
    assertEquals("103-1", sand.code());
    assertEquals("103_建设用砂检测报告.pdf", sand.fileName());
    assertEquals("建设用砂检测报告", sand.name());
    assertEquals(1, sand.version());
    assertEquals(List.of("jgmc", "bgmc"), registry.pageCenterTags("103-1"));

    TemplateRegistry.TemplateEntry entry = registry.get("105").orElseThrow();
    byte[] bytes = entry.templateBytes();
    assertTrue(bytes.length > 4, "模板 bytes 非空");
    assertEquals("%PDF-", new String(bytes, 0, 5, StandardCharsets.US_ASCII), "%PDF- 头");
    assertEquals(item, entry.manifest(), "entry 挂同一条 manifest");
    // 常驻语义：fontBytes 启动读磁盘一次，重复取等值
    assertTrue(
        java.util.Arrays.equals(resource(FONT_RESOURCE), registry.fontBytes()), "fontBytes 常驻等值");
  }

  // —— ② get("999")：unknown code → empty ——

  @Test
  @Fn({"M01.F02.I02"})
  void getUnknownCodeReturnsEmpty() throws Exception {
    TemplateRegistry registry = loadReal();
    assertTrue(registry.get("999").isEmpty(), "unknown code 返回 empty");
  }

  // —— ②b pageCenterTags（R17）：manifest 可选键解析暴露；缺键条目空清单；unknown throw ——

  @Test
  @Fn({"M01.F02.I02"})
  void pageCenterTagsParsedExposedAndOptionalAbsentIsEmpty() throws Exception {
    TemplateRegistry registry = loadReal();
    assertEquals(
        List.of("jgmc", "bgmc"),
        registry.pageCenterTags("105"),
        "manifest pageCenterTags 逐字解析（nextjs PAGE_CENTER_TAGS 拷贝）");
    // 缺键条目 → 空清单（可选键不破坏四字段形状）
    byte[] manifestNoTags =
        """
        [
          {"code": "105", "fileName": "105_混凝土抗压强度检测报告.pdf",
           "name": "混凝土抗压强度检测报告", "version": 1}
        ]
        """
            .getBytes(StandardCharsets.UTF_8);
    byte[] pdf = resource(TEMPLATE_RESOURCE);
    TemplateRegistry noTags =
        TemplateRegistry.loadTemplates(
            manifestNoTags, Map.of("105_混凝土抗压强度检测报告.pdf", pdf), resource(FONT_RESOURCE));
    assertEquals(List.of(), noTags.pageCenterTags("105"), "缺 pageCenterTags 键 → 空清单");
  }

  @Test
  @Fn({"M01.F02.I02"})
  void pageCenterTagsUnknownTagFailsFastAtLoad() throws Exception {
    byte[] manifestBadTags =
        """
        [
          {"code": "105", "fileName": "105_混凝土抗压强度检测报告.pdf",
           "name": "混凝土抗压强度检测报告", "version": 1,
           "pageCenterTags": ["no_such_tag"]}
        ]
        """
            .getBytes(StandardCharsets.UTF_8);
    byte[] pdf = resource(TEMPLATE_RESOURCE);
    Exception ex =
        assertThrows(
            IOException.class,
            () ->
                TemplateRegistry.loadTemplates(
                    manifestBadTags, Map.of("105_混凝土抗压强度检测报告.pdf", pdf), resource(FONT_RESOURCE)));
    assertTrue(ex.getMessage().contains("no_such_tag"), "报错须点名不存在的页心域");
  }

  @Test
  @Fn({"M01.F02.I02"})
  void pageCenterTagsUnknownCodeThrows() throws Exception {
    TemplateRegistry registry = loadReal();
    assertThrows(IllegalArgumentException.class, () -> registry.pageCenterTags("999"));
  }

  // —— ②c titleField（2026-12-02 修复批 ③）：manifest 可选键解析暴露；缺键条目 null；unknown throw ——

  @Test
  @Fn({"M01.F02.I02"})
  void titleFieldParsedExposedAndOptionalAbsentIsNull() throws Exception {
    TemplateRegistry registry = loadReal();
    // 盘面真值：105/105-2/103-1 三模板「报告编号」域键均为 bgbh（coords/inject 双面核对）
    assertEquals("bgbh", registry.titleField("105"), "105 抗压 titleField");
    assertEquals("bgbh", registry.titleField("105-2"), "105-2 抗渗 titleField");
    assertEquals("bgbh", registry.titleField("103-1"), "103-1 建设用砂 titleField");
    assertThrows(IllegalArgumentException.class, () -> registry.titleField("999"));
    // 缺键条目 → null（可选键不破坏形状）
    byte[] manifestNoTitle =
        """
        [
          {"code": "105", "fileName": "105_混凝土抗压强度检测报告.pdf",
           "name": "混凝土抗压强度检测报告", "version": 1}
        ]
        """
            .getBytes(StandardCharsets.UTF_8);
    byte[] pdf = resource(TEMPLATE_RESOURCE);
    TemplateRegistry noTitle =
        TemplateRegistry.loadTemplates(
            manifestNoTitle, Map.of("105_混凝土抗压强度检测报告.pdf", pdf), resource(FONT_RESOURCE));
    assertNull(noTitle.titleField("105"), "缺 titleField 键 → null（可选键）");
  }

  @Test
  @Fn({"M01.F02.I02"})
  void titleFieldUnknownKeyFailsFastAtLoad() throws Exception {
    byte[] manifestBadTitle =
        """
        [
          {"code": "105", "fileName": "105_混凝土抗压强度检测报告.pdf",
           "name": "混凝土抗压强度检测报告", "version": 1,
           "titleField": "no_such_field"}
        ]
        """
            .getBytes(StandardCharsets.UTF_8);
    byte[] pdf = resource(TEMPLATE_RESOURCE);
    Exception ex =
        assertThrows(
            IOException.class,
            () ->
                TemplateRegistry.loadTemplates(
                    manifestBadTitle, Map.of("105_混凝土抗压强度检测报告.pdf", pdf), resource(FONT_RESOURCE)));
    assertTrue(ex.getMessage().contains("no_such_field"), "报错须点名不存在的 titleField 域");
  }

  @Test
  @Fn({"M01.F02.I02"})
  void titleFieldBlankStringFailsFastAtLoad() throws Exception {
    byte[] manifestBlankTitle =
        """
        [
          {"code": "105", "fileName": "105_混凝土抗压强度检测报告.pdf",
           "name": "混凝土抗压强度检测报告", "version": 1,
           "titleField": "  "}
        ]
        """
            .getBytes(StandardCharsets.UTF_8);
    byte[] pdf = resource(TEMPLATE_RESOURCE);
    Exception ex =
        assertThrows(
            IOException.class,
            () ->
                TemplateRegistry.loadTemplates(
                    manifestBlankTitle,
                    Map.of("105_混凝土抗压强度检测报告.pdf", pdf),
                    resource(FONT_RESOURCE)));
    assertTrue(ex.getMessage().contains("titleField"), "报错须点名 titleField 形状坏");
  }

  // —— ③ validateFields("105", Set.of())：全量缺失键非空 ——

  @Test
  @Fn({"M01.F02.I02"})
  void validateFieldsEmptyProvidedListsAllMissingKeys() throws Exception {
    TemplateRegistry registry = loadReal();
    List<String> missing = registry.validateFields("105", Set.of());
    List<String> expected = templateFieldKeys();
    assertTrue(!missing.isEmpty(), "缺失键清单非空");
    assertEquals(expected, missing, "全量缺失键 = 模板 AcroForm text 域全集（升序）");
  }

  // —— ④ 全量正确键 → 空；混入未知键 → 恰只报未知键（对称差双向） ——

  @Test
  @Fn({"M01.F02.I02"})
  void validateFieldsAllKeysProvidedReturnsEmptyAndUnknownKeyReportedAlone() throws Exception {
    TemplateRegistry registry = loadReal();
    Set<String> all = new TreeSet<>(templateFieldKeys());
    assertEquals(Collections.emptyList(), registry.validateFields("105", all), "全量正确键 → 空清单");

    Set<String> withExtra = new TreeSet<>(all);
    withExtra.add("不存在的域");
    assertEquals(List.of("不存在的域"), registry.validateFields("105", withExtra), "对称差：未知键恰好单独报出");
  }

  // —— fail-fast 装载：manifest 引用 PDF 缺失 → throw ——

  @Test
  @Fn({"M01.F02.I02"})
  void missingTemplatePdfFailsFast() throws Exception {
    Path dir = Files.createTempDirectory("registry-probe");
    String manifest =
        "[{\"code\":\"GHOST\",\"fileName\":\"ghost.pdf\",\"name\":\"幽灵模板\",\"version\":1}]";
    Files.writeString(dir.resolve("manifest.json"), manifest, StandardCharsets.UTF_8);
    assertThrows(
        IOException.class,
        () -> TemplateRegistry.loadTemplates(dir, resource(FONT_RESOURCE)),
        "manifest 引用 PDF 缺失 → 装载 throw（禁静默跳过）");
  }

  // —— fail-fast 装载：字体 bytes 空 → throw ——

  @Test
  @Fn({"M01.F02.I02"})
  void emptyFontBytesFailFast() throws Exception {
    assertThrows(
        IllegalArgumentException.class,
        () -> TemplateRegistry.loadTemplates(templatesDir(), new byte[0]),
        "字体 bytes 空 → 装载 throw（禁兜底）");
  }
}
