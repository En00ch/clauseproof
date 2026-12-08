package com.enoch.docproof.web;

import com.enoch.docproof.store.Db;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * 数据库健康检查：{@code /actuator/health} 里会多一项 {@code db}。
 *
 * <p><b>为什么不用 Spring 自己的 DataSource 健康检查</b>：我们的连接池是
 * {@link Db} 里的静态池（CLI 也要用），不是 Spring 容器里的 DataSource。
 * 自己实现一个，探的就是应用真实使用的那条连接。
 *
 * <p>探活用 {@code SELECT 1}：比"能建立连接"更接近"真的能用"。
 */
@Component
public class DbHealthIndicator implements HealthIndicator {

    @Override
    public Health health() {
        long t0 = System.currentTimeMillis();
        boolean ok = Db.alive();
        long ms = System.currentTimeMillis() - t0;
        return ok
                ? Health.up().withDetail("db", "ok").withDetail("latencyMs", ms).build()
                : Health.down().withDetail("db", "unreachable").build();
    }
}
