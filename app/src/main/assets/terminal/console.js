'use strict';
const root = document.getElementById('terminal');
const term = new Terminal({
    fontFamily: 'monospace',
    fontSize: 13, lineHeight: 1.2, cursorBlink: true, scrollback: 4000, minimumContrastRatio: 4.5,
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
window.addEventListener('resize', resize);
window.visualViewport?.addEventListener('resize', resize);
new ResizeObserver(resize).observe(root);
resize();
send('size', [term.cols, term.rows]);
window.output = (data) => term.write(Uint8Array.from(atob(data), c => c.charCodeAt(0)));
window.focusInput = () => term.focus();
send('ready', true);
