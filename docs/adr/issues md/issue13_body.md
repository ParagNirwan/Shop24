**Goal**: Build admin dashboard with saga timeline, fraud review queue, DLT viewer, and flash sale demo button.

## What You'll Learn
- Admin UI patterns (tables, detail views, real-time updates)
- Role-based access
- Complex data visualization (timeline)
- Integrating with backend admin APIs

## Tasks

### 1. Project Setup (Same React app, different routes)
```
frontend/storefront/
├── src/
│   ├── admin/
│   │   ├── pages/
│   │   │   ├── AdminLayout.tsx
│   │   │   ├── OrdersPage.tsx
│   │   │   ├── OrderDetail.tsx
│   │   │   ├── FraudReviewPage.tsx
│   │   │   ├── DltViewerPage.tsx
│   │   │   └── BenchmarksPage.tsx
│   │   ├── components/
│   │   │   ├── SagaTimeline.tsx
│   │   │   ├── FraudReviewCard.tsx
│   │   │   ├── DltMessageCard.tsx
│   │   │   └── FlashSaleButton.tsx
│   │   └── hooks/
│   │       ├── useOrders.ts
│   │       ├── useFraudQueue.ts
│   │       └── useDltMessages.ts
```

### 2. Admin Layout with Auth
```typescript
// src/admin/components/AdminLayout.tsx
import { Outlet, NavLink, useNavigate } from 'react-router-dom';
import { useAuth } from '../../hooks/useAuth';

export function AdminLayout() {
    const { user, logout } = useAuth();
    const navigate = useNavigate();
    
    if (!user || user.role !== 'ADMIN') {
        return <Navigate to="/login" replace />;
    }
    
    return (
        <div className="min-h-screen bg-gray-50">
            <header className="bg-white shadow">
                <nav className="max-w-7xl mx-auto px-4 py-4 flex justify-between">
                    <h1 className="text-xl font-bold">Shop24 Admin</h1>
                    <div className="flex gap-4">
                        <NavLink to="/admin/orders" className={({isActive}) => isActive ? 'text-blue-600' : 'text-gray-600'}>Orders</NavLink>
                        <NavLink to="/admin/fraud" className={({isActive}) => isActive ? 'text-blue-600' : 'text-gray-600'}>Fraud Review</NavLink>
                        <NavLink to="/admin/dlt" className={({isActive}) => isActive ? 'text-blue-600' : 'text-gray-600'}>DLT Viewer</NavLink>
                        <NavLink to="/admin/benchmarks" className={({isActive}) => isActive ? 'text-blue-600' : 'text-gray-600'}>Benchmarks</NavLink>
                        <button onClick={logout} className="text-gray-600 hover:text-gray-900">Logout</button>
                    </div>
                </nav>
            </header>
            <main className="max-w-7xl mx-auto px-4 py-8">
                <Outlet />
            </main>
        </div>
    );
}
```

