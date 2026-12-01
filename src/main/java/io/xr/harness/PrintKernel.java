package io.xr.harness;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.openpdf.text.pdf.AcroFields;
import org.openpdf.text.pdf.BaseFont;
import org.openpdf.text.pdf.PdfName;
import org.openpdf.text.pdf.PdfNumber;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.PdfStamper;

/**
 * 报告渲染内核——填域 + 拍平 + 确定性（fn-ID: M01.F01.I01 填域 / M01.F01.I02 拍平与确定性）。
 *
 * <p>OpenPDF AcroForm 填域：逐域 setField（值）+ setFieldProperty（textsize 逐域字号） + 直写 widget dict
 * /Q=1（3.0.6 setFieldProperty 无 q 分支）+ addSubstitutionFont （CJK 子集字体，Identity-H 嵌入）。模板几何（widget
 * Rect）与 DA 字号由 OpenPDF 运行时自解析——域即 SSOT，不读 coords（R8）。
 *
 * <p>拍平：{@code setFormFlattening(true)} 一键拍平（AP 并入页内容流，widget/AcroForm 清零，OpenPDF 库自带， 0
 * 双渲染）。备案：若目检不过，回退路线=按 getFieldPositions 逐域拓印 AP 流的手动拍平（P 实墨公式不复活）。
 *
 * <p>确定性收口（spike 定位面，等长替换，字节数严格不变——PDF xref 偏移依赖字节位置）：元数据三键钉版
 * （Producer/CreationDate/ModDate，setInfoDictionary 正门）+ 子集字体随机 tag 三落点等长钉死 + 文件 trailer /ID 后半 16
 * 字节等长钉死（前半承模板自带 ID，本身确定）。
 *
 * <p>契约：
 *
 * <ul>
 *   <li>fail-fast：模板缺域键 / 模板无 text 域 / 域值表空 / 字体资产缺失 / 字体字节非法 / setField 失败 / 钉版形状缺失，一律
 *       throw，不静默跳过（禁兜底铁律同源）
 *   <li>TemplateConfig 只含 daFontSizes（可选逐域字号覆盖；R8：无 layout config—— baselines / pageCenterTags 是 P
 *       路线残留，不实现）
 *   <li>FieldValue = String | Number | List&lt;FieldValue&gt;（值类型收敛随 Task 9 契约登记定案）
 *   <li>只填调用方给出的域；模板其余域不触碰（空值约定归 Task 9 registry 面）
 * </ul>
 */
public final class PrintKernel {

  private PrintKernel() {}

  /**
   * 模板配置（R8：无 layout config）。
   *
   * @param daFontSizes 逐域字号可选覆盖（域名 → pt）。DA 自带字号全保留，不拍默认—— 只覆写本表点名的域。
   */
  public record TemplateConfig(Map<String, Double> daFontSizes) {

    public TemplateConfig {
      daFontSizes = daFontSizes == null ? Map.of() : Map.copyOf(daFontSizes);
    }

    public TemplateConfig() {
      this(Map.of());
    }
  }

  /** 填域值类型（收敛随 Task 9 契约登记定案）。 */
  public sealed interface FieldValue {

    record TextValue(String value) implements FieldValue {}

    record NumberValue(Number value) implements FieldValue {}

    record ListValue(List<FieldValue> items) implements FieldValue {

      public ListValue {
        items = List.copyOf(items);
      }
    }

    static FieldValue of(String value) {
      return new TextValue(value);
    }

    static FieldValue of(Number value) {
      return new NumberValue(value);
    }

    static FieldValue ofList(List<FieldValue> items) {
      return new ListValue(List.copyOf(items));
    }
  }

  /** CJK 字体资产 classpath 真源（Task 4 迁入）。 */
  public static final String FONT_RESOURCE = "/print/assets/fonts/NotoSerifSC-Regular.ttf";

  /** BaseFont 形参键名（cached=false 不走缓存，仅作 createFont 形参）。 */
  private static final String FONT_KEY = "NotoSerifSC-Regular.ttf";

  // —— 确定性钉版目标值（spike 定位面；等长替换，字节数严格不变） ——

  /** 元数据钉版：三键统一目标值。 */
  static final String PIN_DATE = "D:20260101000000Z00'00'";

  static final String PIN_PRODUCER = "print-kernel";

  /** 子集字体随机 tag（6 大写字母）等长钉死目标值。 */
  static final String PIN_TAG = "PRNTSC";

