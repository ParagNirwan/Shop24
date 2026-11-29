**Goal**: Build API Gateway with Spring Cloud Gateway, JWT authentication, rate limiting, and SSE proxy.

## What You'll Learn
- Spring Cloud Gateway routing and filters
- JWT validation and token propagation
- Rate limiting with Redis/Resilience4j
- Proxying SSE through gateway

## Tasks

### 1. Dependencies (gateway/pom.xml)
```xml
<dependencies>
    <dependency>
        <groupId>org.springframework.cloud</groupId>
        <artifactId>spring-cloud-starter-gateway</artifactId>
    </dependency>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-oauth2-resource-server</artifactId>
    </dependency>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-webflux</artifactId>
    </dependency>
    <dependency>
        <groupId>io.github.resilience4j</groupId>
        <artifactId>resilience4j-spring-boot3</artifactId>
    </dependency>
    <dependency>
        <groupId>io.github.resilience4j</groupId>
        <artifactId>resilience4j-ratelimiter</artifactId>
    </dependency>
</dependencies>
```

### 2. Configuration (application.properties)
```properties
server.port=8080

# JWT
spring.security.oauth2.resourceserver.jwt.jwk-set-uri=http://localhost:8080/realms/shop24/protocol/openid-connect/certs
# Or for local testing with static key:
spring.security.oauth2.resourceserver.jwt.public-key-location=classpath:keys/public.pem

# Gateway Routes
spring.cloud.gateway.routes[0].id=order-service
spring.cloud.gateway.routes[0].uri=lb://order-service
spring.cloud.gateway.routes[0].predicates[0]=Path=/api/orders/**
spring.cloud.gateway.routes[0].filters[0]=StripPrefix=1

spring.cloud.gateway.routes[1].id=inventory-service
spring.cloud.gateway.routes[1].uri=lb://inventory-service
spring.cloud.gateway.routes[1].predicates[0]=Path=/api/inventory/**
spring.cloud.gateway.routes[1].filters[0]=StripPrefix=1

spring.cloud.gateway.routes[2].id=payment-service
spring.cloud.gateway.routes[2].uri=lb://payment-service
spring.cloud.gateway.routes[2].predicates[0]=Path=/api/payments/**
spring.cloud.gateway.routes[2].filters[0]=StripPrefix=1

spring.cloud.gateway.routes[3].id=fraud-service
spring.cloud.gateway.routes[3].uri=lb://fraud-service
spring.cloud.gateway.routes[3].predicates[0]=Path=/api/fraud/**
spring.cloud.gateway.routes[3].filters[0]=StripPrefix=1

spring.cloud.gateway.routes[4].id=products-public
spring.cloud.gateway.routes[4].uri=lb://inventory-service
spring.cloud.gateway.routes[4].predicates[0]=Path=/api/products/**
spring.cloud.gateway.routes[4].filters[0]=StripPrefix=1

# Admin routes (require ADMIN role)
spring.cloud.gateway.routes[5].id=admin
spring.cloud.gateway.routes[5].uri=lb://order-service
spring.cloud.gateway.routes[5].predicates[0]=Path=/api/admin/**
spring.cloud.gateway.routes[5].filters[0]=StripPrefix=1

# SSE Route (special handling)
spring.cloud.gateway.routes[6].id=order-sse
spring.cloud.gateway.routes[6].uri=lb://order-service
spring.cloud.gateway.routes[6].predicates[0]=Path=/api/orders/**/stream
spring.cloud.gateway.routes[6].filters[0]=StripPrefix=1

# Rate Limiting
spring.cloud.gateway.filter.ratelimiter.enabled=true

# Resilience4j Rate Limiter
resilience4j.ratelimiter.instances.default.limit-for-period=100
resilience4j.ratelimiter.instances.default.limit-refresh-period=1s
resilience4j.ratelimiter.instances.default.timeout-duration=0

resilience4j.ratelimiter.instances.checkout.limit-for-period=10
resilience4j.ratelimiter.instances.checkout.limit-refresh-period=1s

resilience4j.ratelimiter.instances.flashsale.limit-for-period=50
resilience4j.ratelimiter.instances.flashsale.limit-refresh-period=1s
```

