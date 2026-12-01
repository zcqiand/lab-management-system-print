package io.xr.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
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

  private static final String MANIFEST_FILE = "manifest.json";

  private final List<TemplateManifestItem> items;
  private final Map<String, TemplateEntry> entriesByCode;
  private final Map<String, List<String>> fieldKeysByCode;
  private final byte[] fontBytes;

  private TemplateRegistry(
      List<TemplateManifestItem> items,
      Map<String, TemplateEntry> entriesByCode,
      Map<String, List<String>> fieldKeysByCode,
      byte[] fontBytes) {
    this.items = List.copyOf(items);
    this.entriesByCode = Map.copyOf(entriesByCode);
    this.fieldKeysByCode = Map.copyOf(fieldKeysByCode);
    this.fontBytes = fontBytes.clone();
  }

  /**
   * 启动期装载：读 manifest → 逐条读 PDF + 派生 fieldKeys → 常驻 registry。
   *
   * @param dir 模板资产目录（含 {@value #MANIFEST_FILE} 与各 PDF）
   * @param fontBytes CJK 字体 bytes（非空；真源 classpath {@value PrintKernel#FONT_RESOURCE}）
   * @return 常驻 registry（不可变）
   * @throws IOException manifest 缺失/形状坏、PDF 缺失/不可读/无 text 域（fail-fast，消息带 code）
   * @throws IllegalArgumentException fontBytes 空（fail-fast，禁兜底）
   */
  public static TemplateRegistry loadTemplates(Path dir, byte[] fontBytes) throws IOException {
    if (fontBytes == null || fontBytes.length == 0) {
      throw new IllegalArgumentException("字体 bytes 空（fail-fast，禁兜底）");
    }
    if (dir == null) {
      throw new IllegalArgumentException("模板目录缺失（fail-fast，禁兜底）");
    }
    List<TemplateManifestItem> items = readManifest(dir);
    if (items.isEmpty()) {
      throw new IOException("manifest 空清单——打印服务零模板即配置错误（fail-fast）: " + dir);
    }

    Map<String, TemplateEntry> entries = new LinkedHashMap<>();
    Map<String, List<String>> fieldKeys = new LinkedHashMap<>();
    for (TemplateManifestItem item : items) {
      String code = item.code();
      if (entries.containsKey(code)) {
        throw new IOException("manifest 重复 code（fail-fast）: " + code);
      }
      Path pdf = dir.resolve(item.fileName());
      if (!Files.isRegularFile(pdf)) {
        throw new IOException("模板 PDF 缺失（fail-fast，禁兜底）: " + code + " → " + pdf);
      }
      byte[] bytes;
      try {
        bytes = Files.readAllBytes(pdf);
      } catch (IOException e) {
        throw new IOException("模板 PDF 读取失败（fail-fast）: " + code + " → " + pdf, e);
      }
      List<String> keys = deriveFieldKeys(code, bytes);
      entries.put(code, new TemplateEntry(item, bytes));
      fieldKeys.put(code, keys);
    }
    return new TemplateRegistry(items, entries, fieldKeys, fontBytes);
  }

  /** manifest.json 解析 + 形状校验（缺字段/非数组即 throw，fail-fast）。 */
  private static List<TemplateManifestItem> readManifest(Path dir) throws IOException {
    Path manifest = dir.resolve(MANIFEST_FILE);
    if (!Files.isRegularFile(manifest)) {
      throw new IOException("manifest.json 缺失（fail-fast，禁兜底）: " + manifest);
    }
    JsonNode root;
    try {
      root = new ObjectMapper().readTree(Files.readString(manifest, StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new IOException("manifest.json 读取/解析失败（fail-fast）: " + manifest, e);
    }
    if (!root.isArray()) {
      throw new IOException("manifest.json 根须为数组（fail-fast）: " + manifest);
    }
    List<TemplateManifestItem> items = new ArrayList<>();
    for (JsonNode node : root) {
      items.add(
          new TemplateManifestItem(
              text(node, "code"),
              text(node, "fileName"),
              text(node, "name"),
              intField(node, "version")));
    }
    return items;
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
