const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const flush = () => new Promise(resolve => setImmediate(resolve));

function setup({allow = 'Allow once', policy = 'tool.web_fetch', payment = false, origin = 'https://muse.ai/t/123'} = {}) {
  let observe, respond, leave;
  const clicks = [], messages = [], timer = [];
  const el = (label, attrs = {}) => ({
    isConnected:true, innerText:label, textContent:label, disabled:false, attrs,
    getAttribute(k) { return this.attrs[k] ?? null; },
    hasAttribute(k) { return Object.hasOwn(this.attrs, k); },
    getClientRects:() => [{}], closest:() => null,
    click() { clicks.push(this.innerText); },
  });
  const yes = el(allow, {'data-hatch-approval-primary-action':'true'});
  const no = el('Deny');
  const buttons = [yes, no];
  const card = el('Cho phép đọc example.org? ' + allow + ' Deny', {
    'data-maa-state':'clean', 'data-maa-approval-id':'a', 'data-maa-policy':policy,
    ...(payment ? {'data-maa-purchase':'1'} : {}),
  });
  card.querySelectorAll = selector => selector.includes('aria-expanded') ? [] : buttons;
  card.querySelector = () => null;
  const cards = [card];
  const sandbox = vm.createContext({
    document: { documentElement:{}, querySelectorAll:() => cards },
    location: new URL(origin), crypto: require('node:crypto').webcrypto,
    MutationObserver: class { constructor(fn){ observe = fn; } observe(){} disconnect(){} },
    getComputedStyle: () => ({visibility:'visible',display:'block',opacity:'1'}),
    addEventListener(type,fn) { if(type === 'pagehide') leave = fn; },
    removeEventListener(){},
    setTimeout(fn) { timer.push(fn); return timer.length; }, clearTimeout(){},
    chrome: {runtime: { id:'test', sendMessage: async m => {
      messages.push(m);
      if (m.type === 'CANCEL_APPROVAL' || m.type === 'REPORT_APPROVAL_RESULT') return {ok:true};
      return new Promise(resolve => { respond = (status, id = m.id) => resolve({ok:true,status,id}); });
    }}},
  });
  vm.runInContext(fs.readFileSync(path.join(__dirname, '../chrome-extension/approval.js'),'utf8'), sandbox);
  const run = cmd => sandbox.eddyApprovalTab(cmd, undefined, 'active-pair');
  const drain = () => { while (timer.length) timer.shift()(); };
  return {clicks, messages, card, cards, yes, no, buttons, run, sandbox,
    enable() { const result = run('start'); drain(); return result; },
    mutate() { observe([]); drain(); },
    respond(...v) { respond(...v); }, leave() { leave(); },
  };
}

test('Mở popup không bật duyệt và không quan sát trang ngoài Muse', () => {
  const a = setup();
  assert.equal(a.run('status').enabled,false);
  assert.equal(a.messages.length,0);
  for (const origin of ['https://muse.ai.example.org/', 'http://muse.ai/','https://notmuse.ai/']) {
    const b = setup({origin});
    assert.equal(b.enable().enabled,false);
    assert.equal(b.messages.length,0);
  }
});

test('Tab đã chọn chỉ chuyển thẻ một lần và chờ người bấm trên điện thoại', async () => {
  const a = setup();
  a.enable(); a.mutate(); a.mutate();
  assert.equal(a.messages.length,1);
  assert.equal(a.messages[0].type,'REQUEST_APPROVAL');
  assert.deepEqual(a.clicks,[]);
  a.respond('approved');
  await flush(); a.mutate();
  assert.deepEqual(a.clicks,['Allow once']);
  assert.equal(a.messages.length,2);
  assert.equal(a.messages[1].type,'REPORT_APPROVAL_RESULT');
  assert.equal(a.messages[1].id,a.messages[0].id);
  assert.equal(a.messages[1].applied,true);
});

test('Bấm từ chối trên điện thoại chọn đúng nút, bỏ qua và hết hạn không bấm gì', async () => {
  for (const [status,expect] of [['denied',['Deny']],['cancelled',[]],['timeout',[]],['unknown',[]]]) {
    const a=setup(); a.enable(); a.respond(status); await flush();
    assert.deepEqual(a.clicks,expect);
  }
});

test('Chỉ cho phép một lần, bỏ qua thanh toán, nút mơ hồ và thẻ gộp', () => {
  for (const options of [{allow:'Allow always'}, {allow:'OK'}, {allow:'Allow all'}, {payment:true}, {policy:'checkout'}]) {
    const a = setup(options); a.enable(); assert.equal(a.messages.length,0);
  }
  for (const change of [a=>a.buttons.push(a.yes), a=>a.cards.push(a.card), a=>a.yes.disabled=true,
    a=>a.yes.attrs['data-maa-scope']='connector_all_actions', a=>a.card.innerText='X'.repeat(500)]) {
    const a=setup(); change(a); a.enable(); assert.equal(a.messages.length,0);
  }
});

