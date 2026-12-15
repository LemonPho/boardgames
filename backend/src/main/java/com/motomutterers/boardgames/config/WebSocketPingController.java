package com.motomutterers.boardgames.config;

import org.springframework.messaging.simp.annotation.SubscribeMapping;
import org.springframework.stereotype.Controller;

@Controller
public class WebSocketPingController {
    // Liveness probe for clients resuming from sleep: subscribing to /app/ping gets one
    // immediate reply on that same session (sent straight back, not via the broker, so
    // nobody else sees it). A client that gets no reply knows its socket is dead and
    // reconnects. Only connected sessions can subscribe, and CONNECT requires a valid JWT.
    @SubscribeMapping("/ping")
    public String ping() {
        return "pong";
    }
}
