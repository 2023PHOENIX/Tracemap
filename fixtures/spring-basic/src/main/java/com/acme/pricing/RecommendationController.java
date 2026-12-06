package com.acme.pricing;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class RecommendationController {
    private final RecommendationService svc;

    @GetMapping("/recommendation")
    public String recommend(@RequestParam String groupId) {
        return svc.build(groupId);
    }
}
