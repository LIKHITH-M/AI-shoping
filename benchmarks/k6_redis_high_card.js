import http from 'k6/http';
import { check } from 'k6';
import { SharedArray } from 'k6/data';
import { Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8081';
const OUT_FILE = __ENV.OUT_FILE || 'benchmarks/results/bench_a_hc/run.json';
const WORKLOAD_FILE = __ENV.WORKLOAD_FILE || 'results/bench_a_hc/hc_workload.json';
const VUS = parseInt(__ENV.VUS || '10', 10);
const DURATION = __ENV.DURATION || '15s';
const DIST_MODE = __ENV.DIST_MODE || 'mixed'; // 'mixed' (80/20 + writes) or 'uniform' (pure random)

const detailTrend = new Trend('ep_product_detail_ms', true);
const profileTrend = new Trend('ep_customer_profile_ms', true);
const listingTrend = new Trend('ep_products_listing_ms', true);
const trendingTrend = new Trend('ep_products_trending_ms', true);
const writeTrend = new Trend('ep_behavior_write_ms', true);

const workload = new SharedArray('hc_workload', function () {
    return [JSON.parse(open(WORKLOAD_FILE))];
});

export const options = {
    vus: VUS,
    duration: DURATION,
    summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
};

function pickSkewedIndex(total, hotRatio, hotTrafficProb) {
    if (DIST_MODE === 'uniform') {
        return Math.floor(Math.random() * total);
    }
    const hotCount = Math.max(1, Math.floor(total * hotRatio));
    if (Math.random() < hotTrafficProb) {
        return Math.floor(Math.random() * hotCount);
    }
    return hotCount + Math.floor(Math.random() * Math.max(1, total - hotCount));
}

export default function () {
    const data = workload[0];
    const pIdx = pickSkewedIndex(data.productIds.length, 0.15, 0.75);
    const uIdx = pickSkewedIndex(data.tokens.length, 0.15, 0.75);

    const pid = data.productIds[pIdx];
    const token = data.tokens[uIdx];
    const authHeaders = { 'Authorization': `Bearer ${token}` };

    // 1. High-cardinality product detail read (exercises product_detail + product caches)
    const rDetail = http.get(`${BASE_URL}/api/product/${pid}`);
    check(rDetail, { 'detail 200': (r) => r.status === 200 });
    detailTrend.add(rDetail.timings.duration);

    // 2. High-cardinality per-user preference read (exercises user_auth + customer_profile caches)
    const rProf = http.get(`${BASE_URL}/api/preferences/me`, { headers: authHeaders });
    check(rProf, { 'profile 200': (r) => r.status === 200 });
    profileTrend.add(rProf.timings.duration);

    // 3. Shared catalog & trending reads (1 in 5 iterations -> realistic browse mix)
    if (__ITER % 5 === 0) {
        const rList = http.get(`${BASE_URL}/api/products`);
        check(rList, { 'products 200': (r) => r.status === 200 });
        listingTrend.add(rList.timings.duration);

        const rTrend = http.get(`${BASE_URL}/api/products/trending`, { headers: authHeaders });
        check(rTrend, { 'trending 200': (r) => r.status === 200 });
        trendingTrend.add(rTrend.timings.duration);
    }

    // 4. Realistic cache-invalidating behavior write (~1 in 6 iterations in mixed mode)
    if (DIST_MODE === 'mixed' && __ITER % 6 === 0) {
        const rEvt = http.post(`${BASE_URL}/api/events/behavior`, JSON.stringify({
            eventType: 'PRODUCT_VIEWED',
            productId: pid,
            metadata: { source: 'hc_bench' }
        }), {
            headers: {
                'Content-Type': 'application/json',
                'Authorization': `Bearer ${token}`,
            }
        });
        check(rEvt, { 'behavior 202': (r) => r.status === 202 });
        writeTrend.add(rEvt.timings.duration);
    }
}

export function handleSummary(data) {
    return {
        [OUT_FILE]: JSON.stringify(data, null, 2),
    };
}
