package com.acme.pricing;

import org.springframework.data.jpa.repository.JpaRepository;

public interface PricingRuleRepository extends JpaRepository<PricingRule, Long> {
    PricingRule findByName(String name);
}
