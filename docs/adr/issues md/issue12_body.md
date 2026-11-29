**Goal**: Build React 19 + TypeScript storefront with product list, cart, checkout, and live order status via SSE.

## What You'll Learn
- React 19 with TypeScript and Vite
- TanStack Query for server state
- SSE for real-time updates
- Modern React patterns (hooks, context, suspense)

## Tasks

### 1. Project Setup
```bash
cd frontend
npm create vite@latest storefront -- --template react-ts
cd storefront
npm install
npm install @tanstack/react-query axios
npm install -D tailwindcss postcss autoprefixer  # Optional: for styling
npx tailwindcss init -p
```

### 2. Project Structure
```
frontend/storefront/
├── src/
│   ├── api/
│   │   ├── client.ts           # Axios instance
│   │   ├── orders.ts           # Order API calls
│   │   └── products.ts         # Product API calls
│   ├── components/
│   │   ├── ProductCard.tsx
│   │   ├── ProductList.tsx
│   │   ├── Cart.tsx
│   │   ├── CartItem.tsx
│   │   ├── CheckoutForm.tsx
│   │   ├── OrderStatus.tsx     # SSE component
│   │   └── Header.tsx
│   ├── context/
│   │   └── CartContext.tsx     # Cart state management
│   ├── hooks/
│   │   ├── useProducts.ts      # TanStack Query hooks
│   │   ├── useOrder.ts
│   │   └── useSSE.ts           # Custom SSE hook
│   ├── pages/
│   │   ├── Home.tsx
│   │   ├── ProductDetail.tsx
│   │   ├── CartPage.tsx
│   │   ├── Checkout.tsx
│   │   └── OrderConfirmation.tsx
│   ├── types/
│   │   └── index.ts            # TypeScript interfaces
│   ├── App.tsx
│   ├── main.tsx
│   └── index.css
├── package.json
├── tsconfig.json
├── vite.config.ts
└── index.html
```

### 3. TypeScript Types (`src/types/index.ts`)
```typescript
export interface Product {
    id: string;
    name: string;
    description: string;
    price: number;
    imageUrl?: string;
    active: boolean;
}

export interface OrderItem {
    productId: string;
    quantity: number;
    name?: string;
    price?: number;
}

export interface CreateOrderRequest {
    customerId: string;
    totalAmount: number;
    items: OrderItem[];
}

export interface OrderResponse {
    orderId: string;
    state: OrderState;
}

export type OrderState = 
    | 'PENDING' 
    | 'FRAUD_CHECKED' 
    | 'STOCK_RESERVED' 
    | 'PAID' 
    | 'CONFIRMED' 
    | 'REJECTED' 
    | 'CANCELLED';

export interface OrderEvent {
    eventId: string;
    eventType: string;
    timestamp: string;
    sourceService: string;
    payload: OrderStateChangedPayload | OrderCreatedPayload;
}

export interface OrderStateChangedPayload {
    orderId: string;
    fromState: OrderState;
    toState: OrderState;
    trigger: string;
}

export interface OrderCreatedPayload {
    orderId: string;
    customerId: string;
    totalAmount: number;
    items: OrderItem[];
}
```

### 4. API Client (`src/api/client.ts`)
```typescript
import axios from 'axios';

export const apiClient = axios.create({
    baseURL: import.meta.env.VITE_API_URL || 'http://localhost:8080',
    headers: { 'Content-Type': 'application/json' },
    timeout: 10000,
});

// Request interceptor for auth (later)
apiClient.interceptors.request.use((config) => {
    const token = localStorage.getItem('auth_token');
    if (token) {
        config.headers.Authorization = `Bearer ${token}`;
    }
    return config;
});
```

### 5. TanStack Query Hooks (`src/hooks/useProducts.ts`)
```typescript
import { useQuery } from '@tanstack/react-query';
import { apiClient } from '../api/client';
import { Product } from '../types';

export function useProducts() {
    return useQuery({
        queryKey: ['products'],
        queryFn: async (): Promise<Product[]> => {
            const response = await apiClient.get('/api/products');
            return response.data;
        },
        staleTime: 30000,  // 30 seconds
    });
}

export function useProduct(id: string) {
    return useQuery({
        queryKey: ['products', id],
        queryFn: async (): Promise<Product> => {
            const response = await apiClient.get(`/api/products/${id}`);
            return response.data;
        },
        enabled: !!id,
    });
}
```

