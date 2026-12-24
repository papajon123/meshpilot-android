'use strict';
// Run the verified npm distribution's unmodified desktop and WebSocket modules.
// Only the DOM surface is stubbed. A tile is required, but no image is decoded.
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

async function reference(pkg, WebSocket, session, node, mode, stage) {
  const marker = { desktop: 'webclient247', keys: 'keyboard247', unicode: 'àя' }[mode];
  if (!marker || !node) throw Error();
  stage('control');
  const control = session();
  let relay;
  try {
    await control.ready;
    stage('cookies');
    const { cookie, rcookie } = await control.query('authcookie');
    if (!cookie || !rcookie) throw Error();

    stage('modules');
    let received, closed;
    const tile = new Promise((resolve, reject) => { received = resolve; closed = reject; });
    const location = new URL('https://127.0.0.1:19856/');
    const canvas = {
      style: {},
      getContext: () => ({ canvas, setTransform() {}, fillRect() {}, clearRect() {} })
    };
    let queued = 0;
    class RelaySocket extends WebSocket {
      constructor(url) {
        if (!url.startsWith('wss://127.0.0.1:19856/meshrelay.ashx?')) throw Error();
        super(url, { rejectUnauthorized: false });
      }
      send(data) {
        super.send(data);
        if (data instanceof ArrayBuffer) queued++;
      }
    }
    const context = vm.createContext({
      window: { location }, document: {}, navigator: { platform: 'Linux', userAgent: '' },
      urlargs: {}, WebSocket: RelaySocket, Uint8Array, ArrayBuffer, btoa, atob,
      setTimeout, clearTimeout, setInterval, clearInterval,
      Image: class { set src(value) { if (value.startsWith('data:image/jpeg;base64,')) received(); } }
    });
    for (const name of ['common-0.0.1', 'agent-desktop-0.0.2', 'agent-redir-ws-0.1.1']) {
      const file = path.join(pkg, 'public', 'scripts', name + '.js');
      vm.runInContext(fs.readFileSync(file, 'utf8'), context);
    }
    const desktop = context.CreateAgentRemoteDesktop(canvas);
    const meshserver = { send: msg => control.ws.send(JSON.stringify(msg)) };
    relay = context.CreateAgentRedirect(meshserver, desktop, null, cookie, rcookie, '/');
    relay.options = {};
    relay.onStateChanged = (_, state) => {
      if (state === 3) stage('tile');
      if (state === 0) closed(Error());
    };
    stage('relay');
    relay.Start(node);
    await tile;
    if (relay.State !== 3 || !desktop.tilesReceived) throw Error();
    stage('target');
    const target = await fetch('http://127.0.0.1:19857/ready-reference-' + mode,
      { redirect: 'error', signal: AbortSignal.timeout(8000) });
    if (!target.ok || (await target.json()).ready !== true || relay.State !== 3) throw Error();
    stage('send');
    const before = queued;
    if (mode === 'keys') {
      for (const char of marker.toUpperCase()) {
        desktop.SendKeyMsgKC(desktop.KeyAction.DOWN, char.charCodeAt(0));
        desktop.SendKeyMsgKC(desktop.KeyAction.UP, char.charCodeAt(0));
      }
    } else {
      desktop.SendStringUnicode(marker);
    }
    if (queued - before !== marker.length * 2) throw Error();
    stage('delivery');
    const response = await fetch('http://127.0.0.1:19857/reference-' + mode,
      { redirect: 'error', signal: AbortSignal.timeout(12000) });
    const { matched } = await response.json();
    if (!response.ok || typeof matched !== 'boolean' || relay.State !== 3) throw Error();
    return matched;
  } finally {
    relay?.Stop();
    control.close();
  }
}

module.exports = reference;
