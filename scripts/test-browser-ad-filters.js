const assert = require('node:assert/strict');
const {runInNewContext} = require('node:vm');

async function readFixture() {
  const usage = 'Missing generated ad-filter fixture on stdin. Run bash scripts/test-browser-ad-filters.sh.';
  assert(!process.stdin.isTTY, usage);
  // A JVM producer may not have written to a nonblocking stdin pipe yet.
  process.stdin.setEncoding('utf8');
  const chunks = [];
  let length = 0;
  for await (const chunk of process.stdin) {
    length += chunk.length;
    assert(length <= 256 * 1024, 'Generated ad-filter fixture exceeds 256 KiB.');
    chunks.push(chunk);
  }
  const script = chunks.join('');
  assert(script.trim().length > 0, usage);
  return script;
}

function installedRules(script, host, {frame = false, loading = false} = {}) {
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

async function main() {
  const script = await readFixture();
  const hidden = selector => `${selector}{display:none!important}`;
  const allowedPage = installedRules(script, 'ExAmPlE.CoM');
  assert(allowedPage.has(hidden('.sponsored')));
  assert(!allowedPage.has(hidden('.banner')));
  assert(allowedPage.has(hidden('[data-ad-slot]')));
  assert(allowedPage.has(hidden('[data-sample="Offer"]')));
  assert(allowedPage.has(hidden('.after-invalid')));
  assert(![...allowedPage].some(rule => rule.includes('no-fetch-if') || rule.includes('color:red')));

  assert(!installedRules(script, 'safe.example.com').has(hidden('.sponsored')));
  const ordinary = installedRules(script, 'unrelated.example.net', {loading: true});
  assert(ordinary.has(hidden('.banner')));
  assert(!ordinary.has(hidden('.sponsored')));
  assert.equal(installedRules(script, 'quiet.example.com').size, 0);
  assert.equal(installedRules(script, 'example.com', {frame: true}).size, 0);
  const noGeneric = installedRules(script, 'sub.generic-off.example.com');
  assert(!noGeneric.has(hidden('[data-ad-slot]')));
  assert(!noGeneric.has(hidden('.generic-exclusions')));
  assert(noGeneric.has(hidden('.sponsored')));
  const noSpecific = installedRules(script, 'specific-off.example.com');
  assert(noSpecific.has(hidden('[data-ad-slot]')));
  assert(!noSpecific.has(hidden('.sponsored')));
  assert(!noSpecific.has(hidden('.generic-exclusions')));
  assert.equal(installedRules(script, 'both-off.example.com').size, 0);
  assert(installedRules(script, 'notgeneric-off.example.com').has(hidden('[data-ad-slot]')));
  assert(installedRules(script, 'invalid.example.com').has(hidden('[data-ad-slot]')));
  assert(!installedRules(script, 'excluded.example.com').has(hidden('.generic-exclusions')));
  console.log('PASS 21 cosmetic filter scope and passive rule checks');
}

main().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
