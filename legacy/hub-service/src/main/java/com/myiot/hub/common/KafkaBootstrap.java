package com.myiot.hub.common;

import com.myiot.hub.registry.TopicProvisioner;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 기동 시 공통 토픽 생성 + DB에 있는 모든 사이트의 토픽 프로비저닝.
 * 컨슈머·상태 복원보다 먼저 실행되도록 이 빈에 의존시킨다.
 */
@Component
public class KafkaBootstrap {
    private static final Logger log = LoggerFactory.getLogger(KafkaBootstrap.class);
    private final TopicProvisioner topics;
    private final JdbcTemplate jdbc;

    public KafkaBootstrap(TopicProvisioner topics, JdbcTemplate jdbc) {
        this.topics = topics;
        this.jdbc = jdbc;
    }

    @PostConstruct
    void init() {
        log.info("common topics: {}", topics.ensure(TopicProvisioner.commonTopics()));
        for (String site : jdbc.queryForList("select site_code from site where status <> 'RETIRED'", String.class)) {
            var r = topics.ensure(TopicProvisioner.siteTopics(site));
            if (TopicProvisioner.allOk(r)) jdbc.update("update site set topics_provisioned_at = now() where site_code = ?", site);
            log.info("site {} topics: {}", site, r);
        }
    }
}
