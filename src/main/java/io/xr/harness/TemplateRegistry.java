package io.xr.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.openpdf.text.pdf.AcroFields;
import org.openpdf.text.pdf.PdfReader;
import org.springframework.core.io.ClassPathResource;

/**
 * 模板装载 registry（fn-ID: M01.F02.I02）——启动期把模板资产装进常驻内存，渲染时由 API 层取用（内核 {@link
 * PrintKernel#renderReport} 只在渲染时被调，registry 不调内核）。
 *
 * <p>装载面（{@link #loadTemplates(Path, byte[])}）：
 *
 * <ul>
 *   <li>读 {@code dir/manifest.json}（单条 = code/fileName/name/version 四字段，缺一 throw）
 *   <li>逐条读 PDF 资产 bytes（{@code dir/<fileName>}）并启动期派生 fieldKeys——直接枚举 PDF AcroForm text 域（与内核同法
 *       {@code getAllFields} + {@code FIELD_TYPE_TEXT} 过滤），不手维护清单
 *   <li>字体 bytes 由调用方注入（classpath 真源 {@value PrintKernel#FONT_RESOURCE}，Task 8 接线），registry 只做
 *       空/缺失校验；字节合法性归内核渲染期 fail-fast（已有测试守卫）
 *   <li>fail-fast：manifest 缺失/形状坏/字段缺/重复 code、PDF 缺失/不可读/无 text 域、字体 bytes 空——一律 throw，禁静默跳过、禁 env
 *       兜底（同内核禁兜底铁律）
 * </ul>
 *
 * <p>查询面：
 *
 * <ul>
 *   <li>{@link #list()}——manifest 条目清单（装载序）
 *   <li>{@link #get(String)}——unknown code 返回 {@link Optional#empty()}（查询面语义，不是 throw）
 *   <li>{@link #validateFields(String, Set)}——缺失键清单 = provided ∆ 该模板 PDF 实际 AcroForm text 域
 *       （对称差双向：provided 多出的未知键 + 模板有而 provided 缺的键），升序返回；unknown code throw
 * </ul>
 *
 * <p>常驻语义：模板与字体 bytes 启动读盘一次存入 registry，之后所有访问走内存拷贝（byte[] 防御性拷贝， SpotBugs EI_EXPOSE_REP）；registry
 * 不可变，线程安全。
 */
public final class TemplateRegistry {

  /** manifest 单条（manifest.json 数组元素）。 */
  public record TemplateManifestItem(String code, String fileName, String name, int version) {

    public TemplateManifestItem {
      if (code == null || code.isBlank()) {
        throw new IllegalArgumentException("manifest code 缺失（fail-fast，禁兜底）");
      }
      if (fileName == null || fileName.isBlank()) {
        throw new IllegalArgumentException("manifest fileName 缺失（fail-fast，禁兜底）: " + code);
      }
      if (name == null || name.isBlank()) {
        throw new IllegalArgumentException("manifest name 缺失（fail-fast，禁兜底）: " + code);
      }
      if (version < 1) {
        throw new IllegalArgumentException("manifest version 非法（须 ≥1）: " + code);
      }
    }
  }

  /** manifest 解析中间态（R17 + 2026-12-02 修复批）：四字段条目 + 可选 pageCenterTags + 可选 titleField。 */
  private record ManifestEntry(
      TemplateManifestItem item, List<String> pageCenterTags, String titleField) {}

  /** 装载产物：manifest 项 + 模板 bytes（常驻；byte[] 取用走防御性拷贝）。 */
  public record TemplateEntry(TemplateManifestItem manifest, byte[] templateBytes) {

    public TemplateEntry {
      if (manifest == null) {
        throw new IllegalArgumentException("TemplateEntry manifest 缺失（fail-fast）");
      }
      if (templateBytes == null || templateBytes.length == 0) {
        throw new IllegalArgumentException(
            "TemplateEntry 模板 bytes 空（fail-fast，禁兜底）: " + manifest.code());
      }
      templateBytes = templateBytes.clone();
    }

    public byte[] templateBytes() {
      return templateBytes.clone();
    }
  }

