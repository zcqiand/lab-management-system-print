package io.xr.harness;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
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

  /** 89 域全填「值N混排」（N=升序索引；探针字面全模板唯一）。 */
  static Map<String, PrintKernel.FieldValue> fill89() throws IOException {
    List<String> names = textFieldNames(templateBytes());
    Map<String, PrintKernel.FieldValue> fields = new TreeMap<>();
    for (int i = 0; i < names.size(); i++) {
      fields.put(names.get(i), PrintKernel.FieldValue.of("值" + i + "混排"));
    }
    return fields;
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
          if (rect.contains((c.x0 + c.x1) / 2.0, c.baseline)) {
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
