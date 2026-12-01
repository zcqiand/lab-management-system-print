package io.xr.harness;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.openpdf.text.pdf.AcroFields;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.parser.RectCaptureHandler;
import org.openpdf.text.pdf.parser.RectCaptureHandler.Capture;

/**
 * 内核测试透镜（测试设施，不挂业务 ID）：模板 rect SSOT + 产物逐域 rect 夹取提取（R11 正解法）。
 *
 * <p>拍平产物里值文本已并入页内容流——按模板域 rect（域即 SSOT，R8）±2pt 夹取，命中过滤=夹取框 contains 文本段 x 中心与基线 y。捕获层用 {@link
 * RectCaptureHandler}（PdfContentTextExtractor 同款管线，Task 5 实证 可解 Identity-H CJK；PdfTextLocator
 * 管线对本模板全 0 命中，弃用）。文本匹配=段文本（空白归一）contains 探针字面；禁朴素全文计数（断行伪象与邻域串扰防线同源）。
 *
 * <p>所有 reader 一律 try-with-resources（Task 5 审查 Minor 同源纪律）。
 */
final class KernelLens {

  private KernelLens() {}

  static final String TEMPLATE_RESOURCE = "/print/templates/105_混凝土抗压强度检测报告.pdf";

  /** 夹取外扩（pt）——probe-flatten-verify 同款。 */
  private static final float CLIP_PAD_PT = 2f;

  private static final Pattern TF_SIZE = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s+Tf");

  /** 模板域 rect（user space，y 自下而上；域即 SSOT）。 */
  record FieldRect(int page, float x0, float y0, float x1, float y1) {

    boolean contains(double cx, double cy) {
      return cx >= x0 - CLIP_PAD_PT
          && cx <= x1 + CLIP_PAD_PT
          && cy >= y0 - CLIP_PAD_PT
          && cy <= y1 + CLIP_PAD_PT;
    }

    /**
     * 段与框相交（基线落在框 y 带 ±pad 且横向 [segX0,segX1] 与框 x 带 overlap ±pad）——居中对齐下宽值
     * 对称溢出域框是合法形态，中心判据会把溢出段误筛掉，夹取计数/范围用本判据。
     */
    boolean intersects(float segX0, float segX1, float baseline) {
      return baseline >= y0 - CLIP_PAD_PT
          && baseline <= y1 + CLIP_PAD_PT
          && segX1 >= x0 - CLIP_PAD_PT
          && segX0 <= x1 + CLIP_PAD_PT;
    }
  }

