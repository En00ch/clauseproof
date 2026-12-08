package com.enoch.docproof.web;

import com.enoch.docproof.store.Db;
import com.enoch.docproof.store.IssueStore;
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
 * <p><b>驳回必须给理由</b>：没有理由的驳回只是情绪，有理由的才能变回标注。
 * 表上有 CHECK 约束兜底。
 *
 * <p>异常统一交给 {@link ApiExceptionHandler}。
 */
@RestController
@RequestMapping("/api/issues")
public class ReviewController {

    /** 复核请求体 */
    public record ReviewRequest(String decision, String reason, String truth) {
    }

    @PostMapping("/{issueId}/review")
    public Map<String, Object> review(@PathVariable String issueId,
                                      @RequestBody ReviewRequest req) throws Exception {
        UUID id = UUID.fromString(issueId);
        String decision = req == null ? null : req.decision();
        if (decision == null || (!decision.equals("ACCEPT") && !decision.equals("REJECT"))) {
            throw new IllegalArgumentException("decision 只能是 ACCEPT 或 REJECT");
        }
        String reason = req.reason() == null ? "" : req.reason().strip();
        if ("REJECT".equals(decision) && reason.isEmpty()) {
            throw new IllegalArgumentException("驳回必须填写理由");
        }
        try (Connection conn = Db.open()) {
            conn.setAutoCommit(false);
            // 表上的 review.action 取值是 CONFIRM / REJECT / AMEND，接口对外用 ACCEPT
            String action = "ACCEPT".equals(decision) ? "CONFIRM" : "REJECT";
            IssueStore.review(conn, id, action, null, reason, "web");
            conn.commit();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("issueId", issueId);
        body.put("reviewState", "ACCEPT".equals(decision) ? "CONFIRMED" : "REJECTED");
        return body;
    }
}