### 6. Cart Context (`src/context/CartContext.tsx`)
```typescript
import { createContext, useContext, useReducer, ReactNode } from 'react';
import { OrderItem } from '../types';

interface CartState {
    items: OrderItem[];
}

type CartAction =
    | { type: 'ADD_ITEM'; payload: OrderItem }
    | { type: 'REMOVE_ITEM'; payload: string }
    | { type: 'UPDATE_QUANTITY'; payload: { productId: string; quantity: number } }
    | { type: 'CLEAR_CART' };

const CartContext = createContext<{ state: CartState; dispatch: React.Dispatch<CartAction> } | null>(null);

function cartReducer(state: CartState, action: CartAction): CartState {
    switch (action.type) {
        case 'ADD_ITEM': {
            const existing = state.items.find(i => i.productId === action.payload.productId);
            if (existing) {
                return {
                    items: state.items.map(i =>
                        i.productId === action.payload.productId
                            ? { ...i, quantity: i.quantity + action.payload.quantity }
                            : i
                    )
                };
            }
            return { items: [...state.items, action.payload] };
        }
        case 'REMOVE_ITEM':
            return { items: state.items.filter(i => i.productId !== action.payload) };
        case 'UPDATE_QUANTITY':
            if (action.payload.quantity <= 0) {
                return { items: state.items.filter(i => i.productId !== action.payload.productId) };
            }
            return {
                items: state.items.map(i =>
                    i.productId === action.payload.productId
                        ? { ...i, quantity: action.payload.quantity }
                        : i
                )
            };
        case 'CLEAR_CART':
            return { items: [] };
        default:
            return state;
    }
}

export function CartProvider({ children }: { children: ReactNode }) {
    const [state, dispatch] = useReducer(cartReducer, { items: [] });
    
    // Persist to localStorage
    useEffect(() => {
        localStorage.setItem('cart', JSON.stringify(state.items));
    }, [state]);
    
    // Load from localStorage on init
    useEffect(() => {
        const saved = localStorage.getItem('cart');
        if (saved) {
            dispatch({ type: 'ADD_ITEM', payload: JSON.parse(saved) }); // Simplified
        }
    }, []);
    
    return (
        <CartContext.Provider value={{ state, dispatch }}>
            {children}
        </CartContext.Provider>
    );
}

export function useCart() {
    const context = useContext(CartContext);
    if (!context) throw new Error('useCart must be used within CartProvider');
    return context;
}
```

### 7. Custom SSE Hook (`src/hooks/useSSE.ts`)
```typescript
import { useEffect, useRef, useState, useCallback } from 'react';
import { OrderEvent, OrderState } from '../types';

export function useOrderSSE(orderId: string | null) {
    const [state, setState] = useState<OrderState | null>(null);
    const [events, setEvents] = useState<OrderEvent[]>([]);
    const [error, setError] = useState<string | null>(null);
    const eventSourceRef = useRef<EventSource | null>(null);
    
    useEffect(() => {
        if (!orderId) return;
        
        const es = new EventSource(`${import.meta.env.VITE_API_URL}/api/orders/${orderId}/stream`);
        eventSourceRef.current = es;
        
        es.onopen = () => setError(null);
        
        es.onmessage = (event) => {
            try {
                const orderEvent: OrderEvent = JSON.parse(event.data);
                setEvents(prev => [...prev, orderEvent]);
                
                if (orderEvent.eventType === 'OrderStateChanged') {
                    setState(orderEvent.payload.toState);
                } else if (orderEvent.eventType === 'OrderCreated') {
                    setState('PENDING');
                }
            } catch (e) {
                console.error('Failed to parse SSE message', e);
            }
        };
        
        es.onerror = () => {
            setError('Connection lost. Reconnecting...');
            es.close();
        };
        
        return () => es.close();
    }, [orderId]);
    
    return { state, events, error };
}
```

