package com.enoch.docproof.web;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 报告接口：上传 → 查进度 → 取结果。
 *
 * <p>三个端点，够前端跑通"上传一份 PDF 看诊断"：
 * <pre>
 * POST /api/reports          multipart file  → 202 {jobId, taskId}
 * GET  /api/jobs/{jobId}                     → {status, progress, message}
 * GET  /api/reports/{taskId}                 → {findings[], missing, suspect}
 * </pre>
 *
 * <p><b>为什么返回 JSON 而不是渲染好的 HTML</b>：同一份数据既要给页面，
 * 也要给评测脚本和以后的历史列表。HTML 是展示层的产物，不该是接口的返回。
 */
@RestController
@RequestMapping("/api")
public class ReportController {

    private final JobService jobs;

    public ReportController(JobService jobs) {
        this.jobs = jobs;
    }

    @PostMapping("/reports")
    public ResponseEntity<Map<String, Object>> submit(@RequestParam("file") MultipartFile file) {
        try {
            JobService.JobState state = jobs.submit(file);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("jobId", state.jobId());
            body.put("taskId", state.taskId().toString());
            body.put("status", state.status());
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
        JobService.JobState state = jobs.job(jobId);
        if (state == null) {
            return ResponseEntity.notFound().build();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jobId", state.jobId());
        body.put("taskId", state.taskId().toString());
        body.put("status", state.status());
        body.put("progress", state.progress());
        body.put("message", state.message());
        if (state.error() != null) {
            body.put("error", state.error());
        }
        return ResponseEntity.ok(body);
    }

    /**
     * 某一页的原文（右侧原文面板用）。
     * <p>返回整页文本 + 页号，前端按偏移自己高亮——偏移由服务端给（与结论同源），
     * 不在前端重新算。
     */
    @GetMapping("/tasks/{taskId}/pages/{pageNo}")
    public ResponseEntity<Map<String, Object>> page(@PathVariable String taskId,
                                                    @PathVariable int pageNo) {
        try {
            return ResponseEntity.ok(jobs.pageText(UUID.fromString(taskId), pageNo));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "taskId 不是合法 UUID"));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    @GetMapping("/reports/{taskId}")
    public ResponseEntity<Map<String, Object>> report(@PathVariable String taskId) {
        try {
            return ResponseEntity.ok(jobs.result(UUID.fromString(taskId)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "taskId 不是合法 UUID"));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", String.valueOf(e.getMessage())));
        }
    }
}