  /**
   * classpath 模板资产目录（Task 4 迁入；Spring Boot fat jar 内无实 Path，API 层接线走 {@link
   * #loadTemplatesFromClasspath()}）。
   */
  public static final String TEMPLATE_DIR = "print/templates";

  private static final String MANIFEST_FILE = "manifest.json";

  private final List<TemplateManifestItem> items;
  private final Map<String, TemplateEntry> entriesByCode;
  private final Map<String, List<String>> fieldKeysByCode;
  private final Map<String, List<String>> pageCenterTagsByCode;
  private final Map<String, String> titleFieldByCode;
  private final byte[] fontBytes;

  private TemplateRegistry(
      List<TemplateManifestItem> items,
      Map<String, TemplateEntry> entriesByCode,
      Map<String, List<String>> fieldKeysByCode,
      Map<String, List<String>> pageCenterTagsByCode,
      Map<String, String> titleFieldByCode,
      byte[] fontBytes) {
    this.items = List.copyOf(items);
    this.entriesByCode = Map.copyOf(entriesByCode);
    this.fieldKeysByCode = Map.copyOf(fieldKeysByCode);
    this.pageCenterTagsByCode = Map.copyOf(pageCenterTagsByCode);
    this.titleFieldByCode = Map.copyOf(titleFieldByCode);
    this.fontBytes = fontBytes.clone();
  }

  /**
   * 启动期装载（Path 形）：读 manifest → 逐条读 PDF + 派生 fieldKeys → 常驻 registry。
   *
   * <p>内部委派字节装载 {@link #loadTemplates(byte[], Map, byte[])}——两形同链，行为面一致（R14：签名不动）。
   *
   * @param dir 模板资产目录（含 {@value #MANIFEST_FILE} 与各 PDF）
   * @param fontBytes CJK 字体 bytes（非空；真源 classpath {@value PrintKernel#FONT_RESOURCE}）
   * @return 常驻 registry（不可变）
   * @throws IOException manifest 缺失/形状坏、PDF 缺失/不可读/无 text 域（fail-fast，消息带 code）
   * @throws IllegalArgumentException fontBytes 空（fail-fast，禁兜底）
   */
  public static TemplateRegistry loadTemplates(Path dir, byte[] fontBytes) throws IOException {
    if (dir == null) {
      throw new IllegalArgumentException("模板目录缺失（fail-fast，禁兜底）");
    }
    byte[] manifestJson = readAll(dir.resolve(MANIFEST_FILE), dir.toString());
    Map<String, byte[]> pdfs = new LinkedHashMap<>();
    for (ManifestEntry entry : parseManifest(manifestJson, dir.toString())) {
      TemplateManifestItem item = entry.item();
      Path pdf = dir.resolve(item.fileName());
      if (!Files.isRegularFile(pdf)) {
        throw new IOException("模板 PDF 缺失（fail-fast，禁兜底）: " + item.code() + " → " + dir);
      }
      pdfs.put(item.fileName(), readAll(pdf, dir.toString()));
    }
    return loadTemplates(manifestJson, pdfs, fontBytes);
  }

