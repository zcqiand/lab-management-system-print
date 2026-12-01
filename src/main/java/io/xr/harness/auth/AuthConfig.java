package io.xr.harness.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.xr.harness.GlobalExceptionHandler.ErrorResponse;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

/**
 * 鉴权基座（fn-ID: M01.F03.I03）——requireTenant 家族 springboot 同款：oauth2 resource server（JWT）+ 全端点
 * authenticated，租户身份只从 Bearer JWT 的 tenant_id claim 解出（ADR-0019；语义对齐 nextjs requireTenant /
 * springboot currentTenant，禁 demo 字面量兜底）。
 *
 * <p>形状：
 *
 * <ul>
 *   <li>401 UNAUTHORIZED：Bearer 缺失/无效/不可解析（resource server entry point）
 *   <li>403 FORBIDDEN：token 有效但缺 tenant_id claim（requireTenant 短路，AccessDeniedException）
 *   <li>/actuator/** permitAll（家族铁律：探针 401 = deploy 探活全红，saas-springboot 教训）
 * </ul>
 *
 * <p>JwtDecoder 走 {@code print.auth.jwk-set-uri}（家族 IdP 的 JWKS 端点）——property 缺失即启动失败（fail-fast，禁
 * env 兜底；部署面注入）。
 */
@Configuration
public class AuthConfig {

  /** 租户 claim 键（家族统一 tenant_id，ADR-0019）。 */
  public static final String TENANT_CLAIM = "tenant_id";

  private static final ObjectMapper JSON = new ObjectMapper();

  /** 家族 IdP JWKS 端点 property（无默认值——缺失即启动失败，禁 env 兜底）。 */
  @Value("${print.auth.jwk-set-uri}")
  private String jwkSetUri;

  /**
   * requireTenant（家族同款）：从 Bearer JWT 解出 tenant_id claim；缺失即 403（token 有效但无租户身份——ADR-0019）。
   *
   * @param jwt resource server 解出的 token（authenticated 面恒非 null）
   * @return tenantId
   * @throws AccessDeniedException claim 缺失/空白
   */
  public static String requireTenant(Jwt jwt) {
    String tenantId = jwt == null ? null : jwt.getClaimAsString(TENANT_CLAIM);
    if (tenantId == null || tenantId.isBlank()) {
      throw new AccessDeniedException("tenant_id claim is required (ADR-0019)");
    }
    return tenantId;
  }

  /**
   * 安全链：stateless + /actuator/** 匿名 + 其余全 authenticated + JWT resource server + {code,message} 形状。
   */
  @Bean
  SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
    http.csrf(csrf -> csrf.disable())
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(
            authz ->
                authz
                    // 探活面匿名（家族铁律）：deploy HEALTHCHECK 打 /actuator/health，漏放行 = 120 次探针全红。
                    .requestMatchers("/actuator/**")
                    .permitAll()
                    .anyRequest()
                    .authenticated())
        .oauth2ResourceServer(
            o ->
                o.jwt(jwt -> {})
                    .authenticationEntryPoint(
                        (req, res, e) ->
                            writeError(
                                res,
                                HttpStatus.UNAUTHORIZED,
                                "UNAUTHORIZED",
                                "missing or invalid bearer token"))
                    .accessDeniedHandler(
                        (req, res, e) ->
                            writeError(
                                res,
                                HttpStatus.FORBIDDEN,
                                "FORBIDDEN",
                                "insufficient permissions")));
    return http.build();
  }

  /** JWT decoder：家族 IdP JWKS 端点（property 无默认——缺失启动即红，fail-fast）。 */
  @Bean
  JwtDecoder jwtDecoder() {
    return NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build();
  }

  /** 401/403 统一 {code,message} JSON 形状（同 GlobalExceptionHandler.ErrorResponse 形）。 */
  private static void writeError(
      HttpServletResponse res, HttpStatus status, String code, String message) throws IOException {
    res.setStatus(status.value());
    res.setContentType(MediaType.APPLICATION_JSON_VALUE);
    res.setCharacterEncoding(StandardCharsets.UTF_8.name());
    res.getWriter().write(JSON.writeValueAsString(new ErrorResponse(code, message, null)));
  }
}
