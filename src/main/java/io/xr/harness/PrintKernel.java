package io.xr.harness;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.openpdf.text.pdf.AcroFields;
import org.openpdf.text.pdf.BaseFont;
import org.openpdf.text.pdf.PdfName;
import org.openpdf.text.pdf.PdfNumber;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.PdfStamper;

/**
 * 报告渲染内核——填域阶段（fn-ID: M01.F01.I01）。
 *
 * <p>OpenPDF AcroForm 填域：逐域 setField（值）+ setFieldProperty（textsize 逐域字号） + 直写 widget dict
 * /Q=1（3.0.6 setFieldProperty 无 q 分支）+ addSubstitutionFont （CJK 子集字体，Identity-H 嵌入）。模板几何（widget
 * Rect）与 DA 字号由 OpenPDF 运行时自解析——域即 SSOT，不读 coords（R8）。拍平（setFormFlattening） 与确定性（元数据钉版）归 Task
 * 6，同文件补齐；本类当前只做填域出字节。
 *
 * <p>契约：
 *
 * <ul>
 *   <li>fail-fast：模板缺域键 / 模板无 text 域 / 域值表空 / 字体资产缺失 / 字体字节非法 / setField 失败，一律 throw，不静默跳过（禁兜底铁律同源）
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

  /**
   * 填域渲染：模板 bytes + 域值表 + 配置 → 成品 bytes。
   *
   * <p>字体真源 classpath 资产（{@value #FONT_RESOURCE}），缺失即 throw（fail-fast）。
   *
   * @param templateBytes 单件 AcroForm 模板（版式 + 域一体）
   * @param fields 域名 → 值；只填给出的域，未知域键 throw
   * @param cfg 模板配置（逐域字号覆盖；可传空配置）
   * @return 未拍平的成品 PDF bytes（拍平归 Task 6）
   */
  public static byte[] renderReport(
      byte[] templateBytes, Map<String, FieldValue> fields, TemplateConfig cfg) throws IOException {
    return renderReport(templateBytes, fields, cfg, loadFontBytes());
  }

  /**
   * 字体 bytes 注入版（测试验证 fail-fast 路径用；正式面走 classpath 资产）。
   *
   * <p>package-private：测试同包直调。
   */
  static byte[] renderReport(
      byte[] templateBytes, Map<String, FieldValue> fields, TemplateConfig cfg, byte[] fontTtf)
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
      }
      // stamper.close() 已把成品写进缓冲流，此处返回。
      return out.toByteArray();
    }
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
