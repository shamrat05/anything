'use strict';
const { readFileSync } = require('node:fs');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const java = readFileSync('app/src/main/java/dev/fastsearch/android/BrowserHlsDiscovery.java', 'utf8');
const definition = java.match(/static final String SCRIPT=([\s\S]*?);\r?\n\r?\n/);
assert.ok(definition, 'Find the HLS discovery script in the Java source');
const body = Function('MAX', 'return (' + definition[1] + ')')(8);
const script = new vm.Script(body);
const root = make('HTML', {}, null);
let count = 0;
function make(tagName, attrs = {}, parentElement, style = {}) {
    return { tagName, parentElement: parentElement === undefined ? root : parentElement,
        style, mediaKeys: attrs.mediaKeys ?? null, srcObject: attrs.srcObject ?? null,
        getBoundingClientRect() { return { width: attrs.width ?? 240, height: attrs.height ?? 136 }; },
        getAttribute(key) { return attrs[key] ?? null; },
        hasAttribute(key) { return Object.hasOwn(attrs, key); }
    };
}
function run(nodes, protocol = 'https:', framed = false) {
    const forbidden = () => assert.fail('Discovery must not access requests or session data');
    let current = 0;
    const window = {};
    window.top = framed ? {} : window;
    const document = { documentElement: root, baseURI: 'https://example.com/media/',
        createTreeWalker() { return { currentNode: root, nextNode: () => nodes[current++] || null }; },
        get cookie() { return forbidden(); }
    };
    return JSON.parse(JSON.stringify(script.runInNewContext({
        document, window, URL, location: { protocol }, getComputedStyle: e => e.style,
        fetch: forbidden, XMLHttpRequest: forbidden, localStorage: new Proxy({}, {get: forbidden}),
    }, {timeout: 400})));
}
function test(actual, wanted) { assert.deepEqual(actual, wanted); count++; }
const visible = make('VIDEO');
const embedded = make('VIDEO', {src: 'present.m3u8'});
const playlist = make('A', {href:'/named.M3U8',download:''});
const hidden = make('DIV',{hidden:''});
test(run([make('SOURCE',{src:'movie.m3u8'},visible),embedded,playlist,
    make('A',{href:'https://example.com/named.M3U8',download:''}),
    make('SOURCE',{src:'not-eligible.m3u8'},embedded)]),
    ['https://example.com/media/movie.m3u8','https://example.com/media/present.m3u8','https://example.com/named.M3U8']);
test(run([make('A',{href:'not-offered.m3u8'}),make('VIDEO',{src:'hidden.m3u8'},hidden),
    make('VIDEO',{src:'opt-out.m3u8', controlslist:'foo NODOWNLOAD bar'}),
    make('VIDEO',{src:'auth.m3u8', crossorigin:' Use-Credentials'}),
    make('VIDEO',{src:'protected.m3u8', mediaKeys:{}}),make('VIDEO',{src:'from-blob.m3u8',srcObject:{}}),
    make('VIDEO',{src:'zero.m3u8',width:0}),make('VIDEO',{src:'none.m3u8'},root,{display:'none'}),
    make('SOURCE',{src:'source-hidden.m3u8',hidden:''},visible),make('IFRAME')]),[]);
test(run(['https://name:token@example.com/media.m3u8','https://example.com:8443/media.m3u8',
    'private.m3u8?token=1','index.m3u8#info','/path/%2e%2e/signed.m3u8','a/../index.m3u8',
    'http://example.com/media.m3u8','//example.com/media.m3u8','blob:https://example.com/media.m3u8',
    'a\ntest?.m3u8','a\\b.m3u8','a//b.m3u8'].map(src=>make('VIDEO',{src}))),[]);
test(run([playlist],'http:'),[]);
test(run([playlist],'https:',true),[]);
test(run(Array.from({length:20},(_,i)=>make('VIDEO',{src:'clip'+i+'.m3u8'}))).length,8);
test(run([...Array.from({length:2048},()=>make('DIV')),playlist]),[]);
console.log('PASS '+count+' bounded HLS top-document discovery cases; no requests or session data');
