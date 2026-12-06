package com.acme.rules;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class RulesController {
    private final JdbcTemplate jdbc;
    private final KafkaTemplate<String, String> kafka;

    public RulesController(JdbcTemplate jdbc, KafkaTemplate<String, String> kafka) {
        this.jdbc = jdbc;
        this.kafka = kafka;
    }

    @GetMapping("/rules")
    public String listRules() {
        jdbc.query("SELECT * FROM pricing_rules", rs -> {});
        kafka.send("rules.evaluated", "ok");
        return "[]";
    }
}