### 3. JWT Authentication Filter
```java
@Component
public class JwtAuthenticationFilter implements GatewayFilter {
    
    private final ReactiveJwtDecoder jwtDecoder;
    
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        
        // Public paths - no auth required
        if (isPublicPath(path)) {
            return chain.filter(exchange);
        }
        
        String authHeader = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return unauthorized(exchange);
        }
        
        String token = authHeader.substring(7);
        
        return jwtDecoder.decode(token)
            .flatMap(jwt -> {
                // Extract claims and add as headers for downstream services
                String userId = jwt.getClaimAsString("sub");
                String roles = jwt.getClaimAsStringList("roles").stream().collect(Collectors.joining(","));
                
                ServerHttpRequest mutatedRequest = exchange.getRequest().mutate()
                    .header("X-User-Id", userId)
                    .header("X-User-Roles", roles)
                    .build();
                
                return chain.filter(exchange.mutate().request(mutatedRequest).build());
            })
            .onErrorResume(e -> unauthorized(exchange));
    }
    
    private boolean isPublicPath(String path) {
        return path.startsWith("/api/products") || 
               path.startsWith("/api/orders") && path.endsWith("/stream") || // SSE for order status
               path.equals("/actuator/health");
    }
    
    private Mono<Void> unauthorized(ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
        return exchange.getResponse().setComplete();
    }
}
```

### 4. Rate Limiter Configuration
```java
@Configuration
public class RateLimiterConfig {
    
    @Bean
    public RouteLocator customRouteLocator(RouteLocatorBuilder builder) {
        return builder.routes()
            .route("checkout", r -> r.path("/api/orders")
                .filters(f -> f.requestRateLimiter(c -> c
                    .setRateLimiter(checkoutRateLimiter())
                    .setKeyResolver(userKeyResolver())))
                .uri("lb://order-service"))
            
            .route("flash-sale", r -> r.path("/api/admin/benchmark/flash-sale")
                .filters(f -> f.requestRateLimiter(c -> c
                    .setRateLimiter(flashSaleRateLimiter())
                    .setKeyResolver(ipKeyResolver())))
                .uri("lb://order-service"))
            
            .build();
    }
    
    @Bean
    public RequestRateLimiter checkoutRateLimiter() {
        return new RedisRateLimiter(10, 10); // 10 req/s per user
    }
    
    @Bean
    public RequestRateLimiter flashSaleRateLimiter() {
        return new RedisRateLimiter(50, 50); // 50 req/s per IP
    }
    
    @Bean
    public KeyResolver userKeyResolver() {
        return exchange -> {
            String userId = exchange.getRequest().getHeaders().getFirst("X-User-Id");
            return Mono.justOrEmpty(userId).defaultIfEmpty("anonymous");
        };
    }
    
    @Bean
    public KeyResolver ipKeyResolver() {
        return exchange -> Mono.just(exchange.getRequest().getRemoteAddress().getAddress().getHostAddress());
    }
}
```

### 5. SSE Proxy Support
```java
@Configuration
public class SseConfig {
    
    @Bean
    public WebFluxConfigurer webFluxConfigurer() {
        return config -> config.addCorsMappings(mapping -> mapping
            .addMapping("/**")
            .allowedOrigins("http://localhost:5173")  // Vite dev server
            .allowedMethods("*")
            .allowedHeaders("*")
            .allowCredentials(true));
    }
    
    // Gateway handles SSE automatically for text/event-stream
    // Just need to ensure route doesn't buffer
    @Bean
    public RouteLocator sseRouteLocator(RouteLocatorBuilder builder) {
        return builder.routes()
            .route("order-sse", r -> r.path("/api/orders/**/stream")
                .filters(f -> f
                    .removeRequestHeader("Accept-Encoding")  // No compression for SSE
                    .removeResponseHeader("Content-Length")) // Chunked transfer
                .uri("lb://order-service"))
            .build();
    }
}
```

### 6. CORS Configuration
```java
@Configuration
public class CorsConfig {
    
    @Bean
    public CorsWebFilter corsWebFilter() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(List.of("http://localhost:5173"));
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setAllowCredentials(true);
        config.setMaxAge(3600L);
        
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        
        return new CorsWebFilter(source);
    }
}
```

### 7. Health & Metrics Endpoints
```properties
management.endpoints.web.exposure.include=health,info,metrics,prometheus,gatway
management.endpoint.health.show-details=always
management.endpoint.gateway.enabled=true
```

## Acceptance Criteria
- [ ] Gateway routes all service paths correctly
- [ ] JWT validation on protected routes
- [ ] User ID and roles passed as headers to downstream
- [ ] Rate limiting: 100 req/s global, 10 req/s checkout per user, 50 req/s flash sale per IP
- [ ] SSE works through gateway (order status stream)
- [ ] CORS configured for frontend origin
- [ ] Public routes accessible without auth (/api/products, /api/orders/**/stream)
- [ ] Integration test: valid JWT -> 200, invalid JWT -> 401, rate limit -> 429