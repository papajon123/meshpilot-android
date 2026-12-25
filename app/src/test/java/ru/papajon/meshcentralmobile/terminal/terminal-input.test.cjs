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
  let editor;
  let handleKey;
  const noop = () => {};
  class Terminal {
    constructor(options) {
      this.options = options;
      this.modes = {applicationCursorKeysMode: false};
      this.parser = {registerOscHandler: noop, registerCsiHandler: noop};
      this.textarea = editor = {
        value: '',
        dispatchEvent: event => events[event.type](event),
        addEventListener: (type, cb) => { events[type] = cb; },
        blur: () => { focused = false; events.blur(); },
      };
    }
    open() {}
    loadAddon() {}
    onBinary() {}
    attachCustomKeyEventHandler(handler) { handleKey = handler; }
    onData(handler) { this.input = handler; }
    focus() { focused = true; }
  }
  const window = {};
  const script = path.resolve(__dirname, '../../../../../../main/assets/terminal/terminal.js');
  vm.runInNewContext(fs.readFileSync(script, 'utf8'), {
    window, Terminal, KeyboardEvent: Event, setTimeout, FitAddon: {FitAddon: class {}}, ResizeObserver: class { observe() {} },
    document: {getElementById: noop, addEventListener: noop, documentElement: {}},
    TerminalBridge: {ready: noop, input: (text, epoch) => frames.push([epoch, ...Buffer.from(text)])},
  });
  return {api: window.meshTerminal, editor, events, frames, handleKey, focused: () => focused,
    type: data => { editor.value += data; events.input({inputType: 'insertText', data}); }};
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

for (const state of ['unfinished', 'finishing']) {
  test(`reconnect discards ${state} composition before the first new input`, () => {
    const {api, editor, events, frames, type} = renderer();
    api.enable(true, 1);
    api.focus();
    events.compositionstart();
    type('中');
    // Blur need not emit compositionend. It can also arrive just before disconnect,
    // leaving xterm's finalization task pending when the new session starts.
    if (state === 'finishing') events.compositionend({data: '中'});
    api.enable(false, 0);
    assert.equal(editor.value, '');
    api.enable(true, 2);
    api.focus();
    type('c');
    type('d');
    assert.deepEqual(frames, [[2, 0x63], [2, 0x64]]);
  });
}

test('a replaced composing range commits once, even if the IME immediately marks old text again', () => {
  const {api, editor, events, frames, type} = renderer();
  api.enable(true, 1);
  type('c');
  type('d');
  events.compositionstart();
  for (const data of ['中', '中文']) {
    editor.value = data; // Android can replace the entire previously sent "cd".
    events.input({inputType: 'insertCompositionText', isComposing: true, data});
  }
  assert.deepEqual(frames, [[1, 0x63], [1, 0x64]]);
  events.compositionend({data: '中文'});
  // setComposingRegion may surround old text without an edit. No new bytes.
  events.compositionstart();
  events.compositionupdate({data: 'cd'});
  events.compositionend({data: 'cd'});
  type('d');
  assert.deepEqual(frames, [[1, 0x63], [1, 0x64], [1, ...Buffer.from('中文')], [1, 0x64]]);
});

test('host reset without compositionend releases both composition and Ctrl', () => {
  const {api, editor, events, frames, type} = renderer();
  api.enable(true, 1);
  api.focus();
  type('c');
  events.compositionstart();
  api.control(true, 1);
  api.resetHostInput();
  api.focus();
  type('c');
  assert.equal(editor.value, 'c');
  assert.deepEqual(frames, [[1, 0x63], [1, 0x63]]);
});

test('cancelled and stale edits never escape, consecutive identical commits both arrive', () => {
  const {api, events, frames} = renderer();
  const edit = data => {
    events.compositionstart();
    events.input({inputType: 'insertCompositionText', isComposing: true, data});
  };
  api.enable(true, 1);
  edit('中');
  events.compositionend({data: ''});
  edit('中');
  api.enable(false, 0);
  api.enable(true, 2);
  events.compositionend({data: '中'});
  for (const data of ['文', '文']) {
    edit(data);
    events.compositionend({data});
  }
  assert.deepEqual(frames, [[2, ...Buffer.from('文')], [2, ...Buffer.from('文')]]);
});

test('a hardware key finalizes the pending edit once, modifiers and Process do not', () => {
  const {api, events, frames, handleKey} = renderer();
  api.enable(true, 1);
  events.compositionstart();
  events.input({inputType: 'insertCompositionText', isComposing: true, data: '中'});
  for (const keyCode of [229, 16, 17, 18]) handleKey({type: 'keydown', keyCode});
  assert.deepEqual(frames, []);
  assert.equal(handleKey({type: 'keydown', keyCode: 13}), true);
  assert.deepEqual(frames, [[1, ...Buffer.from('中')]]);
  events.compositionend({data: '中'});
  assert.deepEqual(frames, [[1, ...Buffer.from('中')]]);
});