### 8. Order Status Component (`src/components/OrderStatus.tsx`)
```typescript
import { useOrderSSE } from '../hooks/useSSE';
import { OrderState } from '../types';

const STATE_ORDER: OrderState[] = [
    'PENDING', 'FRAUD_CHECKED', 'STOCK_RESERVED', 'PAID', 'CONFIRMED'
];

const STATE_LABELS: Record<OrderState, string> = {
    PENDING: 'Order Placed',
    FRAUD_CHECKED: 'Fraud Check',
    STOCK_RESERVED: 'Stock Reserved',
    PAID: 'Payment Complete',
    CONFIRMED: 'Confirmed',
    REJECTED: 'Rejected',
    CANCELLED: 'Cancelled',
};

const STATE_COLORS: Record<OrderState, string> = {
    PENDING: 'bg-yellow-500',
    FRAUD_CHECKED: 'bg-blue-500',
    STOCK_RESERVED: 'bg-indigo-500',
    PAID: 'bg-purple-500',
    CONFIRMED: 'bg-green-500',
    REJECTED: 'bg-red-500',
    CANCELLED: 'bg-gray-500',
};

interface OrderStatusProps {
    orderId: string;
    initialState?: OrderState;
}

export function OrderStatus({ orderId, initialState }: OrderStatusProps) {
    const { state, events, error } = useOrderSSE(orderId);
    const currentState = state || initialState || 'PENDING';
    const currentIndex = STATE_ORDER.indexOf(currentState);
    
    return (
        <div className="space-y-4">
            <h2 className="text-xl font-semibold">Order Timeline</h2>
            
            {error && <div className="text-red-500 text-sm">{error}</div>}
            
            <div className="relative">
                {/* Vertical line */}
                <div className="absolute left-6 top-0 bottom-0 w-0.5 bg-gray-200" />
                
                {STATE_ORDER.map((s, i) => (
                    <div key={s} className="relative pl-16 py-2">
                        <div className="absolute left-4 top-3 flex items-center justify-center w-8 h-8 rounded-full border-4 border-white
                            {{
                                [STATE_COLORS[s]]: i <= currentIndex,
                                'bg-gray-200': i > currentIndex,
                            }}
                        ">
                            {i <= currentIndex && <span className="text-white text-xs">✓</span>}
                        </div>
                        <div className="text-sm">
                            <span className={`font-medium {{
                                'text-gray-900': i <= currentIndex,
                                'text-gray-400': i > currentIndex,
                            }}`}>
                                {STATE_LABELS[s]}
                            </span>
                            {events.find(e => e.payload?.toState === s) && (
                                <span className="text-xs text-gray-500 ml-2">
                                    {new Date(events.find(e => e.payload?.toState === s)!.timestamp).toLocaleTimeString()}
                                </span>
                            )}
                        </div>
                    </div>
                ))}
                
                {/* Terminal states */}
                {['REJECTED', 'CANCELLED'].includes(currentState) && (
                    <div className="mt-4 p-4 bg-red-50 border border-red-200 rounded">
                        <p className="text-red-700">
                            Order {currentState.toLowerCase()}: {events.find(e => e.payload?.toState === currentState)?.payload?.trigger || 'No reason'}
                        </p>
                    </div>
                )}
            </div>
        </div>
    );
}
```

### 9. Checkout Flow
```typescript
// src/pages/Checkout.tsx
import { useCart } from '../context/CartContext';
import { useMutation } from '@tanstack/react-query';
import { apiClient } from '../api/client';
import { useNavigate } from 'react-router-dom';

export function Checkout() {
    const { state: cart, dispatch } = useCart();
    const navigate = useNavigate();
    
    const createOrderMutation = useMutation({
        mutationFn: async (customerId: string) => {
            const totalAmount = cart.items.reduce((sum, item) => sum + (item.price || 0) * item.quantity, 0);
            const response = await apiClient.post('/api/orders', {
                customerId,
                totalAmount,
                items: cart.items,
            });
            return response.data;
        },
        onSuccess: (data) => {
            dispatch({ type: 'CLEAR_CART' });
            navigate(`/order/${data.orderId}`);
        },
    });
    
    const handleSubmit = (e: React.FormEvent<HTMLFormElement>) => {
        e.preventDefault();
        const formData = new FormData(e.currentTarget);
        createOrderMutation.mutate(formData.get('customerId') as string);
    };
    
    return (
        <form onSubmit={handleSubmit} className="max-w-md mx-auto space-y-4">
            {/* Customer info fields */}
            <input name="customerId" placeholder="Customer ID" required />
            <button type="submit" disabled={createOrderMutation.isPending}>
                {createOrderMutation.isPending ? 'Placing Order...' : 'Place Order'}
            </button>
            {createOrderMutation.isError && (
                <p className="text-red-500">{createOrderMutation.error?.message}</p>
            )}
        </form>
    );
}
```

### 10. Configuration
```env
# .env
VITE_API_URL=http://localhost:8080
```

## JavaScript/TypeScript Features to Practice
- **TypeScript** interfaces and types
- **React 19** features: `use` hook, `useOptimistic` (when stable)
- **TanStack Query** for server state (caching, deduplication, retries)
- **SSE** with EventSource API
- **Context + Reducer** for client state
- **Custom hooks** for reusable logic

## Acceptance Criteria
- [ ] Product list page with data from gateway
- [ ] Product detail page
- [ ] Cart with add/remove/update quantity (persisted to localStorage)
- [ ] Checkout form creates order via gateway
- [ ] Order confirmation page with live SSE timeline
- [ ] Timeline shows all saga states with timestamps
- [ ] No TypeScript errors (`npm run typecheck`)
- [ ] Lint passes (`npm run lint`)