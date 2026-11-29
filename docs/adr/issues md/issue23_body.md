## Goal
SSE endpoint that streams order state changes to admin dashboard in real-time.

## What You'll Learn
- Spring SSE with SseEmitter
- Kafka to SSE bridging
- React EventSource integration

## Tasks

### 1. SSE Endpoint in Gateway or Order Service
```java
@RestController
@RequestMapping("/api/admin/orders")
@RequiredArgsConstructor
public class AdminOrderStreamController {
    
    private final KafkaConsumer<String, EventEnvelope<OrderEvent>> consumer;
    
    @GetMapping("/{orderId}/stream")
    public SseEmitter streamOrderEvents(@PathVariable String orderId) {
        SseEmitter emitter = new SseEmitter(3600000L); // 1 hour timeout
        
        // Register emitter
        sseRegistry.add(orderId, emitter);
        
        emitter.onCompletion(() -> sseRegistry.remove(orderId, emitter));
        emitter.onTimeout(() -> sseRegistry.remove(orderId, emitter));
        emitter.onError(e -> sseRegistry.remove(orderId, emitter));
        
        // Send current state immediately
        Order order = orderRepository.findById(orderId).orElseThrow();
        emitter.send(SseEmitter.event()
            .name("state")
            .data(Map.of("state", order.getState(), "timestamp", order.getUpdatedAt())));
        
        return emitter;
    }
}
```

### 2. SSE Registry (Manages Connections)
```java
@Component
public class SseRegistry {
    
    private final Map<String, List<SseEmitter>> emitters = new ConcurrentHashMap<>();
    
    public void add(String orderId, SseEmitter emitter) {
        emitters.computeIfAbsent(orderId, k -> Collections.synchronizedList(new ArrayList<>())).add(emitter);
    }
    
    public void remove(String orderId, SseEmitter emitter) {
        emitters.computeIfPresent(orderId, (k, list) -> {
            list.remove(emitter);
            return list.isEmpty() ? null : list;
        });
    }
    
    public void broadcast(String orderId, Object event) {
        List<SseEmitter> list = emitters.get(orderId);
        if (list != null) {
            list.removeIf(emitter -> {
                try {
                    emitter.send(SseEmitter.event().data(event));
                    return false;
                } catch (Exception e) {
                    return true; // Remove failed emitters
                }
            });
        }
    }
}
```

### 3. Kafka Consumer Bridges to SSE
```java
@Component
@RequiredArgsConstructor
public class OrderEventToSseBridge {
    
    private final SseRegistry sseRegistry;
    
    @KafkaListener(topics = "order.events", groupId = "gateway-sse")
    public void onOrderEvent(EventEnvelope<OrderEvent> envelope) {
        OrderEvent event = envelope.payload();
        String orderId = extractOrderId(event);
        
        if (orderId != null) {
            sseRegistry.broadcast(orderId, Map.of(
                "eventId", envelope.eventId(),
                "eventType", envelope.eventType(),
                "timestamp", envelope.timestamp(),
                "payload", event
            ));
        }
    }
    
    private String extractOrderId(OrderEvent event) {
        return switch (event) {
            case OrderCreated oc -> oc.orderId();
            case OrderStateChanged osc -> osc.orderId();
            case OrderConfirmed oc -> oc.orderId();
            case OrderCancelled oc -> oc.orderId();
            case OrderRejected oc -> oc.orderId();
            default -> null;
        };
    }
}
```

### 4. Frontend SSE Hook (React)
```typescript
// src/hooks/useOrderSSE.ts
export function useOrderSSE(orderId: string | null) {
    const [state, setState] = useState<OrderState | null>(null);
    const [events, setEvents] = useState<OrderEvent[]>([]);
    
    useEffect(() => {
        if (!orderId) return;
        
        const es = new EventSource(`${API_URL}/api/admin/orders/${orderId}/stream`);
        
        es.onmessage = (event) => {
            const data = JSON.parse(event.data);
            setEvents(prev => [...prev, data]);
            if (data.eventType === 'OrderStateChanged') {
                setState(data.payload.toState);
            }
        };
        
        return () => es.close();
    }, [orderId]);
    
    return { state, events };
}
```

## Acceptance Criteria
- [ ] SSE endpoint at `/api/admin/orders/{id}/stream`
- [ ] Streams OrderStateChanged events in real-time
- [ ] Sends initial state on connect
- [ ] Handles reconnection on disconnect
- [ ] Multiple admin tabs can watch same order
- [ ] Frontend timeline updates without refresh