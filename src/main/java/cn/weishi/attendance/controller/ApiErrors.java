package cn.weishi.attendance.controller;

import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.Map;

/**
 * 全局异常处理器
 * 统一捕获 Controller 层抛出的异常，转换为标准的 JSON 错误响应返回给前端
 */
@RestControllerAdvice
public class ApiErrors {
    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

    /** 保留 HTTP 405 和 Allow 头，方便调用方按接口要求切换请求方法。 */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, String>> methodNotAllowed(HttpRequestMethodNotSupportedException ex) {
        String[] supported = ex.getSupportedMethods();
        String methods = supported == null ? "接口要求的方法" : String.join(", ", supported);
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header(HttpHeaders.ALLOW, methods)
                .body(Collections.singletonMap("message", "请求方法不支持，请使用 " + methods));
    }

    /**
     * 处理非法参数异常（如入参校验不通过）
     * 返回 HTTP 400 Bad Request
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(Collections.singletonMap("message", ex.getMessage()));
    }

    /**
     * 处理非法状态异常（如人脸服务未就绪、设备不可用等）
     * 返回 HTTP 503 Service Unavailable
     */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> unavailable(IllegalStateException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Collections.singletonMap("message", ex.getMessage()));
    }

    /**
     * 处理数据库访问异常（如连接失败、SQL 语法错误、权限不足等）
     * 返回 HTTP 503 Service Unavailable，不暴露底层异常细节
     */
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Map<String, String>> database(DataAccessException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Collections.singletonMap("message", "数据库操作失败，请检查云端连接、SQL 建表和账号权限"));
    }

    /**
     * 兜底异常处理（捕获所有未被上述处理器匹配的异常）
     * 返回 HTTP 500 Internal Server Error，避免泄露堆栈信息
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> other(Exception ex) {
        log.error("API 请求处理失败", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Collections.singletonMap("message", "操作失败，请检查输入或服务配置"));
    }
}
