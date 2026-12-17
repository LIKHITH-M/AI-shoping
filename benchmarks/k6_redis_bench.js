import http from 'k6/http';
import { check } from 'k6';
import { Trend } from 'k6/metrics';

const listingTrend = new Trend('ep_products_listing_ms', true);
const detailTrend = new Trend('ep_product_detail_ms', true);
const profileTrend = new Trend('ep_customer_profile_ms', true);
const trendingTrend = new Trend('ep_products_trending_ms', true);

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8081';
const OUT_FILE = __ENV.OUT_FILE || 'benchmarks/results/redis_run.json';
const VUS = parseInt(__ENV.VUS || '10', 10);
const DURATION = __ENV.DURATION || '15s';

export const options = {
    vus: VUS,
    duration: DURATION,
    summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
};

export function setup() {
    const username = `redisbench_${Date.now()}`;
    const password = 'Password123!';
    const email = `${username}@example.com`;

    http.post(`${BASE_URL}/api/auth/register`, JSON.stringify({ username, password, email }), {
        headers: { 'Content-Type': 'application/json' },
    });

    const loginRes = http.post(`${BASE_URL}/api/auth/login`, JSON.stringify({ username, password }), {
        headers: { 'Content-Type': 'application/json' },
    });
    const token = loginRes.status === 200 ? JSON.parse(loginRes.body).token : '';

    let productIds = [1];
    const prodRes = http.get(`${BASE_URL}/api/products`);
    if (prodRes.status === 200) {
        const list = JSON.parse(prodRes.body);
        if (list && list.length > 0) {
            productIds = list.slice(0, 5).map(p => p.id);
        }
    }

    // Seed one behavior event so profile & trending are populated
    http.post(`${BASE_URL}/api/events/behavior`, JSON.stringify({
        eventType: 'PRODUCT_VIEWED',
        productId: productIds[0],
        metadata: { source: 'bench' }
    }), {
        headers: {
            'Content-Type': 'application/json',
            'Authorization': `Bearer ${token}`
        }
    });

    return { token, productIds };
}

export default function (data) {
    const headers = { 'Authorization': `Bearer ${data.token}` };
    const pid = data.productIds[__ITER % data.productIds.length];

    const r1 = http.get(`${BASE_URL}/api/products`);
    check(r1, { 'products 200': (r) => r.status === 200 });
    listingTrend.add(r1.timings.duration);

    const r2 = http.get(`${BASE_URL}/api/product/${pid}`);
    check(r2, { 'detail 200': (r) => r.status === 200 });
    detailTrend.add(r2.timings.duration);

    const r3 = http.get(`${BASE_URL}/api/preferences/me`, { headers });
    check(r3, { 'profile 200': (r) => r.status === 200 });
    profileTrend.add(r3.timings.duration);

    const r4 = http.get(`${BASE_URL}/api/products/trending`, { headers });
    check(r4, { 'trending 200': (r) => r.status === 200 });
    trendingTrend.add(r4.timings.duration);
}

export function handleSummary(data) {
    return {
        [OUT_FILE]: JSON.stringify(data, null, 2),
    };
}