### 3. Orders Page with Pagination/Filtering
```typescript
// src/admin/pages/OrdersPage.tsx
import { useOrders } from '../hooks/useOrders';
import { OrderSummary } from '../types';

export function OrdersPage() {
    const [filters, setFilters] = useState({ state: '', page: 0, size: 20 });
    const { data, isLoading } = useOrders(filters);
    
    return (
        <div>
            <div className="flex justify-between mb-6">
                <h1 className="text-2xl font-bold">Orders</h1>
                <div className="flex gap-2">
                    <select value={filters.state} onChange={e => setFilters({...filters, state: e.target.value})} className="border p-2 rounded">
                        <option value="">All States</option>
                        <option value="PENDING">PENDING</option>
                        <option value="FRAUD_CHECKED">FRAUD_CHECKED</option>
                        <option value="STOCK_RESERVED">STOCK_RESERVED</option>
                        <option value="PAID">PAID</option>
                        <option value="CONFIRMED">CONFIRMED</option>
                        <option value="REJECTED">REJECTED</option>
                        <option value="CANCELLED">CANCELLED</option>
                    </select>
                </div>
            </div>
            
            <table className="w-full bg-white rounded shadow">
                <thead className="bg-gray-50">
                    <tr>
                        <th className="p-3 text-left">Order ID</th>
                        <th className="p-3 text-left">Customer</th>
                        <th className="p-3 text-left">Amount</th>
                        <th className="p-3 text-left">State</th>
                        <th className="p-3 text-left">Created</th>
                        <th className="p-3 text-left">Actions</th>
                    </tr>
                </thead>
                <tbody>
                    {data?.content.map((order: OrderSummary) => (
                        <tr key={order.id} className="border-t hover:bg-gray-50">
                            <td className="p-3 font-mono text-sm">{order.id.slice(0,8)}...</td>
                            <td className="p-3">{order.customerId}</td>
                            <td className="p-3">${order.totalAmount.toFixed(2)}</td>
                            <td className="p-3">
                                <span className={`px-2 py-1 rounded text-xs font-medium
                                    ${getStateColor(order.state)}
                                `}>
                                    {order.state}
                                </span>
                            </td>
                            <td className="p-3 text-sm text-gray-500">
                                {new Date(order.createdAt).toLocaleString()}
                            </td>
                            <td className="p-3">
                                <button onClick={() => navigate(`/admin/orders/${order.id}`)}
                                    className="text-blue-600 hover:underline text-sm">View</button>
                            </td>
                        </tr>
                    ))}
                </tbody>
            </table>
            
            {/* Pagination */}
            <div className="flex justify-center gap-2 mt-4">
                <button disabled={filters.page === 0} onClick={() => setFilters({...filters, page: filters.page - 1})}>Previous</button>
                <span>Page {filters.page + 1}</span>
                <button disabled={!data?.hasNext} onClick={() => setFilters({...filters, page: filters.page + 1})}>Next</button>
            </div>
        </div>
    );
}

function getStateColor(state: string) {
    const colors: Record<string, string> = {
        CONFIRMED: 'bg-green-100 text-green-800',
        REJECTED: 'bg-red-100 text-red-800',
        CANCELLED: 'bg-gray-100 text-gray-800',
        PAID: 'bg-purple-100 text-purple-800',
        STOCK_RESERVED: 'bg-indigo-100 text-indigo-800',
        FRAUD_CHECKED: 'bg-blue-100 text-blue-800',
        PENDING: 'bg-yellow-100 text-yellow-800',
    };
    return colors[state] || 'bg-gray-100 text-gray-800';
}
```

### 4. Saga Timeline Component (Reusable)
```typescript
// src/admin/components/SagaTimeline.tsx
import { OrderEvent } from '../../types';

interface SagaTimelineProps {
    events: OrderEvent[];
    currentState: string;
}

const STATE_FLOW = ['PENDING', 'FRAUD_CHECKED', 'STOCK_RESERVED', 'PAID', 'CONFIRMED'];

export function SagaTimeline({ events, currentState }: SagaTimelineProps) {
    const currentIndex = STATE_FLOW.indexOf(currentState);
    
    // Filter state change events
    const stateEvents = events
        .filter(e => e.eventType === 'OrderStateChanged')
        .sort((a, b) => new Date(a.timestamp).getTime() - new Date(b.timestamp).getTime());
    
    return (
        <div className="space-y-4">
            <h3 className="font-semibold">Saga Timeline</h3>
            
            <div className="relative pl-8">
                {/* Vertical line */}
                <div className="absolute left-4 top-0 bottom-0 w-0.5 bg-gray-200" />
                
                {STATE_FLOW.map((state, i) => {
                    const event = stateEvents.find(e => e.payload?.toState === state);
                    const isCompleted = i <= currentIndex;
                    const isCurrent = i === currentIndex && !['REJECTED', 'CANCELLED'].includes(currentState);
                    
                    return (
                        <div key={state} className="relative pb-6">
                            <div className="absolute left-0 top-1 flex items-center justify-center w-8 h-8 rounded-full border-4 border-white
                                {{
                                    'bg-green-500': isCompleted && !isCurrent,
                                    'bg-blue-500 animate-pulse': isCurrent,
                                    'bg-gray-200': !isCompleted,
                                }}
                            ">
                                {isCompleted && !isCurrent && <span className="text-white text-xs">✓</span>}
                            </div>
                            
                            <div className="ml-12">
                                <div className="font-medium text-gray-900">{getStateLabel(state)}</div>
                                {event && (
                                    <div className="text-sm text-gray-500 flex gap-4">
                                        <span>Trigger: {event.payload.trigger}</span>
                                        <span>Time: {new Date(event.timestamp).toLocaleString()}</span>
                                        <span>Service: {event.sourceService}</span>
                                    </div>
                                )}
                                {!event && isCompleted && (
                                    <div className="text-sm text-gray-400">Completed</div>
                                )}
                                {!event && !isCompleted && (
                                    <div className="text-sm text-gray-400">Pending...</div>
                                )}
                            </div>
                        </div>
                    );
                })}
                
                {/* Terminal states */}
                {['REJECTED', 'CANCELLED'].includes(currentState) && (
                    <div className="ml-12 mt-4 p-4 bg-red-50 border border-red-200 rounded">
                        <p className="font-medium text-red-700">Order {currentState.toLowerCase()}</p>
                        <p className="text-sm text-red-600">
                            {stateEvents.find(e => e.payload?.toState === currentState)?.payload?.trigger || 'No reason provided'}
                        </p>
                    </div>
                )}
            </div>
        </div>
    );
}

function getStateLabel(state: string) {
    const labels: Record<string, string> = {
        PENDING: 'Order Placed',
        FRAUD_CHECKED: 'Fraud Check Complete',
        STOCK_RESERVED: 'Stock Reserved',
        PAID: 'Payment Authorized',
        CONFIRMED: 'Order Confirmed',
        REJECTED: 'Rejected (Fraud)',
        CANCELLED: 'Cancelled',
    };
    return labels[state] || state;
}
```

