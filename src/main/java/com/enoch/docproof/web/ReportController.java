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
 * 报告接口：上传 → 查进度 → 取结果。
 *
 * <pre>
 * POST /api/reports            multipart file  → 202 {jobId, taskId}
 * GET  /api/jobs/{jobId}                       → {status, progress, message}
 * GET  /api/reports/{taskId}                   → {values, findings, cost, evidence}
 * GET  /api/tasks/{taskId}/pages/{n}           → {page, text}
 * </pre>
 *
 * <p><b>这里不写 try/catch</b>：异常统一由 {@link ApiExceptionHandler} 处理，
 * 它会把栈打进日志。控制器自己 catch 的话，栈就丢了——
 * 之前排查一个 NPE 只能看到一句 "replacement is null"，就是因为栈没落盘。
 */
@RestController
@RequestMapping("/api")
public class ReportController {

    private final JobService jobs;

    public ReportController(JobService jobs) {
        this.jobs = jobs;
    }

    @PostMapping("/reports")
    public ResponseEntity<Map<String, Object>> submit(@RequestParam("file") MultipartFile file)
            throws Exception {
        JobService.JobState state = jobs.submit(file);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jobId", state.jobId());
        body.put("taskId", state.taskId().toString());
        body.put("status", state.status());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(body);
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

    /** 最近的检查记录（首屏历史列表） */
    @GetMapping("/reports")
    public java.util.List<Map<String, Object>> recent(
            @RequestParam(value = "limit", defaultValue = "20") int limit) throws Exception {
        return jobs.recent(limit);
    }

    @GetMapping("/reports/{taskId}")
    public Map<String, Object> report(@PathVariable String taskId) throws Exception {
        return jobs.result(UUID.fromString(taskId));
    }

    /** 某一页的原文（右侧原文面板用）：整页文本 + 页号，高亮区间由结论里的偏移给 */
    @GetMapping("/tasks/{taskId}/pages/{pageNo}")
    public Map<String, Object> page(@PathVariable String taskId, @PathVariable int pageNo)
            throws Exception {
        return jobs.pageText(UUID.fromString(taskId), pageNo);
    }
}