  /** 文件 trailer /ID 后半 16 字节（32 hex 字符）等长钉死目标值。 */
  static final String PIN_ID_HEX = "00000000000000000000000000000000";

  private static final byte[] TAG_SUFFIX_ASCII = "NotoSerifSC".getBytes(StandardCharsets.US_ASCII);

  private static final byte[] TRAILER_ID_PREFIX_ASCII =
      "/ID [<".getBytes(StandardCharsets.US_ASCII);

  /**
   * 填域渲染：模板 bytes + 域值表 + 配置 → 成品 bytes。
   *
   * <p>字体真源 classpath 资产（{@value #FONT_RESOURCE}），缺失即 throw（fail-fast）。
   *
   * @param templateBytes 单件 AcroForm 模板（版式 + 域一体）
   * @param fields 域名 → 值；只填给出的域，未知域键 throw
   * @param cfg 模板配置（逐域字号覆盖；可传空配置）
   * @return 拍平 + 确定性收口的成品 PDF bytes（widget/AcroForm 清零；元数据/子集 tag/文件 ID 钉死）
   */
  public static byte[] renderReport(
      byte[] templateBytes, Map<String, FieldValue> fields, TemplateConfig cfg) throws IOException {
    return renderReport(templateBytes, fields, cfg, true);
  }

  /**
   * 拍平开关版（测试测量面用：结构断言读未拍平中间态的 widget/DA/merged dict）。正式面恒拍平。
   *
   * <p>package-private：测试同包直调。
   */
  static byte[] renderReport(
      byte[] templateBytes, Map<String, FieldValue> fields, TemplateConfig cfg, boolean flatten)
      throws IOException {
    return renderReport(templateBytes, fields, cfg, loadFontBytes(), flatten);
  }

  /**
   * 字体 bytes 注入版（测试验证 fail-fast 路径用；正式面走 classpath 资产），恒拍平。
   *
   * <p>package-private：测试同包直调。
   */
  static byte[] renderReport(
      byte[] templateBytes, Map<String, FieldValue> fields, TemplateConfig cfg, byte[] fontTtf)
      throws IOException {
    return renderReport(templateBytes, fields, cfg, fontTtf, true);
  }

