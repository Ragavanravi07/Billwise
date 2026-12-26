package com.billwise.gateway;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
public class GatewayStatusController {

    @GetMapping({"/", "/health"})
    public Mono<Map<String, String>> status() {
        return Mono.just(Map.of(
                "service", "billwise-api-gateway",
                "status", "UP",
                "routes", "/api/auth/**, /api/users/**, /api/merchants/**, /api/invoices/**, /api/deadlines/**, /api/copilot/**, /api/sales-invoices/**"
        ));
    }
}