test('Không áp dụng kết quả cho trang, thẻ, văn bản hoặc nút đã đổi', async () => {
  for (const change of [a=>a.card.innerText='Thay đổi', a=>a.buttons[0]={...a.yes}, a=>a.card.attrs['data-maa-approval-id']='b',
    a=>a.sandbox.location.pathname='/new', a=>a.yes.isConnected=false, a=>a.yes.innerText='Always allow']) {
    const a=setup(); a.enable(); change(a); a.respond('approved'); await flush();
    assert.deepEqual(a.clicks,[]);
  }
  const a=setup(); a.enable(); a.respond('approved','other'); await flush(); assert.deepEqual(a.clicks,[]);
});

test('Khi tắt, rời trang hoặc mất thẻ, hủy chờ trên điện thoại và bỏ phản hồi muộn', async () => {
  for (const change of [a=>a.run('stop'),a=>a.leave(),a=>{a.cards.pop();a.mutate();}]) {
    const a=setup(); a.enable(); change(a);
    assert.equal(a.messages[1].type,'CANCEL_APPROVAL');
    assert.equal(a.messages[1].id,a.messages[0].id);
    a.respond('approved'); await flush(); assert.deepEqual(a.clicks,[]);
  }
});

function siteShare(domain='sentry.io') {
  const a=setup({allow:'Cho phép một lần'});
  a.no.innerText='Từ chối';
  const always={...a.no,innerText:'Luôn cho phép trang web này',attrs:{'data-maa-scope':'domain'}};
  a.buttons.splice(1,0,always);
  a.card.innerText='Cho phép Eddy chia sẻ thông tin với '+domain+'?\n'+
    '“Luôn cho phép” áp dụng cho '+domain+' và tất cả các miền phụ kèm theo, chứ không chỉ trang này.\n'+
    'Eddy muốn đọc liên kết X được cung cấp, tóm tắt ý chính và đề xuất bước tiếp theo bằng tiếng Việt.\n'+
    a.buttons.map(b=>b.innerText).join('\n');
  return a;
}
test('Thẻ chia sẻ có ba nút chỉ chuyển quyền một lần, đúng tên miền và lý do',async()=>{
  for (const [status,clicked] of [['approved',['Cho phép một lần']],['denied',['Từ chối']],['timeout',[]]]) {
    const a=siteShare();
    a.enable();
    assert.equal(a.messages.length,1);
    const m=a.messages[0];
    assert.equal(m.domain,'sentry.io');
    assert.match(m.summary,/chia sẻ thông tin với sentry\.io\?/);
    assert.match(m.summary,/liên kết X/);
    assert.doesNotMatch(m.summary,/luôn cho phép/i);
    assert.deepEqual(a.clicks,[]);
    a.respond(status); await flush();
    assert.deepEqual(a.clicks,clicked);
  }
});
test('Bỏ qua nút lạ, thông tin mâu thuẫn, tiền và yêu cầu đổi khi đang chờ',async()=>{
  for(const change of [a=>a.buttons[1].innerText='Cho phép tất cả',
    a=>a.card.innerText=a.card.innerText.replace('áp dụng cho sentry.io','áp dụng cho other.net'),
    a=>a.card.innerText=a.card.innerText.replace('đọc liên kết X','thanh toán'),
    a=>a.yes.attrs['data-maa-option-kind']='allow_always',
    a=>a.yes.attrs['data-maa-scope']='domain', a=>a.buttons.push(a.no)]) {
    const a=siteShare();change(a);a.enable();assert.equal(a.messages.length,0);
  }
  const b=siteShare();b.enable();b.card.innerText=b.card.innerText.replaceAll('sentry.io','example.org');
  b.respond('approved');await flush();assert.deepEqual(b.clicks,[]);
  const ack = b.messages.find(m => m.type === 'REPORT_APPROVAL_RESULT');
  assert.ok(ack && ack.applied === false && ack.id === b.messages[0].id);
});

test('Tên trợ lý tùy chỉnh vẫn chuyển đúng thẻ và dừng khi đổi mã ghép', async () => {
  const a = siteShare();
  a.card.innerText = a.card.innerText.replaceAll('Eddy','Trợ lý An');
  a.enable();
  assert.equal(a.messages[0].pairId, 'active-pair');
  assert.match(a.messages[0].summary,/Trợ lý An/);
  assert.equal(a.sandbox.eddyApprovalTab('status',undefined,'new-pair').enabled,false);
  a.respond('approved');
  await flush();
  assert.deepEqual(a.clicks,[]);
});
