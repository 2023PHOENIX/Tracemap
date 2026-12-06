package com.acme.quote;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

@AcmeApi
public class QuoteController {
    private final QuoteService quoteService;

    public QuoteController(QuoteService quoteService) {
        this.quoteService = quoteService;
    }

    @PostMapping("/quote")
    public String createQuote(@RequestBody String body) {
        return quoteService.computeQuote(body);
    }

    @Scheduled(cron = "0 0 * * * *")
    public void refreshQuotes() {
        quoteService.computeQuote("batch");
    }

    @KafkaListener(topics = "quote.requested")
    public void onQuoteRequested(String msg) {
        quoteService.computeQuote(msg);
    }
}
