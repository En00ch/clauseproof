package com.enoch.docproof.web;

import com.enoch.docproof.store.Db;
import com.enoch.docproof.store.IssueStore;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 复核接口：人对一条结论表态（接受 / 驳回）。
 *
 * <p><b>为什么这是产品的关键一环</b>：之前系统只是单向输出结论。
 * 人标了"这条对/不对"之后，才谈得上"标注集自己长大"和"知道自己在哪类问题上错"。
 *
 * <p><b>驳回必须给理由</b>：没有理由的驳回只是情绪，有理由的才能变回标注。
 * 表上有 CHECK 约束兜底（{@code REJECT} 必须有 reason_code 或 note）。
 */
@RestController
@RequestMapping("/api/issues")
public class ReviewController {

    /** 复核请求体 */
    public record ReviewRequest(String decision, String reason, String truth) {
    }

    @PostMapping("/{issueId}/review")
    public ResponseEntity<Map<String, Object>> review(@PathVariable String issueId,
                                                      @RequestBody ReviewRequest req) {
        UUID id;
        try {
            id = UUID.fromString(issueId);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "issueId 不是合法 UUID"));
        }
        String decision = req == null ? null : req.decision();
        if (decision == null || (!decision.equals("ACCEPT") && !decision.equals("REJECT"))) {
            return ResponseEntity.badRequest().body(Map.of("error", "decision 只能是 ACCEPT 或 REJECT"));
        }
        String reason = req.reason() == null ? "" : req.reason().strip();
        if ("REJECT".equals(decision) && reason.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "驳回必须填写理由"));
        }
        try (Connection conn = Db.open()) {
            conn.setAutoCommit(false);
            // 表上的 review.action 取值是 CONFIRM / REJECT / AMEND，这里做一次映射
            String action = "ACCEPT".equals(decision) ? "CONFIRM" : "REJECT";
            IssueStore.review(conn, id, action, null, reason, "web");
            conn.commit();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("issueId", issueId);
            body.put("reviewState", "ACCEPT".equals(decision) ? "CONFIRMED" : "REJECTED");
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", String.valueOf(e.getMessage())));
        }
    }
}
