package com.motomutterers.boardgames.config;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {
    // Heartbeat interval both ways, in ms. The client uses the same value.
    static final long HEARTBEAT_MS = 10000;

    private final WebSocketAuthInterceptor webSocketAuthInterceptor;

    // Same property and binding as SecurityConfig's REST CORS origins, so the socket
    // accepts exactly the sites the REST API does (localhost in dev, the public host in prod).
    private final List<String> allowedOrigins;

    public WebSocketConfig(
        WebSocketAuthInterceptor webSocketAuthInterceptor,
        @Value("${app.cors.allowed-origins}") List<String> allowedOrigins
    ) {
        this.webSocketAuthInterceptor = webSocketAuthInterceptor;
        this.allowedOrigins = allowedOrigins;
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry config) {
        // Heartbeats both ways: lets each side detect a connection that died silently,
        // e.g. a phone that slept or lost the network, instead of sitting on a dead socket.
        // The simple broker only sends heartbeats when it has a TaskScheduler; without
        // one it advertises 0,0 and the client's heartbeat settings have no effect.
        config.enableSimpleBroker("/topic")
            .setHeartbeatValue(new long[]{HEARTBEAT_MS, HEARTBEAT_MS})
            .setTaskScheduler(heartbeatScheduler());
        config.setApplicationDestinationPrefixes("/app");
    }

    @Bean
    public ThreadPoolTaskScheduler heartbeatScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("ws-heartbeat-");
        scheduler.initialize();
        return scheduler;
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        // Restricted to the configured origins rather than "*", so arbitrary websites
        // can't open a socket to the API from a user's browser.
        registry.addEndpoint("/ws")
                .setAllowedOriginPatterns(allowedOrigins.toArray(String[]::new))
                .withSockJS();
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(webSocketAuthInterceptor);
    }
}
