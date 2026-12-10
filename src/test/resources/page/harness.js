// Runs a page's scripts in node against a fake DOM, a fake clock and a routed fetch, then runs a
// scenario and prints what it reports as JSON. Usage: node harness.js <page.html> <scenario.js>.
// A scenario is the body of an async function receiving `page` (see below) and `report(obj)`.
'use strict';

const fs = require('fs');
const path = require('path');
const vm = require('vm');

const [, , pagePath, scenarioPath] = process.argv;
const html = fs.readFileSync(pagePath, 'utf8');
// The page's <script src="/…"> files in page order, as the browser runs them.
const scripts = [...html.matchAll(/<script src="\/([^"]+)"><\/script>/g)]
    .map(m => ({ file: m[1], code: fs.readFileSync(path.join(path.dirname(pagePath), m[1]), 'utf8') }));

function stripTags(s) {
    return String(s).replace(/<[^>]*>/g, '').replace(/&lt;/g, '<').replace(/&gt;/g, '>')
        .replace(/&quot;/g, '"').replace(/&#39;/g, "'").replace(/&amp;/g, '&');
}

// The classes and the hidden attribute each element starts with, so "is it hidden?" answers as the real page would.
const initialClasses = new Map();
const initialHidden = new Set();
for (const m of html.matchAll(/<[a-zA-Z0-9]+\b([^>]*)>/g)) {
    const id = /\bid="([^"]+)"/.exec(m[1]);
    const cls = /\bclass="([^"]*)"/.exec(m[1]);
    if (id) initialClasses.set(id[1], cls ? cls[1].split(/\s+/).filter(Boolean) : []);
    if (id && /(?:^|\s)hidden(?=[\s=]|$)/.test(m[1].replace(/"[^"]*"/g, '""'))) initialHidden.add(id[1]);
}

// As in a browser, whatever goes into an element's dataset comes back as a string.
function fakeDataset() {
    return new Proxy({}, { set(target, key, value) { target[key] = String(value); return true; } });
}

function fakeElement(id, startClasses) {
    const classes = new Set(startClasses || initialClasses.get(id) || []);
    const el = {
        id, dataset: fakeDataset(), style: {}, attributes: {}, listeners: {}, children: [],
        nodeType: 1, tagName: '', childNodes: [], written: false,
        value: '', disabled: false, checked: false, title: '', href: '', open: false, scrollTop: 0,
        hidden: initialHidden.has(id),
        htmlWrites: 0, classLog: [], _html: '', _text: '',
        get innerHTML() { return this._html; },
        set innerHTML(v) { this._html = String(v); this._text = stripTags(v); this.htmlWrites++; this.written = true; },
        get textContent() { return this._text; },
        set textContent(v) { this._text = String(v ?? ''); this._html = this._text; this.written = true; },
        classList: {
            add(...cs) { for (const c of cs) { classes.add(c); el.classLog.push('+' + c); } },
            remove(...cs) { for (const c of cs) { classes.delete(c); el.classLog.push('-' + c); } },
            toggle(c, force) {
                const on = force === undefined ? !classes.has(c) : !!force;
                if (on) this.add(c); else this.remove(c);
                return on;
            },
            contains: c => classes.has(c),
        },
        addEventListener(type, fn) { (this.listeners[type] ||= []).push(fn); },
        removeEventListener() {},
        querySelectorAll: () => [],
        querySelector: () => null,
        closest: () => null,
        contains: () => false,
        focus() { doc.activeElement = el; },
        blur() {}, select() {}, remove() {}, scrollIntoView() {},
        appendChild(child) { child.parentNode = el; },
        setAttribute(k, v) { this.attributes[k] = String(v); },
        removeAttribute(k) { delete this.attributes[k]; },
        getAttribute(k) { return k in this.attributes ? this.attributes[k] : null; },
        getBoundingClientRect: () => ({ left: 0, top: 0, width: 0, height: 0 }),
    };
    return el;
}

const els = new Map();
const byId = id => {
    if (!els.has(id)) els.set(id, fakeElement(id));
    return els.get(id);
};

function decode(s) {
    return s.replace(/&(#x[0-9a-f]+|#\d+|amp|lt|gt|quot|nbsp);/gi, (whole, name) => name[0] === '#'
        ? String.fromCodePoint(name[1] === 'x' || name[1] === 'X' ? parseInt(name.slice(2), 16) : +name.slice(1))
        : { amp: '&', lt: '<', gt: '>', quot: '"', nbsp: '\u00a0' }[name.toLowerCase()]);
}

const VOID_TAGS = /^(area|br|col|embed|hr|img|input|link|meta|source|wbr)$/i;

// The page's <body> as a browser holds it: elements with their attributes and children, and text, so the page's
// script walks its own HTML as it would in a browser. An element with an id is the one page.el(id) gives.
function bodyOf(source) {
    const open = /<body\b([^>]*)>/i.exec(source);
    const body = fakeElement('body', (/\bclass="([^"]*)"/.exec(open ? open[1] : '') || ['', ''])[1].split(/\s+/)
        .filter(Boolean));
    body.tagName = 'BODY';
    if (!open) return body;
    const stack = [body];
    const tags = /<!--[\s\S]*?-->|<(\/?)([a-zA-Z][a-zA-Z0-9]*)\b((?:[^>"']|"[^"]*"|'[^']*')*)>|([^<]+)/g;
    tags.lastIndex = open.index + open[0].length;
    for (let m; (m = tags.exec(source)) && stack.length; ) {
        const [, closing, tag, rest, text] = m;
        const parent = stack[stack.length - 1];
        if (text !== undefined) {
            parent.childNodes.push({ nodeType: 3, nodeValue: decode(text) });
        } else if (closing) {
            const at = stack.map(e => e.tagName).lastIndexOf(tag.toUpperCase());
            if (at > 0) stack.length = at;
            else if (tag.toLowerCase() === 'body') break;
        } else if (tag) {
            const attrs = {};
            for (const a of rest.matchAll(/([^\s=\/]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?/g))
                attrs[a[1]] = decode(a[2] ?? a[3] ?? a[4] ?? '');
            const el = attrs.id ? byId(attrs.id) : fakeElement('', (attrs.class || '').split(/\s+/).filter(Boolean));
            el.tagName = tag.toUpperCase();
            Object.assign(el.attributes, attrs);
            parent.childNodes.push(el);
            if (!VOID_TAGS.test(tag) && !/\/\s*$/.test(rest)) stack.push(el);
        }
    }
    return body;
}

// What a reader sees of a node: the page's own text, and what the script wrote in place of it. Hidden parts count.
function shownText(node) {
    if (node.nodeType === 3) return node.nodeValue;
    if (node.written) return node._text;
    return node.childNodes.map(shownText).join('');
}

// The elements of the page's own HTML that pass the test, in page order.
function staticElements(test) {
    const out = [];
    (function walk(node) {
        for (const child of node.childNodes) {
            if (child.nodeType !== 1) continue;
            if (test(child)) out.push(child);
            walk(child);
        }
    })(doc.body);
    return out;
}
const docListeners = {};
const winListeners = {};
const doc = {
    hidden: false,
    activeElement: null,
    getElementById: byId,
    querySelector: sel => byId('query:' + sel),
    querySelectorAll: () => [],
    addEventListener(type, fn) { (docListeners[type] ||= []).push(fn); },
    createElement: () => fakeElement(''),
    documentElement: fakeElement('html'),
};
doc.body = bodyOf(html);

let clock = Date.parse('2026-10-07T12:00:00Z');
let nextTimer = 1;
const timers = new Map();
function addTimer(fn, ms, repeat) {
    const id = nextTimer++;
    timers.set(id, { id, fn, ms: ms || 0, at: clock + (ms || 0), repeat });
    return id;
}

const routes = [];
const fetches = [];
async function fakeFetch(url, opts = {}) {
    const method = (opts.method || 'GET').toUpperCase();
    fetches.push({ url, method, body: opts.body });
    const route = routes.filter(r => url.startsWith(r.prefix) && (!r.method || r.method === method))
        .sort((a, b) => b.prefix.length - a.prefix.length)[0];
    let answer = route ? route.answer : { status: 404, body: {} };
    if (typeof answer === 'function') answer = await answer(url, method);
    const status = answer.status || 200;
    const body = JSON.parse(JSON.stringify(answer.body === undefined ? {} : answer.body));
    return {
        ok: status >= 200 && status < 300, status,
        json: async () => body,
        headers: { get: () => null },
    };
}

const storage = new Map();
const sessionStore = new Map();
const location = { search: '', pathname: path.basename(pagePath) === 'index.html' ? '/ignite' : '/' + path.basename(pagePath), reload() {} };
function navigate(url) {
    const [pathname, search] = String(url).split('?', 2);
    if (pathname) location.pathname = pathname;
    location.search = search === undefined ? '' : '?' + search;
}
const pushed = [];
const ctx = {
    document: doc,
    console,
    location,
    history: {
        pushState(state, title, url) {
            pushed.push(url);
            navigate(url);
        },
        replaceState(state, title, url) { navigate(url); },
    },
    localStorage: {
        getItem: k => (storage.has(k) ? storage.get(k) : null),
        setItem: (k, v) => storage.set(k, String(v)),
        removeItem: k => storage.delete(k),
    },
    sessionStorage: {
        getItem: k => (sessionStore.has(k) ? sessionStore.get(k) : null),
        setItem: (k, v) => sessionStore.set(k, String(v)),
        removeItem: k => sessionStore.delete(k),
    },
    navigator: { clipboard: { writeText: async () => {} } },
    matchMedia: q => ({ matches: page.narrow && /max-width/.test(q), addEventListener() {}, addListener() {} }),
    fetch: fakeFetch,
    setTimeout: (fn, ms) => addTimer(fn, ms, false),
    setInterval: (fn, ms) => addTimer(fn, ms, true),
    requestAnimationFrame: fn => addTimer(fn, 16, false),
    clearTimeout: id => timers.delete(id),
    clearInterval: id => timers.delete(id),
    confirm: () => true,
    alert: () => {},
    innerWidth: 1280,
    // An element's custom properties are what a scenario puts into its style: style['--muted'] = '#666'.
    getComputedStyle: el => ({ getPropertyValue: name => (el.style && el.style[name]) || '' }),
    addEventListener(type, fn) { (winListeners[type] ||= []).push(fn); },
    URL, URLSearchParams,
};
ctx.window = ctx;
vm.createContext(ctx);
vm.runInContext('Date.now = () => __clock();', Object.assign(ctx, { __clock: () => clock }));

async function settle() {
    for (let i = 0; i < 30; i++)
        await new Promise(r => setImmediate(r));
}

const page = {
    narrow: false,
    el: byId,
    text: el => shownText(typeof el === 'string' ? byId(el) : el),
    staticElements,
    run: code => vm.runInContext(code, ctx),
    route(prefix, answer, method) {
        const i = routes.findIndex(r => r.prefix === prefix && r.method === method);
        if (i >= 0) routes.splice(i, 1);
        routes.push({ prefix, answer, method });
    },
    fetches: prefix => fetches.filter(f => f.url.startsWith(prefix)),
    pushed,
    location,
    settle,
    timers: () => [...timers.values()].map(t => ({ ms: t.ms, repeat: t.repeat, in: t.at - clock })),
    now: () => clock,
    async load(search) {
        navigate(search || '');
        for (const s of scripts)
            vm.runInContext(s.code, ctx, { filename: s.file });
        await settle();
    },
    // Moves the clock forward, firing every timer that falls due on the way.
    async tick(ms) {
        const until = clock + ms;
        for (;;) {
            const due = [...timers.values()].filter(t => t.at <= until).sort((a, b) => a.at - b.at)[0];
            if (!due) break;
            clock = Math.max(clock, due.at);
            if (due.repeat) due.at = clock + Math.max(1, due.ms);
            else timers.delete(due.id);
            due.fn();
            await settle();
        }
        clock = until;
    },
    async setHidden(hidden) {
        doc.hidden = hidden;
        for (const fn of docListeners.visibilitychange || []) fn();
        await settle();
    },
    async popstate() {
        for (const fn of winListeners.popstate || []) fn();
        await settle();
    },
    // A mouse event on `target`, such as a click, as the document hears it.
    async mouse(type, target, more) {
        const e = { target, preventDefault() {}, ctrlKey: false, metaKey: false, clientX: 0, clientY: 0, ...more };
        for (const fn of docListeners[type] || []) fn(e);
        await settle();
    },
    async keydown(key, target, more) {
        doc.activeElement = target || doc.body;
        const e = { key, target: doc.activeElement, preventDefault() {}, ctrlKey: false, metaKey: false, altKey: false,
            ...more };
        for (const fn of docListeners.keydown || []) fn(e);
        await settle();
    },
};

(async () => {
    const out = {};
    const report = obj => Object.assign(out, obj);
    const scenario = fs.readFileSync(scenarioPath, 'utf8');
    const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
    await new AsyncFunction('page', 'report', scenario)(page, report);
    process.stdout.write(JSON.stringify(out));
})().catch(e => {
    console.error(e && e.stack || e);
    process.exit(1);
});
