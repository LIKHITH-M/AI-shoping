import http from 'k6/http';
import { check } from 'k6';
import { Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8081';
const OUT_FILE = __ENV.OUT_FILE || 'benchmarks/results/api_load.json';
const VUS = parseInt(__ENV.VUS || '10', 10);
const DURATION = __ENV.DURATION || '20s';

const catalogTrend = new Trend('ep_catalog_ms', true);
const detailTrend = new Trend('ep_detail_ms', true);
const searchTrend = new Trend('ep_hybrid_search_ms', true);
const trendingTrend = new Trend('ep_trending_ms', true);
const checkoutTrend = new Trend('ep_checkout_ms', true);

export const options = {
    vus: VUS,
    duration: DURATION,
    summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
};

export function setup() {
    const username = `k6load_${Date.now()}`;
    const password = 'Password123!';
    const email = `${username}@example.com`;

    http.post(`${BASE_URL}/api/auth/register`, JSON.stringify({ username, password, email }), {
        headers: { 'Content-Type': 'application/json' },
    });

    const loginRes = http.post(`${BASE_URL}/api/auth/login`, JSON.stringify({ username, password }), {
        headers: { 'Content-Type': 'application/json' },
    });
    const token = loginRes.status === 200 ? JSON.parse(loginRes.body).token : '';

    // Pick a product with plenty of stock or highest stock
    let productId = 1;
    let allIds = [1];
    const productsRes = http.get(`${BASE_URL}/api/products`);
    if (productsRes.status === 200) {
        const products = JSON.parse(productsRes.body);
        if (products && products.length > 0) {
            products.sort((a, b) => (b.stockQuantity || 0) - (a.stockQuantity || 0));
            productId = products[0].id;
            allIds = products.slice(0, 5).map(p => p.id);
        }
    }

    return { token, email, productId, allIds };
}

export default function (data) {
    const headers = {
        'Content-Type': 'application/json',
        'Authorization': `Bearer ${data.token}`,
    };
    const pid = data.allIds[__ITER % data.allIds.length];

    // 1. Product listing (cached)
    const r1 = http.get(`${BASE_URL}/api/products`);
    check(r1, { 'listing 200': (r) => r.status === 200 });
    catalogTrend.add(r1.timings.duration);

    // 2. Product detail (cached + MongoDB)
    const r2 = http.get(`${BASE_URL}/api/product/${pid}`);
    check(r2, { 'detail 200': (r) => r.status === 200 });
    detailTrend.add(r2.timings.duration);

    // 3. Hybrid search (PostgreSQL FTS + pgvector)
    const r3 = http.get(`${BASE_URL}/api/products/hybrid-search?query=laptop&maxPrice=150000`, { headers });
    check(r3, { 'search 200': (r) => r.status === 200 });
    searchTrend.add(r3.timings.duration);

    // 4. Trending products
    const r4 = http.get(`${BASE_URL}/api/products/trending`, { headers });
    check(r4, { 'trending 200': (r) => r.status === 200 });
    trendingTrend.add(r4.timings.duration);

    // 5. Checkout (1 in 5 iterations to reflect realistic read:write ratio without exhausting small stock)
    if (__ITER % 5 === 0) {
        const rand = Math.random().toString(36).substring(2, 9);
        const payload = JSON.stringify({
            paymentId: `PAY_MANUAL_LOAD_${Date.now()}_${__VU}_${__ITER}_${rand}`,
            orderId: `LOAD-ORD-${Date.now()}-${__VU}-${__ITER}-${rand}`,
            email: data.email,
            items: [{ productId: data.productId, quantity: 1 }],
        });
        const r5 = http.post(`${BASE_URL}/api/orders/checkout`, payload, { headers });
        check(r5, { 'checkout 201': (r) => r.status === 200 || r.status === 201 });
        checkoutTrend.add(r5.timings.duration);
    }
}

export function handleSummary(data) {
    return {
        [OUT_FILE]: JSON.stringify(data, null, 2),
    };
}
