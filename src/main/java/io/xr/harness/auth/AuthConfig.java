package io.xr.harness.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.xr.harness.GlobalExceptionHandler.ErrorResponse;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * 鉴权基座（fn-ID: M01.F03.I03）——requireTenant 家族 springboot 同款：oauth2 resource server（JWT）+ 全端点
 * authenticated，租户身份只从 Bearer JWT 的 tenant_id claim 解出（ADR-0019；语义对齐 nextjs requireTenant /
 * springboot currentTenant，禁 demo 字面量兜底）。
 *
 * <p>形状：
 *
 * <ul>
 *   <li>401 UNAUTHORIZED：Bearer 缺失/无效/不可解析——验签失败/过期/iss 错/alg ≠ HS256（resource server entry point）
 *   <li>403 FORBIDDEN：token 有效但缺 tenant_id claim（requireTenant 短路，AccessDeniedException）
 *   <li>/actuator/** permitAll（家族铁律：探针 401 = deploy 探活全红，saas-springboot 教训）
 * </ul>
 *
 * <p>JWT decoder 走家族 HS256 对称验签（2026-12-01 人裁从 JWKS RS256 切换——家族 IdP/lab 签发是 HS256，无 JWKS 端点，RS256
 * 链浏览器真 token 过不了）：{@code NimbusJwtDecoder.withSecretKey} + {@code macAlgorithm(HS256)}，镜像
 * lab-springboot {@code NimbusLabJwtDecoderFactory}。语义=HMAC 签名 + exp 未过期（Nimbus 默认时间戳校验）+ iss
 * 显式对拍（对齐 nextjs/rules LabJwtSigner.verify；alg ≠ HS256 即拒，防 header 混淆，lab-laravel JwtTest 同款）。 typ
 * claim 不校验——家族 resource server 面（springboot decoder / nextjs requireTenant / rules jwtVerify）均不在
 * 验签层强制 typ（仅 refresh 显式通道按需校验），print 照家族款。
 *
 * <p>env：{@code LAB_JWT_SECRET}（≥32 字节）/ {@code LAB_JWT_ISSUER}（家族统一 {@code lab.jwt.secret} /
 * {@code lab.jwt.issuer} property，Spring 环境变量名映射直解）。无默认值——缺失即启动失败（fail-fast，禁 env 兜底）。 {@code
 * PRINT_AUTH_JWK_SET_URI} 随本批退役。
 */
@Configuration
public class AuthConfig {

  /** 租户 claim 键（家族统一 tenant_id，ADR-0019）。 */
  public static final String TENANT_CLAIM = "tenant_id";

  private static final ObjectMapper JSON = new ObjectMapper();

  /** HMAC-SHA256 JCA 算法名（SecretKeySpec 构造用）。 */
  private static final String HMAC_ALGORITHM = "HmacSHA256";

  /** 家族 secret 最小长度（字节数）——与 nextjs/rules LabJwtSigner 同款 ≥32。 */
  private static final int MIN_SECRET_BYTES = 32;

  /** 家族 JWT secret（env LAB_JWT_SECRET；property 无默认——缺失即启动失败，禁 env 兜底）。 */
  @Value("${lab.jwt.secret}")
  private String jwtSecret;

  /** 家族 JWT issuer（env LAB_JWT_ISSUER；property 无默认——缺失即启动失败，禁 env 兜底）。 */
  @Value("${lab.jwt.issuer}")
  private String jwtIssuer;

  /**
   * CORS 白名单（SPA 直连批 2026-12-03；env {@code LAB_CORS_ALLOWED_ORIGINS}，家族 §6 对称纪律——rules requireEnv /
   * springboot lab.cors.allowed-origins 同键）。逗号分隔 origin 白名单；property 无默认——缺失即启动失败 （ADR-0019，与
   * lab.jwt.* 同纪律）。消费方=react/vue SPA 浏览器跨域直连（dev localhost:5202/5203、prod
   * lab-react/lab-vue.xiangru.uk）；nextjs 同源代理面不涉 CORS。
   */
  @Value("${lab.cors.allowed-origins}")
  private String corsAllowedOriginsCsv;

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
        .cors(cors -> cors.configurationSource(corsConfigurationSource()))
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

  /**
   * CORS 配置源（家族 springboot X05 SecurityConfig 同款形状）：CSV 白名单逐条 trim 放行、method/header 全放、
   * allowCredentials=true——react axios 全局 withCredentials=true 时浏览器要求响应带
   * Access-Control-Allow-Credentials:true，origin 已是显式白名单（非 *），与 credentials 组合合规。白名单外 origin：Spring
   * Security CorsFilter 403，且不带 Allow-Origin 头。
   */
  @Bean
  CorsConfigurationSource corsConfigurationSource() {
    CorsConfiguration config = new CorsConfiguration();
    for (String origin : corsAllowedOriginsCsv.split(",")) {
      String trimmed = origin.trim();
      if (!trimmed.isEmpty()) {
        config.addAllowedOrigin(trimmed);
      }
    }
    config.addAllowedMethod("*");
    config.addAllowedHeader("*");
    config.setAllowCredentials(true);
    UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
    source.registerCorsConfiguration("/**", config);
    return source;
  }

  /**
   * JWT decoder：家族 HS256 SecretKeySpec（property 无默认——缺失启动即红，fail-fast）。Nimbus 层验签名 + exp +
   * alg==HS256；iss 在此显式对拍（{@code JwtValidationException} 是 {@code BadJwtException} 子类 → resource
   * server 统一 401 形状）。
   */
  @Bean
  JwtDecoder jwtDecoder() {
    if (jwtSecret == null || jwtSecret.isEmpty()) {
      throw new IllegalStateException("LAB_JWT_SECRET required (>=32 bytes). Set via env var.");
    }
    byte[] secretBytes = jwtSecret.getBytes(StandardCharsets.UTF_8);
    if (secretBytes.length < MIN_SECRET_BYTES) {
      throw new IllegalStateException(
          "LAB_JWT_SECRET must be >="
              + MIN_SECRET_BYTES
              + " bytes (got "
              + secretBytes.length
              + "). Use openssl rand -base64 48.");
    }
    if (jwtIssuer == null || jwtIssuer.isEmpty()) {
      throw new IllegalStateException("LAB_JWT_ISSUER required");
    }
    SecretKey secretKey = new SecretKeySpec(secretBytes, HMAC_ALGORITHM);
    NimbusJwtDecoder decoder =
        NimbusJwtDecoder.withSecretKey(secretKey).macAlgorithm(MacAlgorithm.HS256).build();
    String expectedIssuer = jwtIssuer;
    return token -> {
      Jwt jwt = decoder.decode(token);
      Object iss = jwt.getClaims().get("iss");
      if (!expectedIssuer.equals(iss)) {
        throw new JwtValidationException(
            "bad issuer: " + iss,
            List.of(new OAuth2Error("invalid_token", "bad issuer: " + iss, null)));
      }
      return jwt;
    };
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