  /**
   * 内核主链：填域 → （可选）拍平 + 元数据钉版 → 确定性后处理 → 成品 bytes。
   *
   * <p>package-private：测试同包直调。
   */
  static byte[] renderReport(
      byte[] templateBytes,
      Map<String, FieldValue> fields,
      TemplateConfig cfg,
      byte[] fontTtf,
      boolean flatten)
      throws IOException {
    if (templateBytes == null || templateBytes.length == 0) {
      throw new IllegalArgumentException("模板 bytes 空（fail-fast，禁兜底）");
    }
    if (fields == null || fields.isEmpty()) {
      throw new IllegalArgumentException("域值表空（fail-fast，禁兜底）");
    }
    if (cfg == null) {
      throw new IllegalArgumentException("TemplateConfig 缺失（fail-fast，禁兜底）");
    }

    try (PdfReader reader = new PdfReader(templateBytes)) {
      List<String> textFields = textFieldNames(reader.getAcroFields());
      if (textFields.isEmpty()) {
        throw new IllegalArgumentException("模板无 AcroForm text 域（须先建域）——禁兜底");
      }
      List<String> missing = new ArrayList<>(fields.keySet());
      missing.removeAll(textFields);
      if (!missing.isEmpty()) {
        throw new IllegalArgumentException("字段缺失于模板（fail-fast，禁兜底）: " + missing);
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      try (PdfStamper stamper = new PdfStamper(reader, out)) {
        AcroFields form = stamper.getAcroFields();
        BaseFont cjk =
            BaseFont.createFont(
                FONT_KEY, BaseFont.IDENTITY_H, BaseFont.EMBEDDED, false, fontTtf, null);
        form.addSubstitutionFont(cjk);
        for (Map.Entry<String, FieldValue> entry : fields.entrySet()) {
          String name = entry.getKey();
          // 逐域字号：cfg 点名的域覆写 textsize（Float 形传入——setFieldProperty 契约）；
          // 未点名的域不动 DA，自带字号全保留，不拍默认（R8）
          Double fs = cfg.daFontSizes().get(name);
          if (fs != null) {
            form.setFieldProperty(name, "textsize", Float.valueOf(fs.floatValue()), null);
          }
          // 水平居中（q=1）直写 widget dict /Q：
          // q=1 centering: OpenPDF 3.0.6 setFieldProperty has NO "q" branch (javap dump:
          // Object overload handles only textfont/textcolor/textsize/bgcolor/bordercolor;
          // int overload only the flags family). Write /Q directly onto the widget dicts:
          // appearance generation (decodeGenericDictionary) reads /Q from the widget dict,
          // and setField regenerates the AP afterwards in this same loop body.
          AcroFields.Item item = form.getFieldItem(name);
          for (int i = 0; i < item.size(); i++) {
            item.getWidget(i).put(PdfName.Q, new PdfNumber(1));
          }
          boolean ok = form.setField(name, renderValue(entry.getValue()));
          if (!ok) {
            throw new IllegalStateException("setField 失败: " + name);
          }
        }
        if (flatten) {
          // pagesToContent 迭代序钉版（见 pinPageContentOrder javadoc）——必须先于 close
          pinPageContentOrder(stamper);
          // 一键拍平：AP 并入页内容流，widget/AcroForm 清零（OpenPDF 库自带，0 双渲染）
          stamper.setFormFlattening(true);
          // 元数据钉版：moreInfo 三键覆写。
          // PdfStamperImp.close 期 newInfo 由 oldInfo 拷贝 + MODDATE(new PdfDate()) + PRODUCER 重组，
          // writer info 不进 stamper 产物——setInfoDictionary 是唯一正门（源码实证 PdfStamperImp.java
          // close/getInfoDictionary）。
          Map<String, String> pinned = new HashMap<>();
          pinned.put("Producer", PIN_PRODUCER);
          pinned.put("CreationDate", PIN_DATE);
          pinned.put("ModDate", PIN_DATE);
          stamper.setInfoDictionary(pinned);
        }
      }
      byte[] pdf = out.toByteArray();
      return flatten ? pinDeterminism(pdf) : pdf;
    }
  }

  /**
   * pagesToContent 迭代序钉版：PdfStamperImp.pagesToContent 是 PdfDictionary 键的 HashMap（PdfObject 不覆写
   * hashCode → identity hash），close 期 alterContents 按其迭代序给各页合并内容流分配对象号——identity hash 跨实例不定，同 JVM
   * 双渲染也字节漂移（Task 6 实证第 3 处泄漏，spike 面外；jvm1/jvm2 diff：页 1/页 2 内容流 对象号互换）。反射把该 HashMap 原位替换为
   * LinkedHashMap（HashMap 子类，类型可赋值）：迭代序 = flatFields 插入序（getAllFields 字符串键序，跨 JVM 确定）→ 字节确定。
   */
  private static void pinPageContentOrder(PdfStamper stamper) {
    try {
      Field impField = PdfStamper.class.getDeclaredField("stamper");
      impField.setAccessible(true);
      Object imp = impField.get(stamper);
      Field mapField = imp.getClass().getDeclaredField("pagesToContent");
      mapField.setAccessible(true);
      Map<?, ?> original = (Map<?, ?>) mapField.get(imp);
      Map<Object, Object> ordered = new LinkedHashMap<>(original);
      mapField.set(imp, ordered);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("pagesToContent 迭代序钉版失败（fail-fast，禁兜底）", e);
    }
  }

  /**
   * 确定性后处理（等长替换，字节数严格不变——PDF xref 偏移依赖字节位置）：
   *
   * <ol>
   *   <li>子集字体随机 tag（6 大写字母 + +NotoSerifSC）等长钉死为 {@link #PIN_TAG}——落点=Type0 BaseFont /
   *       DescendantFont BaseFont / FontDescriptor FontName 三处未压缩 dict（spike 定位面）
   *   <li>文件 trailer /ID 后半 16 字节等长钉死（前半承模板自带 ID，本身确定）
   * </ol>
   */
  private static byte[] pinDeterminism(byte[] pdf) {
    // tag 落点数不设下限：纯 ASCII 渲染无子集字体 → 0 落点合法（asciiOnly 回归锚）；
    // 3-tag 契约由 pinsLanded 测试在含 CJK 渲染上守卫。
    pinSubsetTags(pdf);
    pinTrailerIdSecondHalf(pdf);
    return pdf;
  }

  /** 子集 tag 等长替换（逐字节扫描未压缩 dict 区；返回替换处数）。 */
  private static int pinSubsetTags(byte[] pdf) {
    int replaced = 0;
    int limit = pdf.length - 7 - TAG_SUFFIX_ASCII.length;
    for (int i = 0; i <= limit; i++) {
      if (pdf[i + 6] != '+') {
        continue;
      }
      boolean upperAlpha = true;
      for (int j = 0; j < 6; j++) {
        if (pdf[i + j] < 'A' || pdf[i + j] > 'Z') {
          upperAlpha = false;
          break;
        }
      }
      if (!upperAlpha) {
        continue;
      }
      boolean suffixMatch = true;
      for (int j = 0; j < TAG_SUFFIX_ASCII.length; j++) {
        if (pdf[i + 7 + j] != TAG_SUFFIX_ASCII[j]) {
          suffixMatch = false;
          break;
        }
      }
      if (suffixMatch) {
        for (int j = 0; j < 6; j++) {
          pdf[i + j] = (byte) PIN_TAG.charAt(j);
        }
        replaced++;
        i += 6 + TAG_SUFFIX_ASCII.length;
      }
    }
    return replaced;
  }

  /** trailer /ID 后半 16 字节等长钉死（取最后一个 /ID[&lt;h1&gt;&lt;h2&gt;]，trailer 在文件尾部）。 */
  private static void pinTrailerIdSecondHalf(byte[] pdf) {
    int pos = indexOfLast(pdf, TRAILER_ID_PREFIX_ASCII);
    if (pos < 0) {
      throw new IllegalStateException("trailer /ID 形状缺失（fail-fast，禁兜底）");
    }
    int p = pos + TRAILER_ID_PREFIX_ASCII.length;
    while (p < pdf.length && isLowerHex(pdf[p])) {
      p++;
    }
    if (p >= pdf.length || pdf[p] != '>' || p == pos + TRAILER_ID_PREFIX_ASCII.length) {
      throw new IllegalStateException("trailer /ID 前半形状缺失（fail-fast，禁兜底）");
    }
    p++;
    if (p >= pdf.length || pdf[p] != '<') {
      throw new IllegalStateException("trailer /ID 后半开符缺失（fail-fast，禁兜底）");
    }
    p++;
    if (p + 32 > pdf.length) {
      throw new IllegalStateException("trailer /ID 后半长度不足（fail-fast，禁兜底）");
    }
    for (int j = 0; j < 32; j++) {
      if (!isLowerHex(pdf[p + j])) {
        throw new IllegalStateException("trailer /ID 后半非 hex（fail-fast，禁兜底）");
      }
    }
    for (int j = 0; j < 32; j++) {
      pdf[p + j] = (byte) PIN_ID_HEX.charAt(j);
    }
  }

  private static boolean isLowerHex(byte b) {
    return (b >= '0' && b <= '9') || (b >= 'a' && b <= 'f');
  }

  private static int indexOfLast(byte[] hay, byte[] needle) {
    for (int i = hay.length - needle.length; i >= 0; i--) {
      boolean match = true;
      for (int j = 0; j < needle.length; j++) {
        if (hay[i + j] != needle[j]) {
          match = false;
          break;
        }
      }
      if (match) {
        return i;
      }
    }
    return -1;
  }

  /** 域值 → PDF 字符串（Number 字面串接；List 换行连排）。 */
  private static String renderValue(FieldValue value) {
    if (value instanceof FieldValue.TextValue text) {
      return text.value();
    }
    if (value instanceof FieldValue.NumberValue number) {
      return String.valueOf(number.value());
    }
    if (value instanceof FieldValue.ListValue list) {
      StringBuilder sb = new StringBuilder();
      for (FieldValue item : list.items()) {
        if (sb.length() > 0) {
          sb.append('\n');
        }
        sb.append(renderValue(item));
      }
      return sb.toString();
    }
    throw new IllegalArgumentException("未知 FieldValue 类型（fail-fast）: " + value.getClass());
  }

  /** 模板全部 text 域名（AcroFields 全量枚举过滤）。 */
  private static List<String> textFieldNames(AcroFields form) {
    List<String> names = new ArrayList<>();
    for (String name : form.getAllFields().keySet()) {
      if (form.getFieldType(name) == AcroFields.FIELD_TYPE_TEXT) {
        names.add(name);
      }
    }
    return names;
  }

  private static byte[] loadFontBytes() {
    try (InputStream in = PrintKernel.class.getResourceAsStream(FONT_RESOURCE)) {
      if (in == null) {
        throw new IllegalStateException("CJK 字体资产缺失（fail-fast，禁兜底）: " + FONT_RESOURCE);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new IllegalStateException("CJK 字体资产读取失败: " + FONT_RESOURCE, e);
    }
  }
}