  static byte[] resource(String path) throws IOException {
    try (InputStream in = KernelLens.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("缺测试资源 " + path);
      }
      return in.readAllBytes();
    }
  }

  static byte[] templateBytes() throws IOException {
    return resource(TEMPLATE_RESOURCE);
  }

  /** 模板全部 text 域名（升序，测试内确定性）。 */
  static List<String> textFieldNames(byte[] pdf) throws IOException {
    try (PdfReader reader = new PdfReader(pdf)) {
      AcroFields form = reader.getAcroFields();
      List<String> names = new ArrayList<>();
      for (String name : form.getAllFields().keySet()) {
        if (form.getFieldType(name) == AcroFields.FIELD_TYPE_TEXT) {
          names.add(name);
        }
      }
      Collections.sort(names);
      return names;
    }
  }

  /** 模板全部 text 域 rect（升序序号 ↔ fill89 的「值N混排」索引一一对应）。 */
  static Map<String, FieldRect> fieldRects(byte[] pdf) throws IOException {
    Map<String, FieldRect> rects = new TreeMap<>();
    try (PdfReader reader = new PdfReader(pdf)) {
      AcroFields form = reader.getAcroFields();
      for (String name : textFieldNames(pdf)) {
        float[] pos = form.getFieldPositions(name);
        if (pos == null || pos.length < 5) {
          throw new IllegalStateException("探针：域 rect 缺失 " + name);
        }
        rects.put(name, new FieldRect((int) pos[0], pos[1], pos[2], pos[3], pos[4]));
      }
      return rects;
    }
  }

  /** 89 域全填探针值（N=升序索引；窄域自动降为短探针，见 {@link #probe89}）。 */
  static Map<String, PrintKernel.FieldValue> fill89() throws IOException {
    List<String> names = textFieldNames(templateBytes());
    Map<String, KernelLens.FieldRect> rects = fieldRects(templateBytes());
    Map<String, PrintKernel.FieldValue> fields = new TreeMap<>();
    for (int i = 0; i < names.size(); i++) {
      fields.put(names.get(i), PrintKernel.FieldValue.of(probe89(rects, names.get(i), i)));
    }
    return fields;
  }

  /**
   * fill89 探针字面（2026-12-02 修复批 ② 同步适配）：默认「值N混排」；窄域（9pt 估宽超 rect 宽 −4pt 边距，与内核 isOverwide
   * 同判据不同码）降为「值N」短探针——修复批后超宽探针会被内核折行，minimalWindow 单基线窗口假设不成立， 逐域字号/左对齐断言需要单行探针。
   */
  static String probe89(Map<String, FieldRect> rects, String name, int i) {
    String full = "值" + i + "混排";
    FieldRect r = rects.get(name);
    float w = 0f;
    for (int k = 0; k < full.length(); k++) {
      w += full.charAt(k) > 127 ? 9f : 4.5f;
    }
    return w > (r.x1() - r.x0()) - 4f ? "值" + i : full;
  }

  /**
   * rect 夹取计数：几何命中（段 x 中心与基线 y 落在域 rect±2pt）文本段拼接（保持阅读序），空白归一后数探针字面
   * 非重叠出现次数——0=漏印，2=双渲染；断行伪象免疫（值在窄域内折行拆段不误判）。
   *
   * @param pdf 待测产物 bytes
   * @param rect 模板域 rect（SSOT）
   * @param needle 探针字面（调用方传域内唯一串，如「值N混排」）
   */
  static int countInRect(byte[] pdf, FieldRect rect, String needle) throws IOException {
    try (PdfReader reader = new PdfReader(pdf)) {
      StringBuilder hay = new StringBuilder();
      for (int page = 1; page <= reader.getNumberOfPages(); page++) {
        for (Capture c : RectCaptureHandler.capturePage(reader, page)) {
          if (rect.intersects(c.x0, c.x1, c.baseline)) {
            hay.append(c.text);
          }
        }
      }
      String compact = hay.toString().replaceAll("\\s+", "");
      String probe = needle.replaceAll("\\s+", "");
      int n = 0;
      int i = 0;
      while ((i = compact.indexOf(probe, i)) >= 0) {
        n++;
        i += probe.length();
      }
      return n;
    }
  }

  /**
   * rect 夹取的值文本水平范围：几何命中（段与框相交）且与探针字面相关（共享 2-gram 或整含/ 整含于探针）的段，按基线分组，组内取 concat
   * 含探针字面的最窄连续段窗（最小包含窗口）的首尾——居中断言用。
   *
   * <p>最小包含窗口防串扰：居中排版下邻域他域值的尾段可 1pt 触入本域夹取带（p0_dbz 实锤：他域「混排」段 x1=480.94 触入带 479.9），整组 concat
   * 仍含探针但范围被拉低 9pt+；最窄窗口把串扰段排除在首尾之外。
   *
   * @return {minX0, maxX1}；无命中返回 {+MAX, -MAX} 由调用方判空
   */
  static float[] extentInRect(byte[] pdf, FieldRect rect, String needle) throws IOException {
    List<Capture> window = minimalWindow(pdf, rect, needle);
    return window == null
        ? new float[] {Float.MAX_VALUE, -Float.MAX_VALUE}
        : new float[] {window.get(0).x0, window.get(window.size() - 1).x1};
  }

  /**
   * rect 夹取的值文本实际渲染字号：取最小包含窗口（同 {@link #extentInRect}）的段字号（值链各段同 Tf，不均即探针缺陷 fail-fast）。
   *
   * @return 渲染字号 pt
   */
  static float sizeInRect(byte[] pdf, FieldRect rect, String needle) throws IOException {
    List<Capture> window = minimalWindow(pdf, rect, needle);
    if (window == null) {
      throw new IllegalStateException("值文本未被透镜捕获: " + needle);
    }
    float size = window.get(0).fontSize;
    for (Capture c : window) {
      if (Math.abs(c.fontSize - size) > 0.01f) {
        throw new IllegalStateException("值链段字号不均（探针缺陷）: " + needle);
      }
    }
    return size;
  }

  /**
   * 最小包含窗口：rect 夹取（段与框相交）+ 探针相关性（2-gram 共享或整含/整含于）的段按基线分组，组内 x0 升序后按窗口宽升序找 concat
   * 含探针字面（空白归一）的最窄连续段窗。
   *
   * @return 窗口段列表（阅读序）；无命中 null
   */
  private static List<Capture> minimalWindow(byte[] pdf, FieldRect rect, String needle)
      throws IOException {
    String compact = needle.replaceAll("\\s+", "");
    Set<String> grams = new HashSet<>();
    for (int i = 0; i + 2 <= compact.length(); i++) {
      grams.add(compact.substring(i, i + 2));
    }
    try (PdfReader reader = new PdfReader(pdf)) {
      Map<Float, List<Capture>> byBaseline = new TreeMap<>();
      for (int page = 1; page <= reader.getNumberOfPages(); page++) {
        for (Capture c : RectCaptureHandler.capturePage(reader, page)) {
          if (!rect.intersects(c.x0, c.x1, c.baseline)) {
            continue;
          }
          String s = c.text.replaceAll("\\s+", "");
          if (s.isEmpty()) {
            continue;
          }
          boolean related =
              s.contains(compact)
                  || compact.contains(s)
                  || grams.stream().anyMatch(g -> s.contains(g));
          if (!related) {
            continue;
          }
          byBaseline
              .computeIfAbsent(Math.round(c.baseline * 10f) / 10.0f, k -> new ArrayList<>())
              .add(c);
        }
      }
      for (List<Capture> group : byBaseline.values()) {
        group.sort(Comparator.comparingDouble(c -> c.x0));
        int n = group.size();
        for (int len = 1; len <= n; len++) {
          for (int i = 0; i + len <= n; i++) {
            int j = i + len - 1;
            StringBuilder sb = new StringBuilder();
            for (int k = i; k <= j; k++) {
              sb.append(group.get(k).text);
            }
            if (sb.toString().replaceAll("\\s+", "").contains(compact)) {
              return group.subList(i, j + 1);
            }
          }
        }
      }
      return null;
    }
  }

  /**
   * rect 夹取捕获：返回几何命中的文本段（含字号——逐域字号断言用）。段级 contains 匹配，窄域折行拆段的 探针请改用 {@link #countInRect}。
   *
   * @param pdf 待测产物 bytes
   * @param rect 模板域 rect（SSOT）
   * @param needle 探针字面（须整段可见，如短 CJK 串「字号锚」）
   */
  static List<Capture> findInRect(byte[] pdf, FieldRect rect, String needle) throws IOException {
    String compact = needle.replaceAll("\\s+", "");
    try (PdfReader reader = new PdfReader(pdf)) {
      List<Capture> hits = new ArrayList<>();
      for (int page = 1; page <= reader.getNumberOfPages(); page++) {
        for (Capture c : RectCaptureHandler.capturePage(reader, page)) {
          if (!c.text.replaceAll("\\s+", "").contains(compact)) {
            continue;
          }
          if (rect.contains((c.x0 + c.x1) / 2.0, c.baseline)) {
            hits.add(c);
          }
        }
      }
      return hits;
    }
  }

  /** 域 merged dict 的 DA 字号（建库期钉入）。 */
  static float daSize(byte[] pdf, String field) throws IOException {
    try (PdfReader reader = new PdfReader(pdf)) {
      AcroFields form = reader.getAcroFields();
      AcroFields.Item item = form.getFieldItem(field);
      if (item == null || item.size() == 0) {
        throw new IllegalStateException("探针：域不存在 " + field);
      }
      org.openpdf.text.pdf.PdfString da =
          item.getMerged(0).getAsString(org.openpdf.text.pdf.PdfName.DA);
      String s = da == null ? "" : da.toString();
      Matcher m = TF_SIZE.matcher(s);
      if (!m.find()) {
        throw new IllegalStateException("探针：域 DA 无字号 " + field);
      }
      return Float.parseFloat(m.group(1));
    }
  }

  static int count(String hay, String needle) {
    int n = 0;
    int i = 0;
    while ((i = hay.indexOf(needle, i)) >= 0) {
      n++;
      i += needle.length();
    }
    return n;
  }
}
