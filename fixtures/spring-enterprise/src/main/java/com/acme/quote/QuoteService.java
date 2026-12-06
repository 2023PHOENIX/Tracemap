package com.acme.quote;

import com.acme.http.AcmeClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

@Service
public class QuoteService {
    private final QuoteMapper mapper;
    private final JdbcTemplate jdbc;
    private final WebClient webClient;
    private final AcmeClient acmeClient;

    @Value("${partner.base-url}")
    private String partnerBaseUrl;

    public QuoteService(QuoteMapper mapper, JdbcTemplate jdbc, WebClient webClient, AcmeClient acmeClient) {
        this.mapper = mapper;
        this.jdbc = jdbc;
        this.webClient = webClient;
        this.acmeClient = acmeClient;
    }

    public String computeQuote(String id) {
        mapper.findQuoteHistory(id);
        jdbc.query("SELECT * FROM group_policy WHERE id = ?", rs -> {});
        webClient.get().uri(partnerBaseUrl + "/api/v1/rates").retrieve();
        return acmeClient.post("/internal/audit", id);
    }

    public void dynamicPlugin(String cls) throws Exception {
        Class.forName(cls);
    }
}