  /**
   * 启动期装载（字节形，R14）：manifest JSON bytes + PDF bytes 表 → 常驻 registry。Path 形与 classpath 形同委派本链。
   *
   * @param manifestJson manifest.json 内容 bytes（非空；UTF-8）
   * @param pdfsByFileName fileName → PDF bytes（键=manifest 条目 fileName）
   * @param fontBytes CJK 字体 bytes（非空）
   * @return 常驻 registry（不可变）
   * @throws IOException manifest 形状坏、PDF 缺失/不可读/无 text 域、重复 code、空清单（fail-fast）
   * @throws IllegalArgumentException 形参缺失（fail-fast，禁兜底）
   */
  public static TemplateRegistry loadTemplates(
      byte[] manifestJson, Map<String, byte[]> pdfsByFileName, byte[] fontBytes)
      throws IOException {
    if (fontBytes == null || fontBytes.length == 0) {
      throw new IllegalArgumentException("字体 bytes 空（fail-fast，禁兜底）");
    }
    if (manifestJson == null || manifestJson.length == 0) {
      throw new IllegalArgumentException("manifest bytes 空（fail-fast，禁兜底）");
    }
    if (pdfsByFileName == null) {
      throw new IllegalArgumentException("PDF bytes 表缺失（fail-fast，禁兜底）");
    }
    List<ManifestEntry> parsed = parseManifest(manifestJson, "manifest bytes");
    if (parsed.isEmpty()) {
      throw new IOException("manifest 空清单——打印服务零模板即配置错误（fail-fast）");
    }
    List<TemplateManifestItem> items = new ArrayList<>();
    Map<String, TemplateEntry> entries = new LinkedHashMap<>();
    Map<String, List<String>> fieldKeys = new LinkedHashMap<>();
    Map<String, List<String>> pageCenterTags = new LinkedHashMap<>();
    Map<String, String> titleFields = new LinkedHashMap<>();
    for (ManifestEntry entry : parsed) {
      TemplateManifestItem item = entry.item();
      String code = item.code();
      if (entries.containsKey(code)) {
        throw new IOException("manifest 重复 code（fail-fast）: " + code);
      }
      byte[] bytes = pdfsByFileName.get(item.fileName());
      if (bytes == null || bytes.length == 0) {
        throw new IOException("模板 PDF 缺失（fail-fast，禁兜底）: " + code + " → " + item.fileName());
      }
      List<String> keys = deriveFieldKeys(code, bytes);
      List<String> tags = entry.pageCenterTags();
      if (!keys.containsAll(tags)) {
        throw new IOException(
            "manifest pageCenterTags 含模板不存在的域（fail-fast，禁兜底）: "
                + code
                + " → "
                + tags.stream().filter(t -> !keys.contains(t)).toList());
      }
      String titleField = entry.titleField();
      if (titleField != null && !keys.contains(titleField)) {
        throw new IOException(
            "manifest titleField 指名模板不存在的域（fail-fast，禁兜底）: " + code + " → " + titleField);
      }
      items.add(item);
      entries.put(code, new TemplateEntry(item, bytes));
      fieldKeys.put(code, keys);
      pageCenterTags.put(code, tags);
      if (titleField != null) {
        titleFields.put(code, titleField);
      }
    }
    return new TemplateRegistry(items, entries, fieldKeys, pageCenterTags, titleFields, fontBytes);
  }

  /**
   * classpath 工厂（R14）：Spring Boot fat jar 内无实 Path——ClassPathResource 读 {@value
   * #TEMPLATE_DIR}/{@value #MANIFEST_FILE} + 各 PDF + 字体（{@value
   * PrintKernel#FONT_RESOURCE}），内部委派字节装载链。
   *
   * <p>fail-fast：classpath 资产缺失/不可读/manifest 形状坏/空清单/重复 code/无 text 域——一律 throw，禁 env 兜底。
   *
   * @return 坐落在 classpath 资产上的常驻 registry（不可变）
   * @throws IOException 任一资产缺失或装载链失败（fail-fast）
   */
  public static TemplateRegistry loadTemplatesFromClasspath() throws IOException {
    byte[] font =
        readResource(
            PrintKernel.FONT_RESOURCE, "字体资产缺失（fail-fast，禁兜底）: " + PrintKernel.FONT_RESOURCE);
    byte[] manifestJson =
        readResource(
            TEMPLATE_DIR + "/" + MANIFEST_FILE,
            "manifest.json 缺失（fail-fast，禁兜底）: " + TEMPLATE_DIR + "/" + MANIFEST_FILE);
    Map<String, byte[]> pdfs = new LinkedHashMap<>();
    for (ManifestEntry entry : parseManifest(manifestJson, TEMPLATE_DIR)) {
      TemplateManifestItem item = entry.item();
      pdfs.put(
          item.fileName(),
          readResource(
              TEMPLATE_DIR + "/" + item.fileName(),
              "模板 PDF 缺失（fail-fast，禁兜底）: "
                  + item.code()
                  + " → "
                  + TEMPLATE_DIR
                  + "/"
                  + item.fileName()));
    }
    return loadTemplates(manifestJson, pdfs, font);
  }

