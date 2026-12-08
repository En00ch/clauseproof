package com.enoch.docproof.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一异常处理：所有接口的错误都返回 {@code {"error": "..."}}。
 *
 * <p><b>为什么需要</b>：没有它的时候，400 会返回 Spring 默认的
 * {@code {"timestamp":...,"status":400,"error":"Bad Request","path":...}}，
 * 前端只能靠状态码猜原因；500 更是直接抛栈给客户端。
 * 一个统一的错误体，前端和 CLI 都能按同一个字段处理。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /** 参数问题：客户端能自己修 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException e) {
        return body(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    /** 其他：记日志 + 给一句人话，栈不返回给客户端 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> internal(Exception e) {
        log.error("接口异常", e);
        return body(HttpStatus.INTERNAL_SERVER_ERROR, String.valueOf(e.getMessage()));
    }

    private static ResponseEntity<Map<String, Object>> body(HttpStatus status, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", message == null || message.isBlank() ? status.getReasonPhrase() : message);
        m.put("status", status.value());
        return ResponseEntity.status(status).body(m);
    }
}
