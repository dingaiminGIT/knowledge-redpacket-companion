import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { Script, createContext } from 'node:vm';

// Check the actual embedded JS, including the Kotlin-escaped gateway placeholder.
const source = readFileSync(new URL('../app/src/main/java/com/dingaimin/dedaocompanion/DedaoBridgeServer.kt', import.meta.url), 'utf8');
const js = source.match(/<script>([\s\S]*?)<\/script>/)[1].replaceAll("${'$'}", '$');
const script = new Script(js);

async function scenario({ fail = false, nativeThrows = false } = {}) {
  const calls = [], requests = [], timers = [], elements = new Map();
  const context = createContext({
    window: { WebViewJavascriptBridge: { send(message, callback) {
      calls.push(message);
      if (message.sdkType === 'network.load') {
        if (message.data.url.endsWith('/bauhinia/v1/class/player/info')) {
          callback({ data: { red_packet_expire_day: '9月22日' } });
        } else {
          callback({ items: [{
            authority_intro: { red_packet_rights: true }, id: '1073', product_id: '1073',
            product_title: '测试课程', product_type: 66, is_article_collection: true,
            article_item: { id: '6004897', product_title: '测试条目', product_type: 65,
              resource: { audio_id: 'test-audio' } },
          }] });
        }
      }
      if (message.sdkType === 'jump.universal' && nativeThrows) throw Error('unsupported');
    } } },
    document: { getElementById(id) {
      if (!elements.has(id)) elements.set(id, { style: {} });
      return elements.get(id);
    } },
    location: { href: '' },
    fetch: async (url, options) => { requests.push({ url, options }); return { ok: !fail }; },
    setTimeout: (fn, ms) => { if (ms === 250) timers.push(fn); return 1; },
    clearTimeout() {},
    setInterval() { return 1; },
    clearInterval() {},
  });
  script.runInContext(context);
  for (let i = 0; i < 30; i++) await Promise.resolve();
  assert.equal(timers.length, 1);
  timers[0]();
  assert.equal(calls[0].data.url, '$_ENTREE_DOMAIN_$/mustard-view/v1/red_packet/category/list');
  assert.ok(calls.some(c => c.data?.url === '$_ENTREE_DOMAIN_$/bauhinia/v1/class/player/info'));
  const target = `dedaocompanion://bridge/${fail ? 'failed' : 'complete'}`;
  const navigation = calls.find(c => c.sdkType === 'jump.universal');
  assert.equal(navigation.data.type, 'scheme');
  assert.equal(navigation.data.route, target);
  assert.ok(requests.some(r => r.url.startsWith('/result/')));
  const submitted = JSON.parse(requests.find(r => r.url.startsWith('/result/')).options.body);
  assert.equal(submitted.items[0].expiresOn, '9月22日');
  assert.equal('parentId' in submitted.items[0], false);
  if (nativeThrows) assert.equal(context.location.href, target);
  else assert.equal(context.location.href, '');
  let prevented = false;
  elements.get('r').onclick({ preventDefault() { prevented = true; } });
  assert.ok(prevented);
}

await scenario();
await scenario({ fail: true });
await scenario({ nativeThrows: true });
console.log('Bridge page: success, failure, manual retry and native fallback passed');

// Run the embedded page, with no network, WebView or account.
async function simulate(pages, details = [{red_packet_expire_day:'12月31日'}], { knownExpiry = {} } = {}) {
  const uploads = [], events = [], elements = new Map();
  let pageCalls = 0, detailCalls = 0;
  const context = createContext({
    window: {
      __KNOWN_EXPIRY__: knownExpiry,
      WebViewJavascriptBridge: {send(message, callback) {
        if (message.sdkType !== 'network.load') return;
        const detail = message.data.url.endsWith('/player/info');
        const result = detail ? details[detailCalls++] : pages[pageCalls++];
        if (result instanceof Error) throw result;
        callback(result);
      }},
    },
    document: {getElementById: id => {
      if (!elements.has(id)) elements.set(id, {style:{}, textContent:''});
      return elements.get(id);
    }},
    location: {href:''},
    fetch: async (url, options) => {
      if (url.startsWith('/event/')) events.push(url);
      if (url.startsWith('/result/')) uploads.push(JSON.parse(options.body));
      return {ok:true};
    },
    setTimeout: () => 1, clearTimeout() {}, setInterval: () => 1, clearInterval() {},
  });
  script.runInContext(context);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(uploads.length, 1);
  return {...uploads[0], pageCalls, detailCalls, events, statusText: elements.get('s')?.textContent || ''};
}
const row = {authority_intro:{red_packet_rights:true}, id:12, product_id:12, product_type:65,
  title:'合成条目', collection_timestamp:123, resource:{audio_id:'fake'}};
