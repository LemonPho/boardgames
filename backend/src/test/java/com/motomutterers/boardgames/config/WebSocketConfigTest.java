package com.motomutterers.boardgames.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.config.SimpleBrokerRegistration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.StompWebSocketEndpointRegistration;

class WebSocketConfigTest {
    private final WebSocketConfig config = new WebSocketConfig(
        mock(WebSocketAuthInterceptor.class),
        List.of("http://localhost:5173", "https://boardgames.example.com")
    );

    @Test
    void brokerSendsHeartbeatsWithScheduler() {
        MessageBrokerRegistry registry = mock(MessageBrokerRegistry.class);
        SimpleBrokerRegistration broker = mock(SimpleBrokerRegistration.class, RETURNS_SELF);
        when(registry.enableSimpleBroker("/topic")).thenReturn(broker);

        config.configureMessageBroker(registry);

        ArgumentCaptor<long[]> heartbeat = ArgumentCaptor.forClass(long[].class);
        verify(broker).setHeartbeatValue(heartbeat.capture());
        assertArrayEquals(new long[]{10000, 10000}, heartbeat.getValue());

        ArgumentCaptor<TaskScheduler> scheduler = ArgumentCaptor.forClass(TaskScheduler.class);
        verify(broker).setTaskScheduler(scheduler.capture());
        ((ThreadPoolTaskScheduler) scheduler.getValue()).shutdown();

        verify(registry).setApplicationDestinationPrefixes("/app");
    }

    @Test
    void endpointAllowsOnlyConfiguredOrigins() {
        StompEndpointRegistry registry = mock(StompEndpointRegistry.class);
        StompWebSocketEndpointRegistration endpoint = mock(StompWebSocketEndpointRegistration.class, RETURNS_SELF);
        when(registry.addEndpoint(any(String[].class))).thenReturn(endpoint);

        config.registerStompEndpoints(registry);

        verify(registry).addEndpoint("/ws");
        verify(endpoint).setAllowedOriginPatterns("http://localhost:5173", "https://boardgames.example.com");
        verify(endpoint).withSockJS();
    }
}
