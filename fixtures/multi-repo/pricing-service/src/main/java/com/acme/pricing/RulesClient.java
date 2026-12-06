package com.acme.pricing;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;

@FeignClient(name = "rules-service", path = "/api/v1")
public interface RulesClient {
    @GetMapping("/rules")
    String getRules();
}