const first = {items:[row],is_more:true};
const page = {items:[row],is_more:false};
const error = new Error('simulated timeout');
const partial = await simulate([first, {error:'offline'}, error]);
assert.equal(partial.status,'partial');
assert.equal(partial.listComplete,false);
assert.equal(partial.listCapped,false);
assert.equal(partial.items.length,1);
assert.equal(partial.pageCalls,3);
const missing = await simulate([page],[error,error]);
assert.equal(missing.status,'partial');
assert.equal(missing.listComplete,true);
assert.equal(missing.items[0].expiresOn,'');
assert.equal(missing.detailCalls,2);
assert.equal(missing.statusText,'部分信息待确认，正在返回伴侣。');
assert.equal((await simulate([page],[{}])).status,'partial');
assert.equal((await simulate([{items:[],is_more:false}])).status,'empty');
assert.equal((await simulate([{items:[{authority_intro:{red_packet_rights:false}}]}])).status,'empty');
assert.equal((await simulate([error,error])).status,'failed');
assert.equal((await simulate([{}])).status,'failed');
assert.equal((await simulate([{items:[{}]}])).status,'failed');
assert.equal((await simulate([first,first])).status,'partial');
assert.equal((await simulate([error,page])).status,'complete');
assert.equal((await simulate([first,{items:[],is_more:false}])).status,'complete');
assert.equal((await simulate([{items:[{...row, resource:{}}]}])).status,'failed');
console.log('Bridge page: partial pages, expiry loss, confirmed empty, failures, cursors and bounded retries passed');
assert.equal((await simulate([{data:{error:'offline', items:[]}}])).status,'failed');
assert.equal((await simulate([{items:[row,{}]}])).status,'partial');
assert.equal((await simulate([{items:[],is_more:'unknown'}])).status,'failed');
assert.equal((await simulate([{other:{list:[]}}])).status,'failed');
console.log('Bridge page: malformed nested response and mixed rows preserved');

// Ten full pages of valid items still hit the hard cap cleanly.
const fullCapPages = Array.from({length:10}, (_, p) => ({
  items: Array.from({length:20}, (_, i) => ({
    ...row, id: 20*p+i+1, collection_timestamp: 500-20*p-i,
    resource: {audio_id: `audio-${20*p+i+1}`},
    authority_intro: {red_packet_rights: true},
  })),
  is_more:true,
}));
const fullCap = await simulate(fullCapPages, Array(200).fill({red_packet_expire_day:'12月28日'}));
assert.equal(fullCap.pageCalls,10);
assert.equal(fullCap.pages,10);
assert.equal(fullCap.examined,200);
assert.equal(fullCap.items.length,200);
assert.ok(fullCap.items.every(item => item.expiresOn));
assert.equal(fullCap.listComplete,false);
assert.equal(fullCap.listCapped,true);
assert.equal(fullCap.status,'partial');
assert.ok(fullCap.events.some(u => u.includes('stage=list_fetching')));
console.log('Bridge page: 10-page hard cap marks listCapped while preserving honest listComplete=false');

