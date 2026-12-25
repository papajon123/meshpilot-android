'use strict';
(() => {
  const terminal = new Terminal({cols:80, rows:24, scrollback:3000, fontSize:16,
    fontFamily:'monospace', convertEol:false, cursorBlink:true, screenReaderMode:true,
    allowProposedApi:false, disableStdin:true, allowTransparency:false,
    linkHandler:{activate:() => {}, hover:() => {}, leave:() => {}},
    windowOptions:{}, logLevel:'off'});
  const fit = new FitAddon.FitAddon();
  terminal.loadAddon(fit);
  terminal.open(document.getElementById('terminal'));
  let enabled = false;
  let inputEpoch = 0;
  let retainedHistory = false;
  let control = false;
  // A form dialog's IME belongs to the dialog, not the remote shell. Resizing the PTY while
  // editing a favorite lets the shell move its prompt between the insert and the next paint.
  let inputDialog = false;
  // Consume OSC clipboard commands. No clipboard addon or network-capable link addon is loaded.
  terminal.parser.registerOscHandler(52, () => true);
  terminal.parser.registerOscHandler(8, () => true);
  // A new shell can run `clear` (ED 2 + ED 3) in its startup scripts. Its screen is
  // disposable, but previous local sessions are not. Keep ED 0/1/2 semantics intact.
  terminal.parser.registerCsiHandler({final:'J'}, params => retainedHistory && params[0] === 3);
  terminal.onData(data => {
    if (!enabled) return;
    if (control && data.length === 1) {
      const code = data.toUpperCase().charCodeAt(0);
      if (code >= 64 && code <= 95) data = String.fromCharCode(code - 64);
      else if (data === '?') data = '\x7f';
    }
    TerminalBridge.input(data, inputEpoch);
  });
  terminal.onBinary(data => { if (enabled) TerminalBridge.input(data, inputEpoch); });
  // xterm 5.5.0 Terminal._inputEvent deliberately skips direct insertText in screenReaderMode.
  // Android commitText (including CJK/emoji) can emit only beforeinput/input, with no key or
  // composition events. Preserve accessible output and forward precisely that missing path.
  // Hardware keys stay owned by xterm. Never replay their accompanying input.
  let keyDown = false;
  let keyPress = false;
  let composition = null;
  const input = terminal.textarea;
  let imeValue = null;
  // xterm 5.5 previews the composition, but its deferred commit reads a suffix starting
  // at the old textarea length. WebView can replace that entire range or mark another
  // range before the timer runs. Finish xterm synchronously with stdin muted so only
  // the actual IME commit below can reach the shell. The neutral key carries no text.
  const neutralKey = new KeyboardEvent('keydown', {key: 'Unidentified'});
  const finishPreview = () => {
    const wasDown = keyDown;
    const disabled = terminal.options.disableStdin;
    terminal.options.disableStdin = true;
    try {
      input.dispatchEvent(neutralKey);
    } finally {
      terminal.options.disableStdin = disabled;
      keyDown = wasDown;
    }
  };
  const sendEdit = () => {
    if (enabled && composition.epoch === inputEpoch && composition.data && composition.data !== composition.sent) {
      terminal.input(composition.data, true);
    }
  };
  const discardComposition = () => {
    if (composition) finishPreview();
    composition = null;
  };
  // Android commitText can wrap insertText in synthetic key 229. xterm's fallback for that
  // key samples textarea.value in a zero-delay task, which can run BEFORE the native insert.
  // Own only this non-composition fallback, using the actual input event instead of a timer.
  // Suppressing xterm's task also prevents duplicate data when it would run AFTER the insert.
  terminal.attachCustomKeyEventHandler(event => {
    if (event.type !== 'keydown' || event === neutralKey) return true;
    if (event.keyCode === 229) {
      if (!composition || composition.sent !== null) imeValue = input.value;
      return false;
    }
    if (composition && ![16, 17, 18].includes(event.keyCode)) {
      // Preserve xterm's ordering before a hardware key. Chromium may continue
      // the same composition afterwards, without another compositionstart.
      finishPreview();
      sendEdit();
      composition.sent = composition.data || '';
    }
    return true;
  });
  input.addEventListener('keydown', event => { keyDown = event.keyCode !== 229; }, true);
  input.addEventListener('keypress', () => { keyPress = true; }, true);
  input.addEventListener('keyup', () => { keyDown = false; keyPress = false; imeValue = null; }, true);
  input.addEventListener('compositionstart', () => {
    composition = {epoch: enabled ? inputEpoch : null, update: null, data: null, sent: null};
    imeValue = null;
  });
  input.addEventListener('compositionupdate', event => {
    // Chromium can split one update into many inputs, including null for a line
    // break. Keep the whole update, but only count it as edited once input fires.
    if (composition) composition.update = event.data;
  });
  input.addEventListener('compositionend', event => {
    // xterm queued a read even for an end from a discarded editor. Cancel that
    // read, but never let a mismatched end send or consume the current edit.
    finishPreview();
    if (!composition) return;
    if (event.data && composition.data !== null && event.data !== composition.data) return;
    if (event.data) sendEdit();
    composition = null;
  });
  input.addEventListener('blur', () => {
    discardComposition();
    keyDown = keyPress = false;
    imeValue = null;
  });
  input.addEventListener('input', event => {
    if (composition) {
      // Android can set a composing region over already-sent text without editing it.
      // Only a composing input event distinguishes an edit from that selection.
      if (enabled && (event.isComposing || event.inputType === 'insertCompositionText')) {
        composition.data = composition.update ?? event.data;
        return;
      }
      // Enter or Backspace may silently end the IME session. After flushing
      // the preview, leave ordinary input available even without an end event.
      if (composition.sent === null) return;
    }
    if (enabled && terminal.options.screenReaderMode && !event.isComposing && !keyDown && !keyPress) {
      if (event.inputType === 'insertText' && event.data) {
        terminal.input(event.data, true);
      } else if (imeValue !== null) {
        // Preserve xterm's key-229 fallback for native deletion/replacement, without guessing
        // a key from inputType. Ordinary Backspace/Delete remain with xterm.
        const value = input.value;
        if (value.length > imeValue.length) terminal.input(value.replace(imeValue, ''), true);
        else if (value.length < imeValue.length) terminal.input('\x7f', true);
        else if (value !== imeValue) terminal.input(value, true);
      }
      if (imeValue !== null) imeValue = input.value;
    }
  });
  const resize = () => {
    if (inputDialog) return;
    if (!document.documentElement.clientWidth || !document.documentElement.clientHeight) return;
    // Showing an error/reconnect button changes the grid height. xterm adjusts ydisp along
    // with ybase on resize, which moves a reader away from the line they were inspecting.
    const before = terminal.buffer.active;
    const viewport = {atBottom: before.viewportY >= before.baseY, y: before.viewportY};
    fit.fit();
    // Bound cell allocation even on pathological display sizes.
    if (terminal.cols > 500 || terminal.rows > 300) terminal.resize(Math.min(terminal.cols,500),Math.min(terminal.rows,300));
    if (!viewport.atBottom) terminal.scrollToLine(Math.min(viewport.y, terminal.buffer.active.baseY));
    TerminalBridge.resize(terminal.cols,terminal.rows,document.documentElement.clientWidth,document.documentElement.clientHeight);
  };
  new ResizeObserver(resize).observe(document.getElementById('terminal'));
  document.addEventListener('click', event => { if (event.target.closest('a')) event.preventDefault(); });
  const configure = config => {
    terminal.options.theme = {background:config.background, foreground:config.foreground, cursor:config.foreground};
    terminal.options.fontSize = config.fontSize;
    document.body.style.background = config.background;
    Terminal.strings.promptLabel = config.inputLabel;
    Terminal.strings.tooMuchOutput = config.tooMuchLabel;
    if (terminal.textarea) terminal.textarea.setAttribute('aria-label', config.inputLabel);
    resize();
  };
  // A retained textarea may still be the active DOM element after Android dropped its editor.
  // Blur before the new host requests focus so Chromium creates a fresh input connection.
  const resetHostInput = () => {
    control = false;
    // A detached editor may never receive blur or compositionend. Discard its draft
    // even if blur synchronously commits it while the same relay is still enabled.
    discardComposition();
    input.blur();
    input.value = '';
    imeValue = null;
    keyDown = false;
    keyPress = false;
  };
  window.meshTerminal = {
    resetHostInput,
    write: encoded => {
      const raw = atob(encoded);
      const bytes = Uint8Array.from(raw, c => c.charCodeAt(0));
      terminal.write(bytes, () => TerminalBridge.consumed());
    },
    // A manual reconnect keeps this xterm instance and its scrollback. Capture the viewport
    // before the ordered reset chunk and restore the same buffer line after it.
    beginSession: encoded => {
      retainedHistory = true;
      const buffer = terminal.buffer.active;
      const saved = {atBottom: buffer.viewportY >= buffer.baseY, y: buffer.viewportY};
      const raw = atob(encoded);
      const bytes = Uint8Array.from(raw, c => c.charCodeAt(0));
      terminal.clearSelection();
      terminal.write(bytes);
      // Archive the old screen tail AND boundary before allowing fresh remote output.
      // Shell startup commonly sends ED(2); that must only erase its own new screen.
      terminal.write('\r\n'.repeat(terminal.rows), () => {
        const current = terminal.buffer.active;
        if (saved.atBottom) terminal.scrollToBottom();
        else terminal.scrollToLine(Math.min(Math.max(0, saved.y), current.baseY));
        window.meshTerminal.sessionSerial += 1;
        TerminalBridge.consumed();
      });
    },
    enable: (value, epoch) => {
      enabled = value; inputEpoch = epoch; terminal.options.disableStdin = !value;
      // A late IME callback can start a composing region while the relay is disabled.
      if (!value || (composition && composition.epoch !== epoch)) resetHostInput();
    },
    userInput: () => { retainedHistory = false; },
    control: (value, epoch) => { if (enabled && epoch === inputEpoch) control = value; },
    inputDialog: value => { inputDialog = value; if (!value) resize(); },
    key: (value, epoch = inputEpoch) => {
      if (epoch !== inputEpoch) return;
      if (terminal.modes.applicationCursorKeysMode && /^\x1b\[[ABCDFH]$/.test(value)) value = '\x1bO' + value.slice(-1);
      if (enabled) terminal.input(value, true);
    },
    focus: () => terminal.focus(), selectAll: () => terminal.selectAll(),
    clearSelection: () => terminal.clearSelection(), selection: () => terminal.getSelection().slice(0,262144),
    configure,
    // Local test/inspection helpers only; they neither send input nor read server data.
    viewport: () => ({y: terminal.buffer.active.viewportY, base: terminal.buffer.active.baseY, rows: terminal.rows, cols: terminal.cols}),
    scrollToLine: value => terminal.scrollToLine(Math.max(0, Number(value) || 0)),
    sessionSerial: 0
  };
  if (window.meshTerminalConfiguration) configure(window.meshTerminalConfiguration);
  resize();
  TerminalBridge.ready();
})();
