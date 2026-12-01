const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const {runInNewContext} = require('node:vm');
const assert = require('node:assert/strict');

const filter = readFileSync(join(__dirname, '../app/src/main/assets/browser-notification-lure.js'), 'utf8');
let scheduled;
let observe;
const documentElement = {};
const body = {};
const frames = [];
function frame(html, position, width, height) {
  const box = {
    parentElement: body,
    hidden: false,
    getBoundingClientRect: () => ({width, height}),
    computed: {position, zIndex: '2147483647'},
    style: {setProperty: (name, value, priority) => {
      assert.deepEqual([name, value, priority], ['display', 'none', 'important']);
      box.hidden = true;
    }},
  };
  frames.push({
    parentElement: box,
    getAttribute: name => name === 'srcdoc' ? html : null,
    computed: {position: 'static', zIndex: 'auto'},
  });
  return box;
}
const lure = frame('<p>Click <em>Allow</em> if you are not a robot</p>', 'fixed', 800, 650);
const genuine = frame('<p>Verify that you are human</p><button>Continue</button>', 'fixed', 800, 650);
const inline = frame('<p>Click Allow if you are not a robot</p>', 'static', 800, 650);
const small = frame('<p>Click Allow if you are not a robot</p>', 'fixed', 200, 100);
runInNewContext(filter, {
  document: {body, documentElement, querySelectorAll: () => frames},
  innerWidth: 800,
  innerHeight: 650,
  getComputedStyle: element => element.computed,
  setTimeout: callback => { scheduled = callback; return 1; },
  MutationObserver: class {
    constructor(callback) { observe = callback; }
    observe() {}
  },
});
scheduled();
assert.ok(lure.hidden);
assert.ok(!genuine.hidden);
assert.ok(!inline.hidden);
assert.ok(!small.hidden);
const added = frame('<p>Tap Allow to verify you are human</p>', 'fixed', 800, 650);
observe();
scheduled();
assert.ok(added.hidden);
console.log('PASS 5 fake notification overlay cases');
