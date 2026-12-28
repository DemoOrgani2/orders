// Dredd hooks for checking the API against a RUNNING orders service with real data (unlike hooks.js, which
// drops the database before every request and needs the users-orders-mock service).
//
// Nothing is deleted. Writes are limited to: new test coupons (DREDD<timestamp><n>, one use each) and a complimentary
// membership for the test customer in the spec's x-example (granted, then revoked). No card is charged.
// Skipped: POST /orders (needs the user, cart and payment mocks of the upstream test setup),
// POST /memberships/{id}/payment (needs a payment of unknown outcome), and the inventory writes that would change
// real orders, refunds, shipments or stock (POST /orders/{id}/cancel, /payment, /refunded, /refund, /shipment, /delivered,
// PUT /stock/{id}, POST /stock/{id}/adjust; covered by the unit tests and coupons/inventory-browser-check.js).
// GET /refunds, /unconfirmed-payments, /unconfirmed-shipments, /in-transit and /stock are checked.
//
//   COUPONS_ADMIN_TOKEN=... INTERNAL_API_TOKEN=... dredd api-spec/orders.json http://<orders> \
//       --hookfiles=api-spec/hooks-live.js
const hooks = require('hooks');
const http = require('http');
const { URL } = require('url');

const ADMIN = process.env.COUPONS_ADMIN_TOKEN || '';
const INTERNAL = process.env.INTERNAL_API_TOKEN || '';
const runId = 'DREDD' + Date.now().toString(36).toUpperCase();
let couponCount = 0;
let server = null;

function adminPost(path, done) {
    const url = new URL(path, server);
    const req = http.request({ host: url.hostname, port: url.port, path: url.pathname + url.search, method: 'POST',
        headers: { 'X-Admin-Token': ADMIN } }, (res) => { res.resume(); res.on('end', () => done(res.statusCode)); });
    req.on('error', () => done(0));
    req.end();
}

// One of the customer's delivered orders (read with the internal token), or null.
function deliveredOrderOf(customer, done) {
    const url = new URL('/orders/search/customerId?custId=' + encodeURIComponent(customer), server);
    const req = http.request({ host: url.hostname, port: url.port, path: url.pathname + url.search, method: 'GET',
        headers: { 'X-Internal-Token': INTERNAL, 'Accept': 'application/json' } }, (res) => {
        let body = '';
        res.on('data', (d) => { body += d; });
        res.on('end', () => {
            try {
                const orders = JSON.parse(body)._embedded.customerOrders;
                const o = orders.find((x) => x.trackingStatus === 'DELIVERED');
                done(o ? o._links.self.href.split('/').pop() : null);
            } catch (e) {
                done(null);
            }
        });
    });
    req.on('error', () => done(null));
    req.end();
}

const route = (t) => t.request.method + ' ' + t.fullPath.split('?')[0];

hooks.beforeAll((transactions, done) => {
    server = 'http://' + transactions[0].host + ':' + transactions[0].port;
    // The join (PUT) transaction must not charge anyone: make the test customer a current, complimentary member.
    const id = transactions.find((t) => /^\/memberships\/[^/]+$/.test(t.fullPath) && !/plan|report/.test(t.fullPath));
    adminPost(id.fullPath + '/grant?months=1', (status) => {
        hooks.log('setup grant for ' + id.fullPath + ': ' + status);
        done();
    });
});

