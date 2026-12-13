package io.xr.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.xr.harness.junit.Fn;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.openpdf.text.pdf.PdfReader;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 打印服务 API 测试（fn-ID: M01.F03.I01 render / I02 templates+schema / I03 鉴权与错误形状，Task 8；2026-12-01
 * HS256 接线批改桩——decoder 真链 + 测试内 nimbus 铸 HS256 token）。
 *
 * <p>MockMvc 全离线：JwtDecoder 走真 HS256 链（test property 注入家族款 secret/issuer），租户身份按家族 requireTenant 语义从
 * Bearer JWT 的 {@code tenant_id} claim 解出（ADR-0019）。断言面：
 *
 * <ul>
 *   <li>render：全量键 200 application/pdf（%PDF- 头）；缺键 400 FIELD_SCHEMA_MISMATCH + missingKeys 非空；未知
 *       code 404 TEMPLATE_NOT_FOUND
 *   <li>templates：manifest 清单含 105（code/fileName/name/version）；schema：code + fieldKeys；未知 code 404
 *   <li>鉴权：无 Authorization / 垃圾 token（验签失败）401 UNAUTHORIZED；有效 token 缺 tenant_id claim 403
 *       FORBIDDEN
 * </ul>
 */
@SpringBootTest(
    properties = {
      "lab.jwt.secret=test-key-32-bytes-minimum-length!",
      "lab.jwt.issuer=lab-management-system",
      // CORS 白名单（SPA 直连批）：test 面含 react/vue/flutter dev origin 各一——
      // property 无默认（ADR-0019），缺行 = context 启动即红。
      "lab.cors.allowed-origins=http://localhost:5202,http://localhost:5203,http://localhost:5208",
    })
@AutoConfigureMockMvc
class PrintApiTest {

  private static final String RENDER_URL = "/api/print/render";
  private static final String TEMPLATES_URL = "/api/print/templates";

  /** 测试铸 token 用 issuer，须与 test property 一致。 */
  private static final String ISSUER = "lab-management-system";

  /** 测试铸 token 用 secret（33 字节，≥32 与家族款同界）。 */
  private static final String SECRET = "test-key-32-bytes-minimum-length!";

  @Autowired MockMvc mvc;

  @Autowired TemplateRegistry registry;

  // —— 工具 ——

  /**
   * 测试内 nimbus 铸 HS256 token（claim 形状照家族：sub/iat/exp/typ=access/iss/tenant_id?）。
   *
   * @param tenantId tenant_id claim；传 null = 显式不带（403 短路面）
   */
  private static String mintToken(String tenantId) throws Exception {
    return mintTokenWith(ISSUER, SECRET, tenantId);
  }