// Early stop: once valid red packets are collected, 1 full expired page stops immediately.
const earlyStopPages = Array.from({length:10}, (_, p) => ({
  items: Array.from({length:20}, (_, i) => ({
    ...row, id: 20*p+i+1, collection_timestamp: 500-20*p-i,
    resource: {audio_id: `audio-${20*p+i+1}`},
    authority_intro: {red_packet_rights: p === 0 && i < 16},
  })),
  is_more:true,
}));
const earlyStopped = await simulate(earlyStopPages, Array(16).fill({red_packet_expire_day:'12月28日'}));
assert.equal(earlyStopped.pageCalls, 2);
assert.equal(earlyStopped.pages, 2);
assert.equal(earlyStopped.examined, 40);
assert.equal(earlyStopped.items.length, 16);
assert.ok(earlyStopped.items.every(item => item.expiresOn === '12月28日'));
assert.equal(earlyStopped.listComplete, false);
assert.equal(earlyStopped.listCapped, true);
assert.equal(earlyStopped.status, 'partial');
assert.equal(earlyStopped.statusText, '已确认 16 条有效红包，正在返回伴侣。');

// Defense: 1st page all expired does NOT stop early if 2nd page still has valid items; stops on 3rd expired page.
const delayedValidPages = [
  { items: Array.from({length:20}, (_, i) => ({...row, id: 100+i, collection_timestamp: 900-i, authority_intro: {red_packet_rights: false}})), is_more: true },
  { items: Array.from({length:2}, (_, i) => ({...row, id: 200+i, collection_timestamp: 700-i, resource: {audio_id: `late-${i}`}, authority_intro: {red_packet_rights: true}})), is_more: true },
  { items: Array.from({length:20}, (_, i) => ({...row, id: 300+i, collection_timestamp: 500-i, authority_intro: {red_packet_rights: false}})), is_more: true },
  { items: Array.from({length:20}, (_, i) => ({...row, id: 400+i, collection_timestamp: 300-i, authority_intro: {red_packet_rights: false}})), is_more: true },
];
const delayedValid = await simulate(delayedValidPages, [{red_packet_expire_day:'1月3日'}, {red_packet_expire_day:'1月4日'}]);
assert.equal(delayedValid.pageCalls, 3);
assert.equal(delayedValid.pages, 3);
assert.equal(delayedValid.items.length, 2);
assert.equal(delayedValid.listCapped, true);

// Two consecutive all-expired pages with 0 valid items stops cleanly and reports empty.
const allExpiredPages = Array.from({length:5}, (_, p) => ({
  items: Array.from({length:20}, (_, i) => ({...row, id: 500+20*p+i, collection_timestamp: 900-20*p-i, authority_intro: {red_packet_rights: false}})),
  is_more: true,
}));
const allExpired = await simulate(allExpiredPages, []);
assert.equal(allExpired.pageCalls, 2);
assert.equal(allExpired.pages, 2);
assert.equal(allExpired.items.length, 0);
assert.equal(allExpired.listCapped, true);
assert.equal(allExpired.status, 'empty');
assert.equal(allExpired.statusText, '已确认暂无有效红包，正在返回伴侣。');
console.log('Bridge page: early stop on expired pages (after valid zone, delayed valid, and 2 consecutive expired) passed');

// knownExpiryMap cache hits skip redundant /player/info requests; changed claimedAt or misses still fetch.
const cachePage = {
  items: [
    { ...row, id: 1, product_id: 1, collection_timestamp: 1000, resource: { audio_id: 'cached-same' } },
    { ...row, id: 2, product_id: 2, collection_timestamp: 2000, resource: { audio_id: 'cached-reclaimed' } },
    { ...row, id: 3, product_id: 3, collection_timestamp: 3000, resource: { audio_id: 'brand-new' } },
  ],
  is_more: false,
};
const cacheResult = await simulate(
  [cachePage],
  [
    { red_packet_expire_day: '1月10日' },
    { red_packet_expire_day: '1月12日' },
  ],
  {
    knownExpiry: {
      'cached-same': { expiresOn: '1月5日', claimedAt: 1000 },
      'cached-reclaimed': { expiresOn: '12月31日', claimedAt: 1500 },
    },
  },
);
assert.equal(cacheResult.status, 'complete');
assert.equal(cacheResult.detailCalls, 2);
assert.equal(cacheResult.expiryCached, 1);
assert.equal(cacheResult.items[0].expiresOn, '1月5日');
assert.equal(cacheResult.items[1].expiresOn, '1月10日');
assert.equal(cacheResult.items[2].expiresOn, '1月12日');
console.log('Bridge page: knownExpiryMap skips redundant /player/info calls and refreshes re-claimed items passed');
