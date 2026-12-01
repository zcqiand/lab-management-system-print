package org.openpdf.text.pdf.parser;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.openpdf.text.pdf.CMapAwareDocumentFont;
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
    String decoded = decodeViaFont(string);
    // ParsedText 的宽度对 CID run 退化（宽度按原始字节逐字节查 metrics，2 字节 CID 全 miss → 宽 0）——
    // 既毒害本段 x1，更毒害 textMatrix 前进量：父类 displayPdfString 按
    // getUnscaledTextWidth（=getStringWidth(getFontCodes())，同源退化）前进 → CJK 段后 textMatrix 原地踏步，
    // 同串后继段（字体切换拆段）x0 全体左移（居中断言 bgbh 值0混排：0 与 值 同 x0，漏 9pt 前进）。
    // 解码后 unicode 逐字取宽（DocumentFont.metrics 以 unicode 为键，fillMetrics 实证）自算本段宽与前进量，
    // 公式与 ParsedText.getStringWidth 同形（fontSize/characterSpacing/wordSpacing/horizontalScaling
    // 全保留）。
    CMapAwareDocumentFont font = graphicsState().getFont();
    float fontSize = graphicsState().getFontSize();
    float width = 0f;
    for (int k = 0; k < decoded.length(); k++) {
      char c = decoded.charAt(k);
      float w = font.getWidth(c) / 1000f;
      float wordSpacing = Character.isSpaceChar(c) ? graphicsState().getWordSpacing() : 0f;
      width +=
          (w * fontSize + graphicsState().getCharacterSpacing() + wordSpacing)
              * graphicsState().getHorizontalScaling();
    }
    captures.add(new Capture(decoded, start.get(0), start.get(1), start.get(0) + width, fontSize));
    // 不调 super：其前进量取 getFontCodes() 的退化宽（本覆写的存在理由）。contextNames 侧由
    // capturePage 显式 push/pop 维持，textFragments 不消费（assembler 结果本透镜不读）。
    textMatrix = new Matrix(width, 0).multiply(textMatrix);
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
