import assert from 'node:assert/strict';
import test from 'node:test';
import { createRequire } from 'node:module';
import { subjectFromAuthorization } from '../prompt-enhancement/routes.mjs';

const require = createRequire(import.meta.url);
const { AUTH_TOKEN, authMiddleware, stripTokenQuery } = require('../gateway.js');
const { redactUrl } = require('../crash-forensics.js');

test('stripTokenQuery removes token query parameter while keeping other parameters', () => {
  assert.equal(stripTokenQuery('/api/agent/1/events?token=pi_abc'), '/api/agent/1/events');
  assert.equal(
    stripTokenQuery('/api/agent/1/events?foo=1&token=pi_abc&bar=2'),
    '/api/agent/1/events?foo=1&bar=2'
  );
  assert.equal(stripTokenQuery('/api/sessions?cwd=D%3A%2Frepo'), '/api/sessions?cwd=D%3A%2Frepo');
});

test('redactUrl masks query tokens and newlines', () => {
  assert.equal(
    redactUrl('/api/agent/1/events?token=pi_1234567890abcdef&x=1\r\ninjected'),
    '/api/agent/1/events?token=***&x=1 injected'
  );
});

test('subjectFromAuthorization ignores Bearer whitespace padding', () => {
  assert.equal(
    subjectFromAuthorization('Bearer   token-abc  '),
    subjectFromAuthorization('Bearer token-abc')
  );
});

test('authMiddleware strips query token on GET /events and rejects query token on non-GET or other paths', () => {
  const mkRes = () => {
    const out = { statusCode: 200, headers: {}, body: null };
    out.status = (c) => { out.statusCode = c; return out; };
    out.set = (k, v) => { out.headers[k] = v; return out; };
    out.json = (b) => { out.body = b; return out; };
    return out;
  };

  // 1) GET /events?token=... passes and strips token from req.url
  const req1 = {
    method: 'GET',
    path: '/api/agent/s1/events',
    url: `/api/agent/s1/events?token=${AUTH_TOKEN}&tail=1`,
    originalUrl: `/api/agent/s1/events?token=${AUTH_TOKEN}&tail=1`,
    headers: {},
    query: { token: AUTH_TOKEN, tail: '1' },
  };
  let next1 = false;
  authMiddleware(req1, mkRes(), () => { next1 = true; });
  assert.equal(next1, true);
  assert.equal(req1.url, '/api/agent/s1/events?tail=1');
  assert.equal(req1.originalUrl, '/api/agent/s1/events?tail=1');

  // 2) POST /events?token=... is rejected
  const req2 = {
    method: 'POST',
    path: '/api/agent/s1/events',
    url: `/api/agent/s1/events?token=${AUTH_TOKEN}`,
    headers: {},
    query: { token: AUTH_TOKEN },
  };
  const res2 = mkRes();
  let next2 = false;
  authMiddleware(req2, res2, () => { next2 = true; });
  assert.equal(next2, false);
  assert.equal(res2.statusCode, 401);

  // 3) Case-insensitive Bearer header passes
  const req3 = {
    method: 'GET',
    path: '/api/ping',
    url: '/api/ping',
    headers: { authorization: `bearer  ${AUTH_TOKEN} ` },
    query: {},
  };
  let next3 = false;
  authMiddleware(req3, mkRes(), () => { next3 = true; });
  assert.equal(next3, true);
});
