import assert from 'node:assert/strict';
import test from 'node:test';
import { performLogout } from '../src/lib/logout.ts';

test('performLogout clears local session when server confirms 200', async () => {
  let cleared = 0;
  let calls = 0;
  const res = await performLogout({
    callLogout: async () => {
      calls += 1;
      return { ok: true };
    },
    clearSession: () => {
      cleared += 1;
    },
    formatError: () => 'unexpected',
  });
  assert.deepEqual(res, { ok: true });
  assert.equal(calls, 1);
  assert.equal(cleared, 1);
});

test('performLogout keeps session intact on network error or 5xx', async () => {
  for (const err of [
    Object.assign(new Error('Нет связи с сервером'), { status: 0 }),
    Object.assign(new Error('Ошибка сервера'), { status: 503 }),
  ]) {
    let cleared = 0;
    const res = await performLogout({
      callLogout: async () => {
        throw err;
      },
      clearSession: () => {
        cleared += 1;
      },
      formatError: (e) => (e instanceof Error ? e.message : 'err'),
    });
    assert.equal(res.ok, false);
    assert.equal(res.error, err.message);
    assert.equal(cleared, 0);
  }
});

test('performLogout retry succeeds after lost response when server returns 401 or 200', async () => {
  for (const retryMode of ['401', '200'] as const) {
    let attempt = 0;
    let cleared = 0;
    const callLogout = async () => {
      attempt += 1;
      if (attempt === 1) {
        throw Object.assign(new Error('Нет связи с сервером'), { status: 0 });
      }
      if (retryMode === '401') {
        throw Object.assign(new Error('Требуется вход'), { status: 401 });
      }
      return { ok: true };
    };
    const first = await performLogout({
      callLogout,
      clearSession: () => {
        cleared += 1;
      },
      formatError: (e) => (e instanceof Error ? e.message : 'err'),
    });
    assert.equal(first.ok, false);
    assert.equal(cleared, 0);

    const second = await performLogout({
      callLogout,
      clearSession: () => {
        cleared += 1;
      },
      formatError: (e) => (e instanceof Error ? e.message : 'err'),
    });
    assert.deepEqual(second, { ok: true });
    assert.equal(cleared, 1);
  }
});