### 5. Order Detail Page (Uses Timeline)
```typescript
// src/admin/pages/OrderDetail.tsx
import { useOrderDetail } from '../hooks/useOrders';
import { SagaTimeline } from '../components/SagaTimeline';

export function OrderDetail({ params }: { params: { id: string } }) {
    const { data: order, isLoading } = useOrderDetail(params.id);
    
    if (isLoading) return <div>Loading...</div>;
    if (!order) return <div>Order not found</div>;
    
    return (
        <div className="space-y-8">
            <div className="flex justify-between items-center">
                <h1 className="text-2xl font-bold">Order {order.id.slice(0,8)}...</h1>
                <span className={`px-3 py-1 rounded text-sm font-medium ${getStateColor(order.state)}`}>
                    {order.state}
                </span>
            </div>
            
            <div className="grid grid-cols-1 md:grid-cols-2 gap-6">
                <div className="bg-white p-6 rounded shadow">
                    <h3 className="font-semibold mb-4">Order Details</h3>
                    <dl className="space-y-2 text-sm">
                        <div className="flex justify-between"><dt>Customer</dt><dd>{order.customerId}</dd></div>
                        <div className="flex justify-between"><dt>Total</dt><dd>${order.totalAmount.toFixed(2)}</dd></div>
                        <div className="flex justify-between"><dt>Created</dt><dd>{new Date(order.createdAt).toLocaleString()}</dd></div>
                        <div className="flex justify-between"><dt>Updated</dt><dd>{new Date(order.updatedAt).toLocaleString()}</dd></div>
                    </dl>
                </div>
                
                <div className="bg-white p-6 rounded shadow">
                    <h3 className="font-semibold mb-4">Items</h3>
                    <ul className="space-y-2 text-sm">
                        {order.items.map((item, i) => (
                            <li key={i} className="flex justify-between border-b pb-2">
                                <span>{item.name} x {item.quantity}</span>
                                <span>${(item.price * item.quantity).toFixed(2)}</span>
                            </li>
                        ))}
                    </ul>
                </div>
            </div>
            
            {/* Full Saga Timeline */}
            <div className="bg-white p-6 rounded shadow">
                <SagaTimeline events={order.events} currentState={order.state} />
            </div>
        </div>
    );
}
```

