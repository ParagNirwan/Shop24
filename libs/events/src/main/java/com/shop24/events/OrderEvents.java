package main.java.com.shop24.events;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Order Commands (input to saga)
 */
public sealed interface OrderCommand permits OrderCommand.CreateOrder, OrderCommand.CancelOrder {

    record CreateOrder(
        String orderId,
        String customerId,
        List<OrderItem> items,
        Address shippingAddress,
        Address billingAddress
    ) implements OrderCommand {}

    record CancelOrder(
        String orderId,
        String reason
    ) implements OrderCommand {}

    record OrderItem(
        String productId,
        int quantity,
        BigDecimal unitPrice
    ) {}

    record Address(
        String street,
        String city,
        String state,
        String zipCode,
        String country
    ) {}
}

/**
 * Order Events (output from saga)
 */
public sealed interface OrderEvent permits 
    OrderEvent.OrderCreated,
    OrderEvent.OrderStateChanged,
    OrderEvent.OrderConfirmed,
    OrderEvent.OrderCancelled,
    OrderEvent.OrderRejected {

    record OrderCreated(
        String eventId,
        Instant timestamp,
        String orderId,
        String customerId,
        BigDecimal totalAmount,
        List<OrderCommand.OrderItem> items
    ) implements OrderEvent {}

    record OrderStateChanged(
        String eventId,
        Instant timestamp,
        String orderId,
        String fromState,
        String toState,
        String trigger
    ) implements OrderEvent {}

    record OrderConfirmed(
        String eventId,
        Instant timestamp,
        String orderId
    ) implements OrderEvent {}

    record OrderCancelled(
        String eventId,
        Instant timestamp,
        String orderId,
        String reason
    ) implements OrderEvent {}

    record OrderRejected(
        String eventId,
        Instant timestamp,
        String orderId,
        String reason
    ) implements OrderEvent {}
}