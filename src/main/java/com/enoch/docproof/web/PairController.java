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
 * <p>异常不在这里 catch，统一交给 {@link ApiExceptionHandler}（它会打栈）。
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
            @RequestParam("supp") MultipartFile supp) throws Exception {
        PairJobService.PairState s = jobs.submit(main, supp);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jobId", s.jobId());
        body.put("taskId", s.taskId().toString());
        body.put("status", s.status());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(body);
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
    public Map<String, Object> result(@PathVariable String taskId) throws Exception {
        return jobs.result(UUID.fromString(taskId));
    }
}