### 6. Fraud Review Queue
```typescript
// src/admin/pages/FraudReviewPage.tsx
import { useFraudQueue } from '../hooks/useFraudQueue';
import { FraudReviewCard } from '../components/FraudReviewCard';

export function FraudReviewPage() {
    const { data, isLoading, mutate } = useFraudQueue();
    
    return (
        <div>
            <h1 className="text-2xl font-bold mb-6">Fraud Review Queue</h1>
            
            {isLoading ? <div>Loading...</div> : (
                <div className="space-y-4">
                    {data?.map(fraud => (
                        <FraudReviewCard 
                            key={fraud.orderId} 
                            fraud={fraud} 
                            onAction={mutate}
                        />
                    ))}
                </div>
            )}
        </div>
    );
}
```

### 7. Fraud Review Card Component
```typescript
// src/admin/components/FraudReviewCard.tsx
interface FraudReviewCardProps {
    fraud: FraudCheck;
    onAction: () => void;
}

export function FraudReviewCard({ fraud, onAction }: FraudReviewCardProps) {
    const [action, setAction] = useState<'APPROVE' | 'REJECT' | null>(null);
    const [loading, setLoading] = useState(false);
    
    const handleApprove = async () => {
        setLoading(true);
        await apiClient.post(`/api/admin/fraud/${fraud.orderId}/approve`);
        onAction();
    };
    
    const handleReject = async () => {
        setLoading(true);
        await apiClient.post(`/api/admin/fraud/${fraud.orderId}/reject`);
        onAction();
    };
    
    return (
        <div className="bg-white p-6 rounded shadow border border-yellow-200">
            <div className="flex justify-between items-start">
                <div>
                    <h3 className="font-semibold">Order {fraud.orderId.slice(0,8)}...</h3>
                    <p className="text-sm text-gray-500">Customer: {fraud.customerId}</p>
                    <p className="text-sm text-gray-500">Amount: ${fraud.amount.toFixed(2)}</p>
                </div>
                <span className={`px-2 py-1 rounded text-xs font-medium
                    ${fraud.riskLevel === 'HIGH' ? 'bg-red-100 text-red-800' :
                      fraud.riskLevel === 'MEDIUM' ? 'bg-yellow-100 text-yellow-800' :
                      'bg-green-100 text-green-800'}`}>
                    {fraud.riskLevel}
                </span>
            </div>
            
            {/* Rule-based reasons */}
            <div className="mt-4">
                <h4 className="font-medium text-sm text-gray-700">Rule Reasons:</h4>
                <ul className="mt-2 space-y-1 text-sm text-gray-600">
                    {fraud.ruleReasons.map((r, i) => <li key={i}>• {r}</li>)}
                </ul>
            </div>
            
            {/* LLM Explanation */}
            {fraud.llmExplanation && (
                <div className="mt-4 p-4 bg-blue-50 rounded border border-blue-200">
                    <h4 className="font-medium text-sm text-blue-800">AI Explanation:</h4>
                    <pre className="mt-2 text-xs text-blue-700 whitespace-pre-wrap">
                        {JSON.stringify(fraud.llmExplanation, null, 2)}
                    </pre>
                </div>
            )}
            
            {/* Actions */}
            <div className="mt-4 flex gap-2">
                <button 
                    onClick={handleApprove} 
                    disabled={loading}
                    className="px-4 py-2 bg-green-600 text-white rounded hover:bg-green-700 disabled:opacity-50"
                >
                    Approve
                </button>
                <button 
                    onClick={handleReject} 
                    disabled={loading}
                    className="px-4 py-2 bg-red-600 text-white rounded hover:bg-red-700 disabled:opacity-50"
                >
                    Reject
                </button>
            </div>
        </div>
    );
}
```