test('a late composition started with input disabled cannot block the next editor', () => {
  const {api, events, frames, type} = renderer();
  api.enable(true, 1);
  api.enable(false, 0);
  events.compositionstart();
  events.input({inputType: 'insertCompositionText', isComposing: true, data: '中'});
  api.enable(true, 2);
  type('c');
  events.compositionend({data: '中'});
  assert.deepEqual(frames, [[2, 0x63]]);
});

for (const finalText of ['你', 'n', '']) {
  test(`IME continues after ArrowLeft without another start: ${finalText || 'cancel'}`, () => {
    const {api, events, frames, handleKey, type} = renderer();
    const update = data => events.input({inputType: 'insertCompositionText', isComposing: true, data});
    api.enable(true, 1);
    events.compositionstart();
    update('n');
    assert.equal(handleKey({type: 'keydown', keyCode: 37, isComposing: true}), true);
    assert.deepEqual(frames, [[1, 0x6e]]);
    events.keyup();
    update(finalText);
    assert.deepEqual(frames, [[1, 0x6e]]);
    events.compositionend({data: finalText});
    type('z');
    const changed = finalText === '你' ? [[1, ...Buffer.from('你')]] : [];
    assert.deepEqual(frames, [[1, 0x6e], ...changed, [1, 0x7a]]);
  });
}

for (const boundary of ['reset', 'reconnect']) {
  test(`a delayed end after ${boundary} cannot commit or consume the next draft`, () => {
    const {api, events, frames} = renderer();
    const draft = data => {
      events.compositionstart();
      events.input({inputType: 'insertCompositionText', isComposing: true, data});
    };
    api.enable(true, 1);
    draft('旧');
    if (boundary === 'reset') api.resetHostInput();
    else {
      api.enable(false, 0);
      api.enable(true, 2);
    }
    api.focus();
    draft('新');
    events.compositionend({data: '旧'});
    assert.deepEqual(frames, []);
    events.compositionend({data: '新'});
    assert.deepEqual(frames, [[boundary === 'reset' ? 1 : 2, ...Buffer.from('新')]]);
  });
}

test('Enter can terminate composition without an end before plain IME input', () => {
  const {api, events, frames, handleKey, type} = renderer();
  api.enable(true, 1);
  events.compositionstart();
  events.input({inputType: 'insertCompositionText', isComposing: true, data: '中'});
  handleKey({type: 'keydown', keyCode: 13, isComposing: true});
  events.keyup();
  type('中文');
  assert.deepEqual(frames, [[1, ...Buffer.from('中')], [1, ...Buffer.from('中文')]]);
});

function composingUpdate(events, data) {
  events.compositionupdate({data});
  // Blink delivers a separate input for each line and a null payload for each break.
  for (const part of data.split(/(\n)/).filter(Boolean)) {
    events.input({inputType: 'insertCompositionText', isComposing: true, data: part === '\n' ? null : part});
  }
}

for (const text of ['a\nb', '你\n好', 'a\n\nb', '\nb', 'b\n', '\n']) {
  test(`one IME update split across inputs commits ${JSON.stringify(text)} once before Enter`, () => {
    const {api, events, frames, type, handleKey} = renderer();
    api.enable(true, 1);
    events.compositionstart();
    composingUpdate(events, 'n');
    composingUpdate(events, text);
    assert.deepEqual(frames, []);
    events.compositionend({data: text});
    type('z');
    const expected = [[1, ...Buffer.from(text)], [1, 0x7a]];
    assert.deepEqual(frames, expected);
    assert.equal(handleKey({type: 'keydown', keyCode: 13}), true);
    api.key('\r', 1); // Stand in for xterm's Enter handler.
    events.keyup();
    type('q');
    assert.deepEqual(frames, [...expected, [1, 0x0d], [1, 0x71]]);
  });
}

test('split edits stay on their own relay even when the previous end matches the last fragment', () => {
  const {api, events, frames, type} = renderer();
  api.enable(true, 1);
  events.compositionstart();
  composingUpdate(events, 'old\n');
  events.compositionend({data: 'old\n'});
  events.compositionstart();
  composingUpdate(events, 'b');
  api.enable(false, 0);
  api.enable(true, 2);
  events.compositionstart();
  composingUpdate(events, 'a\nb');
  events.compositionend({data: 'b'});
  assert.deepEqual(frames, [[1, ...Buffer.from('old\n')]]);
  events.compositionend({data: 'a\nb'});
  type('z');
  assert.deepEqual(frames, [[1, ...Buffer.from('old\n')], [2, 0x61, 0x0a, 0x62], [2, 0x7a]]);
});
