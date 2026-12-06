package com.acme.pricing;

import lombok.RequiredArgsConstructor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

@Service
@RequiredArgsConstructor
public class RecommendationService {
    private final PricingRuleRepository repo;
    private final RestTemplate restTemplate;
    private final KafkaTemplate<String, String> kafkaTemplate;

    public String build(String groupId) {
        repo.findByName(groupId);
        String customer = restTemplate.getForObject("http://customer-service/customers/" + groupId, String.class);
        kafkaTemplate.send("pricing.recommended", groupId);
        return customer;
    }
}