### 8. DLT Viewer Page
```typescript
// src/admin/pages/DltViewerPage.tsx
import { useDltMessages } from '../hooks/useDltMessages';

export function DltViewerPage() {
    const [selectedTopic, setSelectedTopic] = useState('all');
    const { data, isLoading, mutate } = useDltMessages(selectedTopic);
    
    const topics = ['all', 'order.commands.DLT', 'inventory.events.DLT', 'payment.events.DLT', 'fraud.events.DLT', 'order.events.DLT'];
    
    return (
        <div>
            <div className="flex justify-between items-center mb-6">
                <h1 className="text-2xl font-bold">Dead Letter Queue</h1>
                <select value={selectedTopic} onChange={e => setSelectedTopic(e.target.value)} className="border p-2 rounded">
                    {topics.map(t => <option key={t} value={t}>{t}</option>)}
                </select>
            </div>
            
            <table className="w-full bg-white rounded shadow text-sm">
                <thead className="bg-gray-50">
                    <tr>
                        <th className="p-3 text-left">Topic</th>
                        <th className="p-3 text-left">Event ID</th>
                        <th className="p-3 text-left">Error</th>
                        <th className="p-3 text-left">Retries</th>
                        <th className="p-3 text-left">Failed At</th>
                        <th className="p-3 text-left">Actions</th>
                    </tr>
                </thead>
                <tbody>
                    {data?.map(msg => (
                        <tr key={msg.id} className="border-t hover:bg-gray-50">
                            <td className="p-3 font-mono">{msg.topic}</td>
                            <td className="p-3 font-mono text-xs">{msg.eventId.slice(0,12)}...</td>
                            <td className="p-3 text-red-600 max-w-xs truncate">{msg.errorMessage}</td>
                            <td className="p-3">{msg.retryCount}</td>
                            <td className="p-3 text-gray-500">{new Date(msg.failedAt).toLocaleString()}</td>
                            <td className="p-3">
                                <button 
                                    onClick={() => replayMessage(msg.id)}
                                    className="text-blue-600 hover:underline text-sm"
                                >
                                    Replay
                                </button>
                            </td>
                        </tr>
                    ))}
                </tbody>
            </table>
        </div>
    );
}
```

### 9. Flash Sale Demo Button
```typescript
// src/admin/components/FlashSaleButton.tsx
export function FlashSaleButton() {
    const [running, setRunning] = useState(false);
    const [results, setResults] = useState(null);
    
    const handleRun = async () => {
        setRunning(true);
        setResults(null);
        
        try {
            // Option 1: Trigger k6 via API (if you build a benchmark endpoint)
            // Option 2: Direct API hammer (for demo)
            const response = await apiClient.post('/api/admin/benchmark/flash-sale', {
                productId: 'flash-product-1',
                concurrentUsers: 100,
                durationSeconds: 30
            });
            setResults(response.data);
        } catch (e) {
            console.error(e);
        } finally {
            setRunning(false);
        }
    };
    
    return (
        <div className="bg-white p-6 rounded shadow border border-purple-200">
            <h3 className="font-semibold mb-4">Flash Sale Demo</h3>
            <p className="text-sm text-gray-600 mb-4">
                Triggers 100 concurrent users buying the same product (10 units).
                Tests the atomic update locking strategy.
            </p>
            
            <button 
                onClick={handleRun}
                disabled={running}
                className="px-6 py-3 bg-purple-600 text-white rounded-lg hover:bg-purple-700 disabled:opacity-50 text-lg font-medium"
            >
                {running ? 'Running...' : '🚀 Run Flash Sale (100 users)'}
            </button>
            
            {results && (
                <div className="mt-6 p-4 bg-gray-50 rounded">
                    <h4 className="font-semibold">Results</h4>
                    <div className="grid grid-cols-2 gap-2 mt-2 text-sm">
                        <div><span className="text-gray-500">Successful Orders:</span> <span className="font-medium">{results.successfulOrders}</span></div>
                        <div><span className="text-gray-500">Failed (OOS):</span> <span className="font-medium">{results.failedOrders}</span></div>
                        <div><span className="text-gray-500">Oversells:</span> <span className="font-medium text-green-600">{results.oversells}</span></div>
                        <div><span className="text-gray-500">Avg Latency:</span> <span className="font-medium">{results.avgLatencyMs}ms</span></div>
                        <div><span className="text-gray-500">p95 Latency:</span> <span className="font-medium">{results.p95LatencyMs}ms</span></div>
                    </div>
                </div>
            )}
        </div>
    );
}
```

## Acceptance Criteria
- [ ] Admin layout with navigation and role check
- [ ] Orders page with pagination, filtering, link to detail
- [ ] Order detail page with full saga timeline
- [ ] Fraud review queue showing rule reasons + LLM explanation
- [ ] Approve/Reject actions work
- [ ] DLT viewer lists messages with error details
- [ ] Replay button republishing to original topic
- [ ] Flash sale demo button triggers load and shows results
- [ ] All components use TanStack Query for data fetching