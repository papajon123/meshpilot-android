// Run with node --test. Exercise the shipped handlers without Android or a browser.
'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

function renderer() {
  const events = {};
  const frames = [];
  let focused = false;
  const noop = () => {};
  class Terminal {
    constructor(options) {
      this.options = options;
      this.parser = {registerOscHandler: noop, registerCsiHandler: noop};
      this.textarea = {
        addEventListener: (type, cb) => { events[type] = cb; },
        blur: () => { focused = false; events.blur(); },
      };
    }
    open() {}
    loadAddon() {}
    onBinary() {}
    attachCustomKeyEventHandler() {}
    onData(handler) { this.input = handler; }
    focus() { focused = true; }
  }
  const window = {};
  const script = path.resolve(__dirname, '../../../../../../main/assets/terminal/terminal.js');
  vm.runInNewContext(fs.readFileSync(script, 'utf8'), {
    window, Terminal, FitAddon: {FitAddon: class {}}, ResizeObserver: class { observe() {} },
    document: {getElementById: noop, addEventListener: noop, documentElement: {}},
    TerminalBridge: {ready: noop, input: (text, epoch) => frames.push([epoch, ...Buffer.from(text)])},
  });
  return {api: window.meshTerminal, frames, focused: () => focused,
    type: data => events.input({inputType: 'insertText', data})};
}

test('reusing the page releases the old editor and Ctrl without disabling input', () => {
  const {api, frames, type, focused} = renderer();
  api.enable(true, 1);
  api.control(true, 1);
  api.focus();
  type('c');
  assert.deepEqual(frames, [[1, 0x03]]);
  api.resetHostInput();
  assert.equal(focused(), false);
  api.focus();
  type('c');
  assert.deepEqual(frames, [[1, 0x03], [1, 0x63]]);
});

test('a late modifier or key cannot cross a reconnect', () => {
  const {api, frames, type} = renderer();
  api.enable(true, 1);
  api.control(true, 1);
  api.enable(false, 0);
  type('c');
  api.enable(true, 2);
  api.control(true, 1);
  api.key('x', 1);
  type('c');
  assert.deepEqual(frames, [[2, 0x63]]);
});