hooks.beforeEach((t, done) => {
    const r = route(t);
    if (r === 'POST /orders') {
        t.skip = true;
    }
    // Settling a payment needs a membership whose payment outcome is unknown, which cannot be set up from outside
    // (covered by the unit tests).
    if (/\/payment$/.test(r)) {
        t.skip = true;
    }
    if (r === 'GET /orders') {
        t.request.headers['Accept'] = '*/*';
    }
    // Reading orders needs the internal (or admin) token.
    if (/^GET \/orders(\/|$|\?)/.test(r)) {
        t.request.headers['X-Internal-Token'] = INTERNAL;
    }
    if (r.startsWith('GET /coupons') && !r.includes('/validate') || r === 'POST /coupons') {
        t.request.headers['X-Admin-Token'] = ADMIN;
    }
    if (r === 'POST /coupons') {
        t.request.headers['Content-Type'] = 'application/json';
        t.request.body = JSON.stringify({
            code: runId + (++couponCount), type: 'PERCENTAGE', value: 10, minOrderValue: 20, expiresAt: null,
            description: 'Created by the Dredd contract check', maxRedemptions: 1, perCustomerLimit: 1
        });
    }
    if (/^(GET|PUT|DELETE) \/memberships\/(?!plan$|report$)[^/]+$/.test(r)) {
        t.request.headers['X-Internal-Token'] = INTERNAL;
        if (t.request.method === 'PUT') {
            t.request.headers['Content-Type'] = 'application/json';
            t.request.body = '{}';
        }
    }
    // Changing rates or a customer's saved currency would change what real shoppers see: covered by unit tests and the
    // live checks instead.
    if (r === 'PUT /currencies' || /^PUT \/preferences\//.test(r)) {
        t.skip = true;
    }
    if (r === 'GET /loyalty/report') {
        t.request.headers['X-Admin-Token'] = ADMIN;
    } else if (/^GET \/loyalty\//.test(r)) {
        t.request.headers['X-Internal-Token'] = INTERNAL;
    }
    if (/^GET \/wishlist\//.test(r)) {
        t.request.headers['X-Internal-Token'] = INTERNAL;
    }
    if (/^(PUT|DELETE) \/wishlist\//.test(r) || /^POST \/wishlist\/[^/]+\/[^/]+\/(take|restore)$/.test(r)) {
        t.skip = true; // changes a real customer's wishlist: covered by the unit tests and wishlist-browser-check.js
    }
    if (/^POST \/loyalty\/[^/]+\/(adjust|return)/.test(r)) {
        t.skip = true; // changes a real customer's points: covered by the unit tests and loyalty-browser-check.js
    }
    if (/^GET \/preferences\//.test(r)) {
        t.request.headers['X-Internal-Token'] = INTERNAL;
    }
    // Returns: requests and their steps change real orders, stock and refunds (covered by the unit tests and
    // coupons/returns-browser-check.js). The per-order overview is checked on one of the test customer's delivered
    // orders (below).
    if (/^POST \/orders\/[^/]+\/returns$/.test(r) || /^POST \/returns\//.test(r)) {
        t.skip = true;
    }
    if (/^GET \/orders\/[^/]+\/returns$/.test(r)) {
        t.request.headers['X-Internal-Token'] = INTERNAL;
        const customer = new URL(t.fullPath, server).searchParams.get('customerId');
        return deliveredOrderOf(customer, (id) => {
            if (!id) {
                hooks.log('no delivered order of ' + customer + ': skipping ' + r);
                t.skip = true;
            } else {
                t.fullPath = t.fullPath.replace(/\/orders\/[^/]+\/returns/, '/orders/' + id + '/returns');
                t.request.uri = t.fullPath;
            }
            done();
        });
    }
    if (/^POST \/orders\/[^/]+\/(cancel|payment|refunded|refund|shipment|delivered)$/.test(r) || /^(PUT|POST) \/stock\//.test(r)) {
        t.skip = true;
    }
    if (r === 'GET /refunds' || r === 'GET /unconfirmed-payments' || r === 'GET /unconfirmed-shipments' || r === 'GET /in-transit' || r === 'GET /returns' || r === 'GET /stock'
        || r === 'GET /currencies/history') {
        t.request.headers['X-Admin-Token'] = ADMIN;
    }
    if (r === 'GET /memberships' || r === 'GET /memberships/report' || /\/(grant|revoke)$/.test(r)) {
        t.request.headers['X-Admin-Token'] = ADMIN;
    }
    done();
});
