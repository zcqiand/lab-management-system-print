package io.xr.harness;

import com.fasterxml.jackson.databind.JsonNode;
import io.xr.harness.GlobalExceptionHandler.FieldSchemaMismatchException;
import io.xr.harness.GlobalExceptionHandler.TemplateNotFoundException;
import io.xr.harness.auth.AuthConfig;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 契约面（Task 9 shared 契约照此登记）：
 *
 * <pre>
 * POST /api/print/render   {templateCode, fields} → 200 application/pdf
 *                          400 FIELD_SCHEMA_MISMATCH {code,message,missingKeys[]}
 *                          404 TEMPLATE_NOT_FOUND {code,message}
 * GET  /api/print/templates → 200 TemplateManifestItem[]
 * GET  /api/print/templates/{code}/schema → 200 {code, fieldKeys} | 404
 * 鉴权：全端点 requireTenant；401/403 家族标准形状（AuthConfig）
 * </pre>
 *
 * <p>fields 是不透明 map：值 = string | number | array（契约 A 案）。DTO 映射面（JsonNode → FieldValue）：textual →
 * TextValue / number → NumberValue / array → ListValue 递归；boolean/null/object → 400
 * BAD_REQUEST（IllegalArgumentException 家族形状）。键对账归 registry.validateFields（对称差 fail-fast，先于渲染给全量对账）。
 */
@RestController
@RequestMapping("/api/print")
public class PrintController {

  private final TemplateRegistry registry;

  public PrintController(TemplateRegistry registry) {
    this.registry = registry;
  }

  /**
   * render（M01.F03.I01）：模板 bytes + 域值表 → 拍平成品 PDF。
   *
   * @param req templateCode + fields（不透明 map）
   * @param jwt resource server 解出的 Bearer token（requireTenant 短路面）
   */
  @PostMapping(value = "/render", produces = MediaType.APPLICATION_PDF_VALUE)
  public ResponseEntity<byte[]> render(
      @RequestBody RenderRequest req, @AuthenticationPrincipal Jwt jwt) {
    AuthConfig.requireTenant(jwt);
    TemplateRegistry.TemplateEntry entry =
        registry
            .get(req.templateCode())
            .orElseThrow(
                () ->
                    new TemplateNotFoundException(
                        "template code not found: " + req.templateCode()));
    Set<String> provided = req.fields() == null ? Set.of() : req.fields().keySet();
    List<String> missing = registry.validateFields(req.templateCode(), provided);
    if (!missing.isEmpty()) {
      throw new FieldSchemaMismatchException(missing);
    }
    byte[] pdf;
    try {
      pdf =
          PrintKernel.renderReport(
              entry.templateBytes(),
              toFieldValues(req.fields()),
              new PrintKernel.TemplateConfig(
                  Map.of(),
                  registry.pageCenterTags(req.templateCode()),
                  registry.titleField(req.templateCode())));
    } catch (IOException e) {
      // 内核渲染期 IO 异常（模板 bytes 常驻已验，正常面不触达）——500 INTERNAL_ERROR 形状（GlobalExceptionHandler）。
      throw new IllegalStateException("渲染失败（fail-fast）: " + req.templateCode(), e);
    }
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).body(pdf);
  }

  /** templates（M01.F03.I02）：manifest 清单（装载序）。 */
  @GetMapping("/templates")
  public List<TemplateRegistry.TemplateManifestItem> templates(@AuthenticationPrincipal Jwt jwt) {
    AuthConfig.requireTenant(jwt);
    return registry.list();
  }

  /** schema（M01.F03.I02）：模板 fieldKeys（升序，启动期从 PDF AcroForm text 域派生）。 */
  @GetMapping("/templates/{code}/schema")
  public SchemaResponse schema(@PathVariable String code, @AuthenticationPrincipal Jwt jwt) {
    AuthConfig.requireTenant(jwt);
    registry
        .get(code)
        .orElseThrow(() -> new TemplateNotFoundException("template code not found: " + code));
    return new SchemaResponse(code, registry.fieldKeys(code));
  }

  /** render 请求体 DTO。 */
  public record RenderRequest(String templateCode, Map<String, JsonNode> fields) {

    public RenderRequest {
      templateCode = templateCode == null ? "" : templateCode;
      fields = fields == null ? null : Map.copyOf(fields);
    }
  }

  /** schema 响应 DTO：{code, fieldKeys}。 */
  public record SchemaResponse(String code, List<String> fieldKeys) {
    public SchemaResponse {
      fieldKeys = List.copyOf(fieldKeys);
    }
  }

  /**
   * JsonNode → FieldValue 映射（契约 A 案值类型：string | number | array）。boolean/null/object →
   * IllegalArgumentException（400 BAD_REQUEST 形状）。
   */
  private static Map<String, PrintKernel.FieldValue> toFieldValues(Map<String, JsonNode> fields) {
    if (fields == null) {
      throw new IllegalArgumentException("fields 缺失（fail-fast，禁兜底）");
    }
    Map<String, PrintKernel.FieldValue> out = new LinkedHashMap<>();
    for (Map.Entry<String, JsonNode> e : fields.entrySet()) {
      out.put(e.getKey(), toFieldValue(e.getValue()));
    }
    return out;
  }

  private static PrintKernel.FieldValue toFieldValue(JsonNode node) {
    if (node.isTextual()) {
      return PrintKernel.FieldValue.of(node.asText());
    }
    if (node.isNumber()) {
      return PrintKernel.FieldValue.of(node.numberValue());
    }
    if (node.isArray()) {
      List<PrintKernel.FieldValue> items = new ArrayList<>();
      for (JsonNode item : node) {
        items.add(toFieldValue(item));
      }
      return PrintKernel.FieldValue.ofList(items);
    }
    throw new IllegalArgumentException(
        "fields 值类型非法（string|number|array 之外，fail-fast）: " + node.getNodeType());
  }
}