  /**
   * 变体铸 token：指定 iss/secret（401 面专用——错 iss / 错密钥 HMAC 錯配；claim 形状仍全对）。
   *
   * @param issuer iss claim（decoder 侧 iss 对拍的面）
   * @param secret 签名密钥（≠ decoder 侧 test property 即 HMAC 验签必败）
   * @param tenantId tenant_id claim；传 null = 显式不带（403 短路面）
   */
  private static String mintTokenWith(String issuer, String secret, String tenantId)
      throws Exception {
    JWTClaimsSet.Builder claims =
        new JWTClaimsSet.Builder()
            .subject("alice")
            .issueTime(new Date(System.currentTimeMillis()))
            .expirationTime(new Date(System.currentTimeMillis() + 3_600_000))
            .claim("typ", "access")
            .issuer(issuer);
    if (tenantId != null) {
      claims.claim("tenant_id", tenantId);
    }
    SignedJWT jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build(),
            claims.build());
    JWSSigner signer = new MACSigner(secret.getBytes(StandardCharsets.UTF_8));
    jwt.sign(signer);
    return jwt.serialize();
  }

  /** render 请求体：fields 取模板键清单前 {@code keyLimit} 个键（Integer.MAX_VALUE = 全量）。 */
  private String renderBody(String code, int keyLimit) {
    List<String> keys = registry.fieldKeys(code);
    StringBuilder sb =
        new StringBuilder("{\"templateCode\":\"").append(code).append("\",\"fields\":{");
    int n = Math.min(keyLimit, keys.size());
    for (int i = 0; i < n; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append('"').append(keys.get(i)).append("\":\"X\"");
    }
    return sb.append("}}").toString();
  }

  private static String bearer(String token) {
    return "Bearer " + token;
  }

  // —— render（M01.F03.I01） ——

  @Test
  @Fn({"M01.F03.I01"})
  void renderFullFieldsReturnsPdfBytes() throws Exception {
    String token = mintToken("TENANT-001");
    MvcResult result =
        mvc.perform(
                post(RENDER_URL)
                    .header("Authorization", bearer(token))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(renderBody("105", Integer.MAX_VALUE)))
            .andExpect(status().isOk())
            .andExpect(content().contentType(MediaType.APPLICATION_PDF))
            .andReturn();
    byte[] pdf = result.getResponse().getContentAsByteArray();
    assertTrue(pdf.length > 1024, "成品 PDF 应远大于头部长度");
    assertEquals("%PDF-", new String(pdf, 0, 5, StandardCharsets.US_ASCII));
  }

  @Test
  @Fn({"M01.F03.I01"})
  void renderMissingKeysReturns400SchemaMismatch() throws Exception {
    String token = mintToken("TENANT-001");
    mvc.perform(
            post(RENDER_URL)
                .header("Authorization", bearer(token))
                .contentType(MediaType.APPLICATION_JSON)
                .content(renderBody("105", 1)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("FIELD_SCHEMA_MISMATCH"))
        .andExpect(jsonPath("$.message").isNotEmpty())
        .andExpect(jsonPath("$.missingKeys").isNotEmpty());
  }

  @Test
  @Fn({"M01.F03.I01"})
  void renderSetsPdfTitleFromReportNumberField() throws Exception {
    String token = mintToken("TENANT-001");
    // 全量键 + bgbh（报告编号，manifest titleField 真源）覆写探针值
    List<String> keys = registry.fieldKeys("105");
    StringBuilder sb =
        new StringBuilder("{\"templateCode\":\"105\",\"fields\":{\"bgbh\":\"BG-TITLE-API-001\"");
    for (String key : keys) {
      if (key.equals("bgbh")) {
        continue;
      }
      sb.append(",\"").append(key).append("\":\"X\"");
    }
    sb.append("}}");
    MvcResult result =
        mvc.perform(
                post(RENDER_URL)
                    .header("Authorization", bearer(token))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(sb.toString()))
            .andExpect(status().isOk())
            .andReturn();
    byte[] pdf = result.getResponse().getContentAsByteArray();
    try (PdfReader reader = new PdfReader(pdf)) {
      assertEquals(
          "BG-TITLE-API-001",
          reader.getInfo().get("Title"),
          "/Title 须 = 报告编号域值（manifest titleField → controller → kernel 全链）");
    }
  }

  @Test
  @Fn({"M01.F03.I01"})
  void renderUnknownTemplateCodeReturns404TemplateNotFound() throws Exception {
    String token = mintToken("TENANT-001");
    mvc.perform(
            post(RENDER_URL)
                .header("Authorization", bearer(token))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"templateCode\":\"999\",\"fields\":{}}"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("TEMPLATE_NOT_FOUND"))
        .andExpect(jsonPath("$.message").isNotEmpty())
        .andExpect(jsonPath("$.missingKeys").doesNotExist());
  }

  // —— 鉴权与错误形状（M01.F03.I03） ——

  @Test
  @Fn({"M01.F03.I03"})
  void renderWithoutAuthorizationReturns401Unauthorized() throws Exception {
    mvc.perform(
            post(RENDER_URL)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"templateCode\":\"105\",\"fields\":{}}"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
  }

  /** 垃圾 token（验签必败）→ 401：真 decoder 链下的坏 token 分支（HS256 批新增）。 */
  @Test
  @Fn({"M01.F03.I03"})
  void renderWithGarbageTokenReturns401Unauthorized() throws Exception {
    mvc.perform(
            post(RENDER_URL)
                .header("Authorization", bearer("garbage.token.values"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"templateCode\":\"105\",\"fields\":{}}"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
  }

  /**
   * iss 錯配（claim 形状全对但 iss=other-issuer）→ 401：本批新写 decoder wrapper 的 iss 对拍分支 （Review Important
   * 修复——此前只有一次性 live 探针，无回归钉）。
   */
  @Test
  @Fn({"M01.F03.I03"})
  void renderWithWrongIssuerTokenReturns401Unauthorized() throws Exception {
    String token = mintTokenWith("other-issuer", SECRET, "TENANT-001");
    mvc.perform(
            post(RENDER_URL)
                .header("Authorization", bearer(token))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"templateCode\":\"105\",\"fields\":{}}"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
  }

  /**
   * HMAC 錯配（格式合法但签名密钥 ≠ decoder secret）→ 401：Nimbus 验签失败分支 （Review Minor 顺手补——真链下补齐「格式合法但 HMAC
   * 错」的盲区，垃圾 token 只盖「格式坏」面）。
   */
  @Test
  @Fn({"M01.F03.I03"})
  void renderWithWrongSecretTokenReturns401Unauthorized() throws Exception {
    String token = mintTokenWith(ISSUER, "wrong-secret-32-bytes-minimum-length!", "TENANT-001");
    mvc.perform(
            post(RENDER_URL)
                .header("Authorization", bearer(token))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"templateCode\":\"105\",\"fields\":{}}"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
  }

  @Test
  @Fn({"M01.F03.I03"})
  void authenticatedWithoutTenantClaimReturns403Forbidden() throws Exception {
    String token = mintToken(null);
    mvc.perform(
            post(RENDER_URL)
                .header("Authorization", bearer(token))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"templateCode\":\"105\",\"fields\":{}}"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("FORBIDDEN"));
  }

  // —— templates / schema（M01.F03.I02） ——

  @Test
  @Fn({"M01.F03.I02"})
  void templatesListsManifestItemsIncluding105() throws Exception {
    String token = mintToken("TENANT-001");
    mvc.perform(get(TEMPLATES_URL).header("Authorization", bearer(token)))
        .andExpect(status().isOk())
        .andExpect(content().contentType(MediaType.APPLICATION_JSON))
        .andExpect(jsonPath("$.length()").value(registry.list().size()))
        .andExpect(jsonPath("$[0].code").value("105"))
        .andExpect(jsonPath("$[0].fileName").value(registry.list().get(0).fileName()))
        .andExpect(jsonPath("$[0].name").value(registry.list().get(0).name()))
        .andExpect(jsonPath("$[0].version").value(registry.list().get(0).version()));
  }

  @Test
  @Fn({"M01.F03.I02"})
  void schemaReturnsCodeAndFieldKeys() throws Exception {
    String token = mintToken("TENANT-001");
    int expected = registry.fieldKeys("105").size();
    mvc.perform(get(TEMPLATES_URL + "/105/schema").header("Authorization", bearer(token)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value("105"))
        .andExpect(jsonPath("$.fieldKeys.length()").value(expected));
  }

  @Test
  @Fn({"M01.F03.I02"})
  void schemaUnknownCodeReturns404TemplateNotFound() throws Exception {
    String token = mintToken("TENANT-001");
    mvc.perform(get(TEMPLATES_URL + "/999/schema").header("Authorization", bearer(token)))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("TEMPLATE_NOT_FOUND"));
  }

  // —— CORS 白名单（SPA 直连批 2026-12-03；家族 LAB_CORS_ALLOWED_ORIGINS 对称纪律） ——
  // react/vue SPA 直连本服务（print 不再只被 nextjs 同源代理消费），浏览器跨域面须显式
  // 白名单放行：env LAB_CORS_ALLOWED_ORIGINS（property lab.cors.allowed-origins，无默认
  // 缺失即启动失败，ADR-0019 与 lab.jwt.* 同纪律）。

  /** 白名单 origin preflight（OPTIONS 预检）放行：200 + 回显 Allow-Origin。 */
  @Test
  void corsPreflightWhitelistedOriginAllowed() throws Exception {
    mvc.perform(
            options(TEMPLATES_URL)
                .header("Origin", "http://localhost:5202")
                .header("Access-Control-Request-Method", "GET")
                .header("Access-Control-Request-Headers", "authorization"))
        .andExpect(status().isOk())
        .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5202"))
        .andExpect(header().string("Access-Control-Allow-Credentials", "true"));
  }

  /** 白名单外 origin preflight 拒绝：无 Allow-Origin 头（Spring Security 403）。 */
  @Test
  void corsPreflightNonWhitelistedOriginDenied() throws Exception {
    mvc.perform(
            options(TEMPLATES_URL)
                .header("Origin", "https://evil.example")
                .header("Access-Control-Request-Method", "GET"))
        .andExpect(status().isForbidden())
        .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
  }

  /** flutter dev origin（5208，表单镜像批 2026-12-13 追加）preflight 放行回显。 */
  @Test
  void corsPreflightFlutterOriginAllowed() throws Exception {
    mvc.perform(
            options(TEMPLATES_URL)
                .header("Origin", "http://localhost:5208")
                .header("Access-Control-Request-Method", "GET")
                .header("Access-Control-Request-Headers", "authorization"))
        .andExpect(status().isOk())
        .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5208"))
        .andExpect(header().string("Access-Control-Allow-Credentials", "true"));
  }

  /** 白名单 origin 真跨域 GET（带 Bearer）响应带 Allow-Origin——SPA blob 消费面。 */
  @Test
  void corsActualGetWhitelistedOriginEchoesAllowOrigin() throws Exception {
    String token = mintToken("TENANT-001");
    mvc.perform(
            get(TEMPLATES_URL)
                .header("Origin", "http://localhost:5203")
                .header("Authorization", bearer(token)))
        .andExpect(status().isOk())
        .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5203"));
  }
}