  /** classpath 资产全读（缺失/读取失败即 throw——fail-fast）。 */
  private static byte[] readResource(String location, String missingMessage) throws IOException {
    if (location == null) {
      throw new IllegalArgumentException("classpath 位置缺失（fail-fast）");
    }
    try (InputStream in = new ClassPathResource(location).getInputStream()) {
      return in.readAllBytes();
    } catch (FileNotFoundException e) {
      throw new IOException(missingMessage, e);
    } catch (IOException e) {
      throw new IOException("classpath 资产读取失败（fail-fast）: " + location, e);
    }
  }

  /** 盘面文件全读（读取失败即 throw——fail-fast）。 */
  private static byte[] readAll(Path file, String dirLabel) throws IOException {
    try {
      return Files.readAllBytes(file);
    } catch (IOException e) {
      throw new IOException("资产读取失败（fail-fast）: " + dirLabel + " → " + file, e);
    }
  }

  /** manifest bytes 解析 + 形状校验（缺字段/非数组即 throw，fail-fast）；pageCenterTags 可选（缺省空清单）。 */
  private static List<ManifestEntry> parseManifest(byte[] manifestJson, String source)
      throws IOException {
    JsonNode root;
    try {
      root = new ObjectMapper().readTree(new String(manifestJson, StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new IOException("manifest.json 读取/解析失败（fail-fast）: " + source, e);
    }
    if (!root.isArray()) {
      throw new IOException("manifest.json 根须为数组（fail-fast）: " + source);
    }
    List<ManifestEntry> entries = new ArrayList<>();
    for (JsonNode node : root) {
      TemplateManifestItem item =
          new TemplateManifestItem(
              text(node, "code"),
              text(node, "fileName"),
              text(node, "name"),
              intField(node, "version"));
      JsonNode v = node.get("pageCenterTags");
      List<String> tags = List.of();
      if (v != null) {
        if (!v.isArray()) {
          throw new IOException("manifest pageCenterTags 须为数组（fail-fast）: " + item.code());
        }
        List<String> t = new ArrayList<>();
        for (JsonNode e : v) {
          if (!e.isTextual()) {
            throw new IOException("manifest pageCenterTags 元素非文本（fail-fast）: " + item.code());
          }
          t.add(e.asText());
        }
        tags = List.copyOf(t);
      }
      String titleField = null;
      JsonNode tf = node.get("titleField");
      if (tf != null) {
        if (!tf.isTextual() || tf.asText().isBlank()) {
          throw new IOException(
              "manifest titleField 须为非空文本（fail-fast）: " + item.code() + " → " + tf);
        }
        titleField = tf.asText();
      }
      entries.add(new ManifestEntry(item, tags, titleField));
    }
    return entries;
  }

  /** manifest 对象字段取文本（缺/非文本即 throw）。 */
  private static String text(JsonNode node, String key) throws IOException {
    JsonNode v = node.get(key);
    if (v == null || !v.isTextual()) {
      throw new IOException("manifest 条目缺字段或非文本（fail-fast）: " + key);
    }
    return v.asText();
  }

  /** manifest 对象字段取整数（缺/非整数即 throw）。 */
  private static int intField(JsonNode node, String key) throws IOException {
    JsonNode v = node.get(key);
    if (v == null || !v.canConvertToInt()) {
      throw new IOException("manifest 条目缺字段或非整数（fail-fast）: " + key);
    }
    return v.asInt();
  }

  /** 启动期从模板 bytes 派生 fieldKeys：AcroForm text 域全枚举（升序）；无域即 throw。 */
  private static List<String> deriveFieldKeys(String code, byte[] templateBytes)
      throws IOException {
    Set<String> names = new TreeSet<>();
    try (PdfReader reader = new PdfReader(templateBytes.clone())) {
      AcroFields form = reader.getAcroFields();
      for (String name : form.getAllFields().keySet()) {
        if (form.getFieldType(name) == AcroFields.FIELD_TYPE_TEXT) {
          names.add(name);
        }
      }
    } catch (IOException e) {
      throw new IOException("模板 PDF 不可读（fail-fast）: " + code, e);
    }
    if (names.isEmpty()) {
      throw new IOException("模板无 AcroForm text 域（fail-fast，禁兜底）: " + code);
    }
    return List.copyOf(names);
  }

  /** manifest 条目清单（装载序，不可变）。 */
  public List<TemplateManifestItem> list() {
    return items;
  }

  /**
   * 按 code 取装载产物。unknown code 返回 empty（查询面语义，不是 throw）。
   *
   * @param code manifest code（null 同 unknown → empty）
   */
  public Optional<TemplateEntry> get(String code) {
    return Optional.ofNullable(code == null ? null : entriesByCode.get(code));
  }

  /** CJK 字体 bytes（启动读盘一次常驻；返回防御性拷贝）。 */
  public byte[] fontBytes() {
    return fontBytes.clone();
  }

  /**
   * 模板 fieldKeys（启动期从 PDF AcroForm text 域派生的升序清单；API schema 面用）。
   *
   * @param code 已装载模板 code（unknown → IllegalArgumentException，与 validateFields 同语义）
   */
  public List<String> fieldKeys(String code) {
    List<String> keys = fieldKeysByCode.get(code);
    if (keys == null) {
      throw new IllegalArgumentException("unknown code（fail-fast）: " + code);
    }
    return keys;
  }

  /**
   * 模板页心居中域名单（R17；manifest 可选键 {@code pageCenterTags}，缺省空清单——语义=nextjs pdfReportRender.ts
   * PAGE_CENTER_TAGS）。渲染时由 API 层接进 {@link PrintKernel.TemplateConfig}。
   *
   * @param code 已装载模板 code（unknown → IllegalArgumentException，与 fieldKeys 同语义）
   */
  public List<String> pageCenterTags(String code) {
    List<String> tags = pageCenterTagsByCode.get(code);
    if (tags == null) {
      throw new IllegalArgumentException("unknown code（fail-fast）: " + code);
    }
    return tags;
  }

  /**
   * 模板文档 /Title 取值域（2026-12-02 修复批 ③；manifest 可选键 {@code titleField}，缺省 null=未声明 → 内核不设
   * /Title）。装载期已验 titleField ⊆ 模板 AcroForm text 域（fail-fast）。渲染时由 API 层接进 {@link
   * PrintKernel.TemplateConfig}。
   *
   * @param code 已装载模板 code（unknown → IllegalArgumentException，与 fieldKeys 同语义）
   */
  public String titleField(String code) {
    if (!entriesByCode.containsKey(code)) {
      throw new IllegalArgumentException("unknown code（fail-fast）: " + code);
    }
    return titleFieldByCode.get(code);
  }

  /**
   * 缺失键清单 = provided ∆ 该模板 PDF 实际 AcroForm text 域（对称差双向，升序）。
   *
   * <p>正向（模板有 provided 缺）供 Task 9 空值约定面；反向（provided 有模板无）与内核 unknown-key fail-fast 同语义，先于渲染给出全量对账。
   *
   * @param code 已装载模板 code（unknown → IllegalArgumentException）
   * @param provided 调用方拟提供的域键集（null 视为空集）
   * @return 对称差键清单（升序；两侧皆空 = 完全对齐）
   */
  public List<String> validateFields(String code, Set<String> provided) {
    List<String> templateKeys = fieldKeysByCode.get(code);
    if (templateKeys == null) {
      throw new IllegalArgumentException("unknown code（fail-fast）: " + code);
    }
    Set<String> providedSafe = provided == null ? Set.of() : provided;
    Set<String> diff = new TreeSet<>();
    for (String key : templateKeys) {
      if (!providedSafe.contains(key)) {
        diff.add(key);
      }
    }
    for (String key : providedSafe) {
      if (!fieldKeysByCode.get(code).contains(key)) {
        diff.add(key);
      }
    }
    return List.copyOf(diff);
  }
}
