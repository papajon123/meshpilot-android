'use strict';
// Pass the extracted, integrity-checked MeshCentral 1.3.3 package directory.
// The actual web client scripts run with an in-memory relay and a fake fixture.
const assert = require('node:assert/strict');
const reference = require('./live-acceptance/reference.cjs');

async function trial(mode, marker, scenario) {
  const messages = [];
  let armed = false;
  let relay;
  class FakeSocket {
    static OPEN = 1;
    readyState = 1;
    constructor(url) {
      assert.ok(url.startsWith('wss://127.0.0.1:19856/meshrelay.ashx?browser=1&p=2&nodeid=test'));
      relay = this;
      queueMicrotask(() => {
        this.onopen();
        this.onmessage({ data: 'c' });
        for (const msg of [[0,7,0,8,4,0,3,0], [0,3,0,10,0,0,0,0,1,2]]) {
          this.onmessage({ data: Uint8Array.from(msg).buffer });
        }
      });
    }
    send(data) {
      if (!(data instanceof ArrayBuffer)) return;
      if (scenario === 'drop' && armed) throw Error();
      messages.push(new Uint8Array(data));
    }
    close() { this.readyState = 3; }
  }
  const session = () => ({
    ready: Promise.resolve(), ws: { send(msg) { assert.equal(JSON.parse(msg).nodeid, 'test'); } },
    query: async () => ({ cookie: 'test', rcookie: 'test' }), close() {}
  });
  const endpoint = 'http://127.0.0.1:19857/';
  const name = 'reference-' + mode;
  let before;
  global.fetch = async url => {
    if (!armed) {
      assert.equal(url, endpoint + 'ready-' + name);
      before = messages.length;
      armed = scenario !== 'dirty';
      return { ok: true, json: async () => ({ ready: armed }) };
    }
    assert.equal(url, endpoint + name);
    if (scenario === 'disconnect') relay.onclose();
    return { ok: true, json: async () => ({ matched: scenario !== 'timeout' }) };
  };
  const result = reference(process.argv[2], FakeSocket, session, 'test', mode, () => {});
  if (['dirty', 'drop', 'disconnect'].includes(scenario)) await assert.rejects(result);
  else assert.equal(await result, scenario === 'match');
  assert.ok(Number.isInteger(before));
  if (scenario === 'dirty' || scenario === 'drop') {
    assert.equal(messages.length, before);
    return;
  }
  const keys = mode === 'keys';
  const expected = keys ? marker.toUpperCase() : marker;
  assert.equal(messages.length - before, expected.length * 2);
  messages.slice(before).forEach((packet, i) => {
    assert.equal(packet[1], keys ? 1 : 85);
    assert.equal(packet[4], i % 2);
    assert.equal(keys ? packet[5] : packet[5] * 256 + packet[6], expected.charCodeAt(i >> 1));
  });
}

(async () => {
  for (const [mode, marker] of Object.entries({desktop: 'webclient247', keys: 'keyboard247', unicode: 'àя'})) {
    for (const scenario of ['match', 'timeout', 'dirty', 'drop', 'disconnect']) {
      await trial(mode, marker, scenario);
    }
  }
  console.log('Passed 15 simulated web client trials');
  process.exit(0);
})().catch(error => { console.error(error); process.exit(1); });
