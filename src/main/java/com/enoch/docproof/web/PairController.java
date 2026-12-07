package com.enoch.docproof.web;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 配对接口：主合同 + 补充协议 → 变更审查。
 *
 * <pre>
 * POST /api/pairs              两个文件（main, supp） -> 202 {jobId, taskId}
 * GET  /api/pairs/jobs/{jobId}                        -> {status, progress, message}
 * GET  /api/pairs/{taskId}                            -> {topics[], calls, tokens}
 * </pre>
 *
 * <p><b>为什么不用单文档那套接口</b>：单文档的结论是"某清单项缺不缺"，
 * 配对的结论是"某主题改没改、改完还剩什么风险"，两者结构不同，
 * 混在一个端点里会让前端到处 if。
 */
@RestController
@RequestMapping("/api/pairs")
public class PairController {

    private final PairJobService jobs;

    public PairController(PairJobService jobs) {
        this.jobs = jobs;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> submit(
            @RequestParam("main") MultipartFile main,
            @RequestParam("supp") MultipartFile supp) {
        try {
            PairJobService.PairState s = jobs.submit(main, supp);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("jobId", s.jobId());
            body.put("taskId", s.taskId().toString());
            body.put("status", s.status());
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(body);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    @GetMapping("/jobs/{jobId}")
    public ResponseEntity<Map<String, Object>> job(@PathVariable String jobId) {
        PairJobService.PairState s = jobs.job(jobId);
        if (s == null) {
            return ResponseEntity.notFound().build();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jobId", s.jobId());
        body.put("taskId", s.taskId().toString());
        body.put("status", s.status());
        body.put("progress", s.progress());
        body.put("message", s.message());
        if (s.error() != null) {
            body.put("error", s.error());
        }
        return ResponseEntity.ok(body);
    }

    @GetMapping("/{taskId}")
    public ResponseEntity<Map<String, Object>> result(@PathVariable String taskId) {
        try {
            return ResponseEntity.ok(jobs.result(UUID.fromString(taskId)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "taskId 不是合法 UUID"));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", String.valueOf(e.getMessage())));
        }
    }
}
