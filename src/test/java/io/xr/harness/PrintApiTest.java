package io.xr.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.xr.harness.junit.Fn;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 打印服务 API 测试（fn-ID: M01.F03.I01 render / I02 templates+schema / I03 鉴权与错误形状，Task 8）。
 *
 * <p>MockMvc 全离线：JWT decoder 用 Mockito 替身（不触网），租户身份按家族 requireTenant 语义从 Bearer JWT 的 {@code
 * tenant_id} claim 解出（ADR-0019）。断言面：
 *
 * <ul>
 *   <li>render：全量键 200 application/pdf（%PDF- 头）；缺键 400 FIELD_SCHEMA_MISMATCH + missingKeys 非空；未知
 *       code 404 TEMPLATE_NOT_FOUND
 *   <li>templates：manifest 清单含 105（code/fileName/name/version）；schema：code + fieldKeys；未知 code 404
 *   <li>鉴权：无 Authorization 401 UNAUTHORIZED；有效 token 缺 tenant_id claim 403 FORBIDDEN
 * </ul>
 */
@SpringBootTest(properties = "print.auth.jwk-set-uri=http://localhost:0/jwks")
@AutoConfigureMockMvc
class PrintApiTest {

  private static final String RENDER_URL = "/api/print/render";
  private static final String TEMPLATES_URL = "/api/print/templates";

  @Autowired MockMvc mvc;

  @Autowired TemplateRegistry registry;

  /** JWT decoder 替身：decode 被调时返回测试 token（claim 按各测试需要装配）。 */
  @MockitoBean JwtDecoder jwtDecoder;

  // —— 工具 ——

  /** 装配 decoder 替身：返回带（或不带）tenant_id claim 的有效 token。 */
  private void stubToken(String tenantId) {
    Jwt.Builder builder = Jwt.withTokenValue("test-token").header("alg", "HS256").subject("alice");
    if (tenantId != null) {
      builder.claim("tenant_id", tenantId);
    }
    when(jwtDecoder.decode(anyString())).thenReturn(builder.build());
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
    stubToken("TENANT-001");
    MvcResult result =
        mvc.perform(
                post(RENDER_URL)
                    .header("Authorization", bearer("test-token"))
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
    stubToken("TENANT-001");
    mvc.perform(
            post(RENDER_URL)
                .header("Authorization", bearer("test-token"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(renderBody("105", 1)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("FIELD_SCHEMA_MISMATCH"))
        .andExpect(jsonPath("$.message").isNotEmpty())
        .andExpect(jsonPath("$.missingKeys").isNotEmpty());
  }

  @Test
  @Fn({"M01.F03.I01"})
  void renderUnknownTemplateCodeReturns404TemplateNotFound() throws Exception {
    stubToken("TENANT-001");
    mvc.perform(
            post(RENDER_URL)
                .header("Authorization", bearer("test-token"))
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
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
        .andExpect(jsonPath("$.message").isNotEmpty());
  }

  @Test
  @Fn({"M01.F03.I03"})
  void authenticatedWithoutTenantClaimReturns403Forbidden() throws Exception {
    stubToken(null);
    mvc.perform(
            post(RENDER_URL)
                .header("Authorization", bearer("test-token"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"templateCode\":\"105\",\"fields\":{}}"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("FORBIDDEN"))
        .andExpect(jsonPath("$.message").isNotEmpty());
  }

  // —— templates / schema（M01.F03.I02） ——

  @Test
  @Fn({"M01.F03.I02"})
  void templatesListsManifestItemsIncluding105() throws Exception {
    stubToken("TENANT-001");
    mvc.perform(get(TEMPLATES_URL).header("Authorization", bearer("test-token")))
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
    stubToken("TENANT-001");
    int expected = registry.fieldKeys("105").size();
    mvc.perform(get(TEMPLATES_URL + "/105/schema").header("Authorization", bearer("test-token")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value("105"))
        .andExpect(jsonPath("$.fieldKeys.length()").value(expected));
  }

  @Test
  @Fn({"M01.F03.I02"})
  void schemaUnknownCodeReturns404TemplateNotFound() throws Exception {
    stubToken("TENANT-001");
    mvc.perform(get(TEMPLATES_URL + "/999/schema").header("Authorization", bearer("test-token")))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("TEMPLATE_NOT_FOUND"));
  }
}
