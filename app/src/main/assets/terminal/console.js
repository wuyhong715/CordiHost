'use strict';
const root = document.getElementById('terminal');
const term = new Terminal({
    fontFamily: 'monospace',
    // A static cursor lets WebView stop drawing at an idle prompt. Programs
    // can still select their own cursor via terminal control sequences.
    fontSize: 13, lineHeight: 1.2, cursorBlink: false, scrollback: 4000, minimumContrastRatio: 4.5,
    theme: {
        foreground: '#e1e8e7', background: '#0c1114', cursor: '#7ce5c3',
        selectionBackground: '#2b504b', green: '#83d7a2', blue: '#82bcff',
        cyan: '#86e6ce', brightCyan: '#96efcf', brightBlue: '#8ac1ff', red: '#ff876b',
        magenta: '#dfa8f8', yellow: '#e3c583', brightBlack: '#93a4ab'
    }
});
const fit = new FitAddon.FitAddon();
term.loadAddon(fit);
term.open(root);
const send = (type, data) => CordiConsole.postMessage(JSON.stringify({type, data}));
term.onData(data => send('input', data));
term.onResize(({cols, rows}) => send('size', [cols, rows]));
const resize = () => {
    // Some Android WebViews initially resolve percentage heights against a
    // zero-height document. Use the viewport, including IME/rotation changes.
    const h = Math.floor(window.innerHeight);
    if (h < 48 || window.innerWidth < 32) return;
    const px = h + 'px';
    for (const element of [document.documentElement, document.body, root]) {
        if (element.style.height !== px) element.style.height = px;
    }
    fit.fit();
    term.refresh(0, term.rows - 1);
};
// IME and rotations can notify all three observers in one animation frame.
let pendingResize = false;
const scheduleResize = () => {
    if (pendingResize) return;
    pendingResize = true;
    requestAnimationFrame(() => {
        pendingResize = false;
        resize();
    });
};
window.addEventListener('resize', scheduleResize);
window.visualViewport?.addEventListener('resize', scheduleResize);
new ResizeObserver(scheduleResize).observe(root);
// Acknowledge parsing, not just delivery to JS. xterm can queue writes
// while the renderer is busy. Let the native ring provide backpressure.
let sequence = 0;
window.output = (data) => {
    let bytes;
    if (data instanceof ArrayBuffer) {
        bytes = new Uint8Array(data);
    } else {
        const decoded = atob(data);
        bytes = new Uint8Array(decoded.length);
        for (let i = 0; i < decoded.length; i++) bytes[i] = decoded.charCodeAt(i);
    }
    const current = ++sequence;
    term.write(bytes, () => send('written', current));
};
CordiConsole.onmessage = event => window.output(event.data);
window.focusInput = () => term.focus();
resize();
send('ready', true);
send('size', [term.cols, term.rows]);
