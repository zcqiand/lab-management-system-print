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
import org.openpdf.text.pdf.PdfArray;
import org.openpdf.text.pdf.PdfFormField;
import org.openpdf.text.pdf.PdfName;
import org.openpdf.text.pdf.PdfNumber;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.PdfStamper;

/**
 * 报告渲染内核——填域 + 拍平 + 确定性（fn-ID: M01.F01.I01 填域 / M01.F01.I02 拍平与确定性）。
 *
 * <p>OpenPDF AcroForm 填域：逐域 setField（值）+ setFieldProperty（textsize 逐域字号） + 直写 /Q=1（widget dict 与
 * merged 快照双写——merged 是构建期快照，setField 内 getAppearance 只读快照）+ addSubstitutionFont （CJK
 * 子集字体，Identity-H 嵌入）。模板几何（widget Rect）与 DA 字号由 OpenPDF 运行时自解析——域即 SSOT，不读 coords（R8）。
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
 *   <li>TemplateConfig 含 daFontSizes（可选逐域字号覆盖）与 pageCenterTags（R17 页心居中名单）：manifest pageCenterTags
 *       → registry → kernel 全链贯通，仅 jgmc/bgmc 两域页心居中；R8 的 baselines 仍是 P 路线残留， 不实现
 *   <li>FieldValue = String | Number | List&lt;FieldValue&gt;（值类型收敛随 Task 9 契约登记定案）
 *   <li>只填调用方给出的域；模板其余域不触碰（空值约定归 Task 9 registry 面）
 * </ul>
 */
public final class PrintKernel {

  private PrintKernel() {}

