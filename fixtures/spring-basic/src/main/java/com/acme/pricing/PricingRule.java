package com.acme.pricing;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "pricing_rules")
public class PricingRule {
    @Id
    private Long id;
    private String name;
}
