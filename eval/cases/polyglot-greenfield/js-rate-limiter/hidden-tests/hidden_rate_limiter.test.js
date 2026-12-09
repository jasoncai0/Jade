const test = require('node:test');
const assert = require('node:assert/strict');
const { TokenBucket } = require('./rateLimiter.js');

test('burst, depletion, and deterministic refill', () => {
  assert.throws(() => new TokenBucket(0, 2));
  const bucket = new TokenBucket(3, 2); // 2 tokens/sec
  assert.equal(bucket.allow(1000, 2), true);
  assert.equal(bucket.allow(1000, 2), false);
  assert.equal(bucket.allow(1500, 2), true); // +1 token -> 2 available
  assert.equal(bucket.allow(1500, 1), false);
  assert.equal(bucket.allow(5000, 3), true); // capped at capacity 3
});