  /**
   * 模板配置（R8 形状 + R17 页心居中名单分量 + 2026-12-02 修复批 titleField 分量）。
   *
   * @param daFontSizes 逐域字号可选覆盖（域名 → pt）。DA 自带字号全保留，不拍默认—— 只覆写本表点名的域。
   * @param pageCenterTags 页心居中域名单（可选；语义=nextjs pdfReportRender.ts PAGE_CENTER_TAGS：Rect 横向归一化整页宽带
   *     [0,pageW] 后行宽在页宽内居中，轴=页心）。名单内域不在模板 → renderReport fail-fast。
   * @param titleField 文档 /Title 取值域（可选；manifest titleField 语义）。null/blank = 未声明 → 不设 /Title； 声明且
   *     fields 含该键 → /Title = 该域值（渲染面 /Title=报告编号）；声明但 fields 缺该键 → 不设、不报错。
   */
  public record TemplateConfig(
      Map<String, Double> daFontSizes, List<String> pageCenterTags, String titleField) {

    public TemplateConfig {
      daFontSizes = daFontSizes == null ? Map.of() : Map.copyOf(daFontSizes);
      pageCenterTags = pageCenterTags == null ? List.of() : List.copyOf(pageCenterTags);
      titleField = titleField == null || titleField.isBlank() ? null : titleField;
    }

    /** 兼容构造（R8 调用形不变：只给字号覆盖）。 */
    public TemplateConfig(Map<String, Double> daFontSizes) {
      this(daFontSizes, List.of());
    }

    /** 兼容构造（R17 调用形不变：字号覆盖 + 页心居中名单）。 */
    public TemplateConfig(Map<String, Double> daFontSizes, List<String> pageCenterTags) {
      this(daFontSizes, pageCenterTags, null);
    }

    public TemplateConfig() {
      this(Map.of(), List.of(), null);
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

  /**
   * 值文本默认字号（pt）——2026-12-01 目检字号红钉定。模板实测：静态标签 10.45pt（PyMuPDF span size）， text 域 DA 众数
   * 10.5×68（与标签同档=目检红人群）；钉 9.0=比标签小半档，同时与模板自带 9pt 数字域同档。
   */
  static final float DEFAULT_VALUE_FONT_SIZE = 9.0f;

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
      List<String> unknownTags = new ArrayList<>(cfg.pageCenterTags());
      unknownTags.removeAll(textFields);
      if (!unknownTags.isEmpty()) {
        throw new IllegalArgumentException(
            "pageCenterTags 含模板不存在的域（fail-fast，禁兜底）: " + unknownTags);
      }
      // 值字号钉定基准：模板 text 域 DA /Tf 字号众数（boilerplate 默认档指纹）。取自未变形的模板——
      // 须在任何 setFieldProperty 改 DA 之前，否则基准被自己的钉定污染。
      float modalDa = modalDaSize(reader.getAcroFields(), textFields);
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      try (PdfStamper stamper = new PdfStamper(reader, out)) {
        AcroFields form = stamper.getAcroFields();
        BaseFont cjk =
            BaseFont.createFont(
                FONT_KEY, BaseFont.IDENTITY_H, BaseFont.EMBEDDED, false, fontTtf, null);
        form.addSubstitutionFont(cjk);
        for (Map.Entry<String, FieldValue> entry : fields.entrySet()) {
          String name = entry.getKey();
          // 逐域字号：cfg 点名的域覆写 textsize 最优先（Float 形传入——setFieldProperty 契约）；
          // 未点名域走值字号钉定（2026-12-01 目检字号红）：DA 缺省/0 → 内核默认 9pt；
          // DA=模板众数档（boilerplate 默认，10.5 与标签 10.45 同档=目检红人群）→ 钉内核默认取代
          // boilerplate；非众数刻意 DA（9/12/16）保留不缩（R8「不拍默认」收窄为「不拍刻意 DA」）
          Double fs = cfg.daFontSizes().get(name);
          float effectiveSize;
          if (fs != null) {
            effectiveSize = fs.floatValue();
            form.setFieldProperty(name, "textsize", Float.valueOf(effectiveSize), null);
          } else {
            float daSize = daTfSize(form.getFieldItem(name));
            if (daSize <= 0 || Math.abs(daSize - modalDa) < 0.01f) {
              effectiveSize = DEFAULT_VALUE_FONT_SIZE;
              form.setFieldProperty(name, "textsize", Float.valueOf(DEFAULT_VALUE_FONT_SIZE), null);
            } else {
              effectiveSize = daSize;
            }
          }
          // 页心居中（R17，轮 2 翻案）：仅 cfg.pageCenterTags 名单内域（nextjs PAGE_CENTER_TAGS 语义逐字）——
          // Rect 横向归一化整页宽带 [0,pageW]（jgmc 建库遗留 Rect [301.2,751.2] 超页宽，rect 中心居中把值推到
          // 页右侧，2026-12-01 目检红二实锤），再 /Q=1 widget dict 与 merged 快照双写（快照指纹承轮 1）。
          // 行宽在页宽内居中 → 行中心=页心。其余域不写 /Q，回落模板 DA 默认左对齐（用户令：只居中名单内两域）。
          if (cfg.pageCenterTags().contains(name)) {
            float[] pos = form.getFieldPositions(name);
            if (pos == null || pos.length < 5) {
              throw new IllegalStateException("页心居中域 rect 缺失（fail-fast，禁兜底）: " + name);
            }
            float pageW = reader.getPageSize((int) pos[0]).getWidth();
            PdfArray band = new PdfArray(new float[] {0f, pos[2], pageW, pos[4]});
            AcroFields.Item item = form.getFieldItem(name);
            for (int i = 0; i < item.size(); i++) {
              item.getWidget(i).put(PdfName.RECT, band);
              item.getMerged(i).put(PdfName.RECT, band);
              item.getWidget(i).put(PdfName.Q, new PdfNumber(1));
              item.getMerged(i).put(PdfName.Q, new PdfNumber(1));
            }
          }
          // 值超宽自动换行（2026-12-02 修复批 ②）：按值超宽判定——9pt（实际生效字号）字宽量测
          // > widget rect 宽（−两侧边距）才设 multiline（/Ff bit13），短值零触碰（字节等价前提）。
          // /Ff 双写 widget dict + merged 快照（spike 实锤：setField 只读 merged 生成外观，
          // 但 setField 后快照重建会丢 dict-only/merged-only 单写——/Q 双写指纹同款）。
          String value = renderValue(entry.getValue());
          // R23（2026-12-02 修复批 ④）：窄域超长值字号步进缩减——先于 multiline 判定；
          // 生效字号步进至换行外观装进 widget 高，缩后仍超宽才设 /Ff（短值零触碰）。
          float fitted = fitFontSize(cjk, value, effectiveSize, form.getFieldPositions(name));
          if (fitted < effectiveSize) {
            effectiveSize = fitted;
            form.setFieldProperty(name, "textsize", Float.valueOf(effectiveSize), null);
          }
          if (isOverwide(cjk, value, effectiveSize, form.getFieldPositions(name))) {
            applyMultilineFlag(form.getFieldItem(name));
            // multiline 折行块垂直居中（2026-12-03 用户令）：OpenPDF multiline 外观天生顶锚
            // （TextField.java multiline 分支 h=boxH−bw2−extraMarginTop，首基线=offsetX+h−BBOXURY
            // → 折行块钉盒顶、下方空白；红目击：2 行块墨迹顶隙 −4.6 vs 底隙 39.4）。extraMarginTop=dy
            // 直入 h → 整块下移 dy=(rectH−块高)/2；块高与折行判定同模型（wrappedLineCount×fs×
            // AWT_ASCENT，fitFontSize 同款）。**用后即复位**：单行分支同样消费 extraMarginTop
            // （drawText y=offsetY−extraMarginTop），不复位=后续所有单行域下坠。
            float[] mpos = form.getFieldPositions(name);
            if (mpos != null && mpos.length >= 5) {
              float rectW = mpos[3] - mpos[1];
              float rectH = mpos[4] - mpos[2];
              float leadingFactor = cjk.getFontDescriptor(BaseFont.AWT_ASCENT, 1);
              if (rectW > 0 && rectH > 0 && leadingFactor > 0) {
                int n =
                    wrappedLineCount(cjk, value, rectW - MULTILINE_WIDTH_MARGIN_PT, effectiveSize);
                float dy = Math.max(0f, (rectH - n * effectiveSize * leadingFactor) / 2f);
                form.setExtraMargin(0f, dy);
              }
            }
          }
          boolean ok = form.setField(name, value);
          form.setExtraMargin(0f, 0f);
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
          // /Title=报告编号（2026-12-02 修复批 ③）：cfg.titleField 声明且 fields 含该键 →
          // 设 /Title=域值（浏览器 PDF 查看器标签显示报告编号而非 blob UUID）；未声明或键缺 →
          // 不设（保持现状，不报错）。Title 值 = 域值本身 → 双渲染确定性不破。
          String titleField = cfg.titleField();
          if (titleField != null && fields.containsKey(titleField)) {
            pinned.put("Title", renderValue(fields.get(titleField)));
          }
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
   *
   * <p><b>openpdf 升版风险</b>：本钉依赖 PdfStamperImp.pagesToContent 为 identity-hash HashMap
   * 这一<b>内部实现结构</b> （反射取 PdfStamper.stamper 私有字段 + 同名 map 字段，双反射），openpdf 升版若改字段名 / 改 Map 实现 / 改
   * close 期 alterContents 分配序，字节确定性即失效——<b>每次 openpdf 升版必须复跑确定性双渲染比对（jvm1/jvm2 + 跨 JVM）</b>， 不通过即回本
   * javadoc 重审钉法。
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

  /** multiline 判定边距（pt，两侧合计）：值宽 > rect 宽 − 本值 才设 /Ff bit13。 */
  static final float MULTILINE_WIDTH_MARGIN_PT = 4f;

  /**
   * 值超宽判定（2026-12-02 修复批 ②）：按实际生效字号量测值宽（换行拆行取最宽行——ListValue 多行值逐行独立判定）， 超出 widget rect 宽（−{@link
   * #MULTILINE_WIDTH_MARGIN_PT} 边距）→ 须 multiline。rect 缺失/退化 → false （不设标志，回落单行原样）。
   */
  static boolean isOverwide(BaseFont cjk, String value, float fontSize, float[] pos) {
    if (pos == null || pos.length < 5) {
      return false;
    }
    float rectWidth = pos[3] - pos[1];
    if (rectWidth <= 0) {
      return false;
    }
    float valueWidth = 0f;
    for (String line : value.split("\n", -1)) {
      valueWidth = Math.max(valueWidth, cjk.getWidthPoint(line, fontSize));
    }
    return valueWidth > rectWidth - MULTILINE_WIDTH_MARGIN_PT;
  }

  /**
   * R23 floor（2026-12-02 修复批 ④，控制器裁定）：窄域超长值字号步进缩减下限——6.0pt 以下不再缩，接受 OpenPDF 外观 垂直裁剪（检测报告值必须可见，缩字号是
   * PDF 表单标准行为；超出 widget 高扩行会叠邻行更不可取）。
   */
  static final float MIN_VALUE_FONT_SIZE = 6.0f;

  /** R23 步进粒度：0.5pt/步（控制器裁定 R23）。 */
  static final float FONT_SIZE_STEP = 0.5f;

  /**
   * 窄域超长值字号步进缩减（R23）：从生效字号起按 {@link #FONT_SIZE_STEP} 步进向下缩，直到换行外观（OpenPDF 折行模型：折行宽 = rect 宽 −{@link
   * #MULTILINE_WIDTH_MARGIN_PT}；行 leading = fs×AWT_ASCENT（NotoSerifSC 实测 1.151，实装探针在案：62.1pt 盒高 9pt
   * 容 6 行恰在边界）恰好装进 widget 高——即 lineCount×fs×AWT_ASCENT ≤ rectH。floor 仍装不下 → 返回 floor（接受外观垂直裁剪）。
   *
   * <p>装得下的值恒返回原字号——零触碰面（字节等价确定性前提）。rect 缺失/退化 → 原字号。
   */
  static float fitFontSize(BaseFont cjk, String value, float fontSize, float[] pos) {
    if (pos == null || pos.length < 5) {
      return fontSize;
    }
    float rectW = pos[3] - pos[1];
    float rectH = pos[4] - pos[2];
    if (rectW <= 0 || rectH <= 0) {
      return fontSize;
    }
    float leadingFactor = cjk.getFontDescriptor(BaseFont.AWT_ASCENT, 1);
    if (leadingFactor <= 0) {
      return fontSize;
    }
    float fs = fontSize;
    while (fs > MIN_VALUE_FONT_SIZE
        && wrappedLineCount(cjk, value, rectW - MULTILINE_WIDTH_MARGIN_PT, fs) * fs * leadingFactor
            > rectH) {
      fs = Math.max(MIN_VALUE_FONT_SIZE, fs - FONT_SIZE_STEP);
    }
    return fs;
  }

  /**
   * OpenPDF 折行模型行数：值按 \n 分段；段内贪心逐字累计字宽（{@link BaseFont#getWidthPoint}），超 {@code wrapWidth} 即折行。与内核
   * multiline 外观生成同折行宽语义（rect 宽 −{@link #MULTILINE_WIDTH_MARGIN_PT}）。
   */
  static int wrappedLineCount(BaseFont cjk, String value, float wrapWidth, float fontSize) {
    int total = 0;
    for (String para : value.split("\n", -1)) {
      if (para.isEmpty()) {
        total++;
        continue;
      }
      int lines = 1;
      float acc = 0;
      int i = 0;
      while (i < para.length()) {
        int cp = para.codePointAt(i);
        String ch = String.valueOf(Character.toChars(cp));
        float w = cjk.getWidthPoint(ch, fontSize);
        if (acc + w > wrapWidth) {
          lines++;
          acc = w;
        } else {
          acc += w;
        }
        i += ch.length();
      }
      total += lines;
    }
    return total;
  }

  /**
   * multiline 标志双写（/Ff bit13 = {@link PdfFormField#FF_MULTILINE}）：widget dict + merged 快照 双写——spike
   * 实锤 setField 只读 merged 生成换行外观，但 setField 后快照重建会丢单写面 （merged-only 或 widget-only 皆丢）——与 /Q 双写指纹同款。
   */
  private static void applyMultilineFlag(AcroFields.Item item) {
    for (int i = 0; i < item.size(); i++) {
      int cur = 0;
      PdfNumber existing = item.getMerged(i).getAsNumber(PdfName.FF);
      if (existing != null) {
        cur = existing.intValue();
      }
      PdfNumber flagged = new PdfNumber(cur | PdfFormField.FF_MULTILINE);
      item.getWidget(i).put(PdfName.FF, flagged);
      item.getMerged(i).put(PdfName.FF, flagged);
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

  /**
   * 子集 tag 等长替换（逐字节扫描未压缩 dict 区；返回替换处数）。
   *
   * <p><b>前提注</b>：本钉是<b>全文件字节扫描</b>，不是 dict 结构感知——凡「6 大写字母 + +NotoSerifSC」形状的字节串一律
   * 改写，域值文本若恰好渲染出该形状（需 6 个连续大写 ASCII 大写字母紧跟字面 +NotoSerifSC）存在误伤窗口（值被等长改写成 {@link
   * #PIN_TAG}）。概率极低（业务域值无此形状先例），升级字体/换字体资产时不必复查本前提；改写范围与等长性见 {@link #pinDeterminism}。
   */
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

  /**
   * 模板 text 域 DA /Tf 字号众数（boilerplate 默认档指纹）。并列时取字号更小者——跨 JVM 确定性（与本仓 确定性链同源纪律：不依赖 getAllFields 的
   * HashMap 键序）。全模板 DA 缺省/0 → 返回 -1（无众数档，钉定只作用于缺省域）。
   */
  static float modalDaSize(AcroFields form, List<String> textFields) {
    Map<Float, Integer> hist = new HashMap<>();
    float best = -1f;
    int bestN = 0;
    for (String name : textFields) {
      float s = daTfSize(form.getFieldItem(name));
      if (s <= 0) {
        continue;
      }
      int n = hist.merge(s, 1, Integer::sum);
      if (n > bestN || (n == bestN && s < best)) {
        bestN = n;
        best = s;
      }
    }
    return best;
  }

  /** 域 merged dict DA /Tf 的字号；DA 缺省或无 /Tf 或字号 ≤0 → -1。 */
  static float daTfSize(AcroFields.Item item) {
    if (item == null || item.size() == 0) {
      return -1f;
    }
    org.openpdf.text.pdf.PdfString da =
        item.getMerged(0).getAsString(org.openpdf.text.pdf.PdfName.DA);
    String s = da == null ? "" : da.toString();
    java.util.regex.Matcher m =
        java.util.regex.Pattern.compile("(\\d+(?:\\.\\d+)?)\\s+Tf").matcher(s);
    if (!m.find()) {
      return -1f;
    }
    float size = Float.parseFloat(m.group(1));
    return size > 0 ? size : -1f;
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
