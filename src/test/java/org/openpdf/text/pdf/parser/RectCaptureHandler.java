package org.openpdf.text.pdf.parser;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.openpdf.text.pdf.PdfDictionary;
import org.openpdf.text.pdf.PdfName;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.PdfString;

/**
 * 测试透镜（测试设施，不挂业务 ID；R11 逐域 rect 夹取法的捕获层）。
 *
 * <p>逐段捕获页内容流的文本段（文本 + bbox + 字号）——PdfContentTextExtractor 同款管线（Task 5 实证可解 Identity-H CJK），仅覆写
 * displayPdfString 加捕获。放本包原因：displayPdfString 与 Assembler 构造器均为 package-private，跨包不可覆写/不可实例化。
 *
 * <p>坐标=ParsedText start/end（textMatrix × graphics state CTM 合成后的 user space，y 自下而上）。
 */
public class RectCaptureHandler extends PdfContentTextExtractor {

  /** 单段捕获：文本、bbox（user space）、字号（Tf 生效值，拍平后=AP 里的实际绘制字号）。 */
  public static final class Capture {

    public final String text;
    public final float x0;
    public final float baseline;
    public final float x1;
    public final float fontSize;

    Capture(String text, float x0, float baseline, float x1, float fontSize) {
      this.text = text;
      this.x0 = x0;
      this.baseline = baseline;
      this.x1 = x1;
      this.fontSize = fontSize;
    }
  }

  public final List<Capture> captures = new ArrayList<>();

  public RectCaptureHandler(PdfReader reader) {
    super(new MarkedUpTextAssembler(reader));
  }

  @Override
  void displayPdfString(PdfString string) {
    ParsedText info = ParsedText.create(string, graphicsState(), textMatrix);
    Vector start = info.getStartPoint();
    Vector end = info.getEndPoint();
    captures.add(
        new Capture(
            decodeViaFont(string),
            start.get(0),
            start.get(1),
            end.get(0),
            graphicsState().getFontSize()));
    super.displayPdfString(string);
  }

  /**
   * 不走 {@code ParsedText.getText()}：其对 Identity-H 字体重包装的 IDENTITY_H2 PdfString 取原始字节时会经
   * PdfEncodings.convertToBytes(value, "IDENTITY_H2") → JDK 无此 charset →
   * UnsupportedEncodingException （3.0.6 缺陷，flatten 产物 CJK 段必炸）。改取内容流原始 CID bytes 直走字体 ToUnicode 解码
   * （CMapAwareDocumentFont.decode 按 hasUnicodeCMAP 自适应 1/2 字节），语义与 ParsedText.decode 一致。
   */
  private String decodeViaFont(PdfString string) {
    byte[] cid = string.getOriginalBytes();
    return graphicsState().getFont().decode(cid, 0, cid.length);
  }

  /** 单页捕获（reader 由调用方 try-with-resources 管理）。 */
  public static List<Capture> capturePage(PdfReader reader, int page) throws IOException {
    PdfDictionary pageDict = reader.getPageN(page);
    if (pageDict == null) {
      throw new IllegalStateException("探针：页不存在 " + page);
    }
    PdfDictionary resources = pageDict.getAsDict(PdfName.RESOURCES);
    RectCaptureHandler handler = new RectCaptureHandler(reader);
    byte[] content =
        PdfContentStreamHandler.getContentBytesFromPdfObjectStatic(pageDict.get(PdfName.CONTENTS));
    // 父类 displayPdfString 走 contextNames.peek()——空栈即 EmptyStackException；capture 透镜不消费
    // assembler 产物，仍须推一个上下文保持管线状态一致。
    handler.pushContext("probe");
    handler.processContent(content, resources);
    handler.popContext();
    return handler.captures;
  }
}
