const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {runInNewContext} = require('node:vm');

const script = readFileSync(0, 'utf8');

function installedRules(host, {frame = false, loading = false} = {}) {
  const rules = new Set();
  const root = {append: () => {}};
  const document = {
    documentElement: loading ? null : root,
    createElement: type => {
      assert.equal(type, 'style');
      return {sheet: {insertRule(rule) {
        if (rule.startsWith('[invalid')) throw new SyntaxError('malformed selector fixture');
        rules.add(rule);
      }}};
    },
    addEventListener(name, callback, options) {
      assert.equal(name, 'DOMContentLoaded');
      assert.equal(options.once, true);
      this.documentElement = root;
      callback();
    },
  };
  const window = {};
  window.top = frame ? {} : window;
  runInNewContext(script, {location: {hostname: host}, window, document});
  return rules;
}

const hidden = selector => `${selector}{display:none!important}`;
const allowedPage = installedRules('ExAmPlE.CoM');
assert(allowedPage.has(hidden('.sponsored')));
assert(!allowedPage.has(hidden('.banner')));
assert(allowedPage.has(hidden('[data-ad-slot]')));
assert(allowedPage.has(hidden('[data-sample="Offer"]')));
assert(allowedPage.has(hidden('.after-invalid')));
assert(![...allowedPage].some(rule => rule.includes('no-fetch-if') || rule.includes('color:red')));

assert(!installedRules('safe.example.com').has(hidden('.sponsored')));
const ordinary = installedRules('unrelated.example.net', {loading: true});
assert(ordinary.has(hidden('.banner')));
assert(!ordinary.has(hidden('.sponsored')));
assert.equal(installedRules('quiet.example.com').size, 0);
assert.equal(installedRules('example.com', {frame: true}).size, 0);
console.log('PASS 11 cosmetic filter scope and passive rule checks');
