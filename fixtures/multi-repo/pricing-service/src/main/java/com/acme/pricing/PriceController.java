package com.acme.pricing;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/prices")
public class PriceController {
    private final JdbcTemplate jdbc;
    private final RulesClient rulesClient;

    public PriceController(JdbcTemplate jdbc, RulesClient rulesClient) {
        this.jdbc = jdbc;
        this.rulesClient = rulesClient;
    }

    @GetMapping("/{id}")
    public String getPrice(@PathVariable String id) {
        jdbc.query("SELECT * FROM price_catalog WHERE id = ?", rs -> {});
        return rulesClient.getRules();
    }
}
