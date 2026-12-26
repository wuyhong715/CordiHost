'use strict';
const root = document.getElementById('terminal');
const term = new Terminal({
    fontFamily: 'monospace',
    fontSize: 13, lineHeight: 1.2, cursorBlink: true, scrollback: 4000,
    theme: {
        foreground: '#e1e8e7', background: '#0c1114', cursor: '#7ce5c3',
        selectionBackground: '#2b504b', green: '#83d7a2', blue: '#82bcff',
        cyan: '#86e6ce', brightCyan: '#96efcf', brightBlue: '#8ac1ff', red: '#ff876b'
    }
});
const fit = new FitAddon.FitAddon();
term.loadAddon(fit);
term.open(root);
const send = (type, data) => CordiConsole.postMessage(JSON.stringify({type, data}));
term.onData(data => send('input', data));
term.onResize(({cols, rows}) => send('size', [cols, rows]));
const resize = () => {
    if (root.clientWidth > 32 && root.clientHeight > 48) fit.fit();
};
new ResizeObserver(resize).observe(root);
resize();
send('size', [term.cols, term.rows]);
window.output = (data) => term.write(Uint8Array.from(atob(data), c => c.charCodeAt(0)));
window.focusInput = () => term.focus();
send('ready', true);
