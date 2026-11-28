package com.myiot.site.admin;

import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * EMQX 룰 엔진에 "ACL 거부 → site-admin/authz/deny 재발행" 규칙을 만든다(없을 때만).
 * 콘솔 S6의 최근 ACL 거부 목록이 이 이벤트로 채워진다.
 */
@Component
public class AuthzDenyRule {
    private static final Logger log = LoggerFactory.getLogger(AuthzDenyRule.class);
    static final String RULE_ID = "site_admin_authz_deny";

    private final EmqxClient emqx;
    private volatile boolean installed;

    public AuthzDenyRule(EmqxClient emqx) {
        this.emqx = emqx;
    }

    @Scheduled(fixedDelay = 15000, initialDelay = 2000)
    void ensure() {
        if (installed) return;
        try {
            if (emqx.getOrNull("/rules/{id}", RULE_ID) == null) {
                emqx.post("/rules", Map.of(
                        "id", RULE_ID,
                        "enable", true,
                        "description", "site-admin: republish ACL deny events for the site console",
                        "sql", "SELECT clientid, username, topic, action, result, authz_source, peerhost, timestamp "
                                + "FROM \"$events/client_check_authz_complete\" WHERE result = 'deny'",
                        "actions", List.of(Map.of(
                                "function", "republish",
                                "args", Map.of("topic", MonitorMqtt.AUTHZ_TOPIC, "qos", 0, "retain", false,
                                        "payload", "${.}", "mqtt_properties", Map.of(), "user_properties", "")))));
                log.info("EMQX rule {} created", RULE_ID);
            }
            installed = true;
        } catch (Exception e) {
            log.warn("EMQX rule {} not installed yet: {}", RULE_ID, e.getMessage());
        }
    }

    public boolean installed() {
        return installed;
    }
}
