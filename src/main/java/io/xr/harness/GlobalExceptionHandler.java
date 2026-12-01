package io.xr.harness;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 错误形状（fn-ID: M01.F03.I03）——错误 body {code,message} 统一信封（Task 9 shared 契约照此登记）。
 *
 * <p>映射表：
 *
 * <ul>
 *   <li>TemplateNotFoundException → 404 TEMPLATE_NOT_FOUND {code,message}
 *   <li>FieldSchemaMismatchException → 400 FIELD_SCHEMA_MISMATCH
 *       {code,message,missingKeys[]}（对称差键，升序）
 *   <li>AccessDeniedException → 403 FORBIDDEN {code,message}
 *   <li>IllegalArgumentException → 400 BAD_REQUEST {code,message}
 *   <li>HttpMessageNotReadableException → 400 BAD_REQUEST（body 不可解析）
 *   <li>HttpMediaTypeNotSupportedException → 415；HttpRequestMethodNotSupportedException → 405；未知异常
 *       → 500 INTERNAL_ERROR（兜底，不泄栈）
 * </ul>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

  /** render/schema 未知模板 code（404 TEMPLATE_NOT_FOUND）。 */
  public static final class TemplateNotFoundException extends RuntimeException {

    public TemplateNotFoundException(String message) {
      super(message);
    }
  }

  /** render 键对账失败（400 FIELD_SCHEMA_MISMATCH；missingKeys=对称差键清单，升序）。 */
  public static final class FieldSchemaMismatchException extends RuntimeException {

    private final List<String> missingKeys;

    public FieldSchemaMismatchException(List<String> missingKeys) {
      super("字段键对账失败（缺键/多键均算）: " + missingKeys);
      this.missingKeys = List.copyOf(missingKeys);
    }

    public List<String> missingKeys() {
      return missingKeys;
    }
  }

  /** 统一错误信封：{code,message}；missingKeys 仅 schema mismatch 携带（NON_NULL 序列化）。 */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record ErrorResponse(String code, String message, String[] missingKeys) {

    public ErrorResponse {
      missingKeys = missingKeys == null ? null : missingKeys.clone();
    }

    @Override
    public String[] missingKeys() {
      return missingKeys == null ? null : missingKeys.clone();
    }
  }

  @ExceptionHandler(TemplateNotFoundException.class)
  public ResponseEntity<ErrorResponse> templateNotFound(TemplateNotFoundException e) {
    return respond(HttpStatus.NOT_FOUND, "TEMPLATE_NOT_FOUND", e.getMessage(), null);
  }

  @ExceptionHandler(FieldSchemaMismatchException.class)
  public ResponseEntity<ErrorResponse> schemaMismatch(FieldSchemaMismatchException e) {
    return respond(
        HttpStatus.BAD_REQUEST,
        "FIELD_SCHEMA_MISMATCH",
        e.getMessage(),
        e.missingKeys().toArray(new String[0]));
  }

  @ExceptionHandler(AccessDeniedException.class)
  public ResponseEntity<ErrorResponse> forbidden(AccessDeniedException e) {
    return respond(HttpStatus.FORBIDDEN, "FORBIDDEN", e.getMessage(), null);
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ErrorResponse> badRequest(IllegalArgumentException e) {
    return respond(HttpStatus.BAD_REQUEST, "BAD_REQUEST", e.getMessage(), null);
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<ErrorResponse> unreadable(HttpMessageNotReadableException e) {
    return respond(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "request body 不可解析（fail-fast）", null);
  }

  @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
  public ResponseEntity<ErrorResponse> unsupportedMedia(HttpMediaTypeNotSupportedException e) {
    return respond(
        HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE", e.getMessage(), null);
  }

  @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
  public ResponseEntity<ErrorResponse> methodNotAllowed(HttpRequestMethodNotSupportedException e) {
    return respond(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", e.getMessage(), null);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ErrorResponse> internal(Exception e) {
    return respond(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", e.getMessage(), null);
  }

  private static ResponseEntity<ErrorResponse> respond(
      HttpStatus status, String code, String message, String[] missingKeys) {
    return ResponseEntity.status(status).body(new ErrorResponse(code, message, missingKeys));
  }
}
