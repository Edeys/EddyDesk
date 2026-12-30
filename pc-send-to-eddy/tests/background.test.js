const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

function extension({ selection = '', field = null, failPost = false, status = 200, active = false,
  deskState = 'playing', pending = false, approval = 'approved', auth = true, api = 2, linkApi = 1,
  queueApi = 1, badReceipt = false } = {}) {
  const base = path.join(__dirname, '../chrome-extension');
  const page = { id: 12, title: 'Trang hiện tại', url: 'https://example.org/reading' };
  const calls = [];
  const listeners = {};
  const local = { phoneIp: '192.168.1.5', pairId:'active-pair', token: 'a'.repeat(32) };
  const event = key => ({ addListener(fn) { listeners[key] = fn; } });
  const storage = { get: async () => ({ ...local }), set: async obj => Object.assign(local, obj),
    remove: async key => { for (const k of [key].flat()) delete local[k]; },
    setAccessLevel: async opt => { listeners.access = opt.accessLevel; } };
  const env = vm.createContext({
    console, URL, TextEncoder, AbortController, crypto: require('node:crypto').webcrypto,
    setTimeout(fn,ms) { if (ms === 4500) listeners.clearBadge = fn; return 1; }, clearTimeout() {},
    importScripts(...names) {
      for (const name of names) {
        vm.runInContext(fs.readFileSync(path.join(base, name), 'utf8'), env);
      }
    },
    fetch: async (url, opts = {}) => {
      calls.push({url, body: opts.body ? JSON.parse(opts.body) : null, headers: opts.headers, redirect:opts.redirect, credentials:opts.credentials});
      if (url.endsWith('/health') && listeners.offline) throw new TypeError('offline');
      if (url.endsWith('/health') && listeners.denied) return {ok:false,status:401,json:async()=>({ok:false})};
      if (url.includes('/desk?work_id=') && listeners.receipt) {
        return {ok:true,status:200,json:async()=>listeners.receipt};
      }
      if (url.includes('/desk/links')) return {ok:true,status:200,json:async()=>listeners.history};
      if (url.endsWith('/push') && failPost) throw new TypeError('connection lost after send');
      const code = url.endsWith('/push') ? status : 200;
      const last = calls.at(-1);
      if (url.endsWith('/desk/saved')) {
        return {ok:true,status:200,json:async () => ({ok:true,items:[
          {id:'pc_one', title:'Bài đã lưu', updated_at:53, content:'Không chuyển cho popup',note:'Riêng tư'},
        ]})};
      }
      if (last.body?.id && url.endsWith('/approval/request')) {
        return {ok:true,status:200,json:async () => ({ok:true,status:'pending',id:last.body.id})};
      }
      if (url.includes('/approval/status')) {
        return {ok:true,status:200,json:async () => ({ok:true,status:approval,id:auth ? new URL(url).searchParams.get('id') : 'wrong'})};
      }
      return {ok: code === 200, status: code, json: async () => ({
        ok: code === 200, device: listeners.device || 'EddyDesk', connected: true, call_active: active,
        accepted:true, approval_api:1, approval_ack_api:1, mute_api:1, push_api:api, link_task_api:linkApi, mode:last.body?.mode,
        link_queue_api:queueApi, link_history_api:1, work_ids:last.body?.urls?.map((_,i) =>
          'link_' + last.body.id + (i || badReceipt ? '_' + (i+1) : '')),
        work_id:'link_' + last.body?.id, saved_api:1, id:last.body?.id || 'test-1',
        active:['playing','paused','preparing','handoff'].includes(deskState), approval_pending:pending,
        state:url.endsWith('/desk') ? deskState : last.body?.mode === 'save' ? 'saved' : 'preparing',
        error: code === 401 ? 'invalid token' : undefined,
      })};
    },
    chrome: {
      alarms: {onAlarm:event('alarm'), get:async()=>listeners.scheduled,
        create:(name,options)=>{ listeners.scheduled={name,...options}; },
        clear:async()=>{listeners.scheduled=null;}},
      storage: {local, session: storage, onChanged: event('change')},
      runtime: {id:'extension',getURL:name=>'chrome-extension://extension/'+name,onInstalled: event('install'), onMessage: event('message'), onStartup: event('startup'),
        getManifest: () => JSON.parse(fs.readFileSync(path.join(base, 'manifest.json'), 'utf8'))},
      contextMenus: {onClicked: event('menu')}, commands: {onCommand: event('command')},
      tabs: {query: async () => [page], onRemoved: event('removed'), onUpdated: event('updated')},
      permissions: {onAdded:event('permissionAdded'),
        contains: async query => { listeners.check=query; return listeners.granted !== false; },
        remove: async query => { listeners.revoke=query; return true; }},
      scripting: {executeScript: async ({func, args}) => {
        if (func.name === 'eddyApprovalTab') {
          (listeners.injections ||= []).push(args);
          return [{result:{enabled:args[0] === 'start'}}];
        }
        return [{result:func(...(args || []))}];
      }},
      action: {setBadgeText({text}) { listeners.badge = text; }, setBadgeBackgroundColor() {},
        setTitle({title}) { listeners.title = title; }},
    },
    window: {getSelection: () => selection},
    document: {title: page.title, activeElement:field, querySelectorAll: () => [], querySelector: () => null, body: {innerText:'Thông tin riêng ở trang cha, không được gửi nhầm.'}},
    location: new URL(page.url),
  });
  env.chrome.storage.local = storage;
  env.self = env;
  vm.runInContext(fs.readFileSync(path.join(base, 'background.js'), 'utf8'), env);
  return {
    page, calls, listeners, local,
    pushes: () => calls.filter(c => c.url.endsWith('/push')),
    message: (msg, sender = {id:'extension',url:'chrome-extension://extension/popup.html'}) => new Promise((resolve, reject) => {
      if (!listeners.message(msg, sender, resolve)) reject(new Error('Không xử lý ' + msg.type));
    }),
  };
}

test('Lỗi đang gọi hết hạn cùng dấu báo lỗi trên biểu tượng Eddy', async () => {
  const app = extension({active:true});
  await app.listeners.command('send-to-eddy-call');
  assert.match(app.listeners.title, /cuộc gọi/);
  assert.equal(app.listeners.badge,'!');
  app.listeners.clearBadge();
  assert.equal(app.listeners.badge,'');
  assert.equal(app.listeners.title,'Gửi sang EddyDesk');
  assert.equal(app.pushes().length,0);
});

test('Chuột phải lên liên kết không gửi nội dung của trang cha', async () => {
  const app = extension();
  await app.listeners.menu({menuItemId:'eddy-read', linkUrl:'https://example.net/bai'}, app.page);
  const [sent] = app.pushes();
  assert.equal(sent.body.url, 'https://example.net/bai');
  assert.equal(sent.body.content, '');
  assert.notEqual(sent.body.title, app.page.title);
});

test('Alt+E tôn trọng cả đoạn bôi đen dưới 20 ký tự', async () => {
  const app = extension({selection:'chỉ đọc dòng này'});
  await app.listeners.command('send-to-eddy-call');
  assert.equal(app.pushes()[0].body.content, 'chỉ đọc dòng này');
  assert.equal(app.pushes()[0].body.mode, 'read');
  app.local.shortcut='call';
  await app.listeners.command('send-to-eddy-call');
  assert.equal(app.pushes()[1].body.mode, 'call');
});

test('Giữ bài cục bộ không gọi mạng, chỉ chuyển sau khi bấm và không để lộ toàn văn', async () => {
  const a = extension({selection:'Một đoạn ngắn. ' + 'nội dung '.repeat(30) + 'kết thúc riêng'});
  const msg={type:'KEEP_ON_PC',note:'Ghi chú riêng'};
  const [x,y]=await Promise.all([a.message(msg), a.message(msg)]);
  assert.equal(a.listeners.access, 'TRUSTED_CONTEXTS');
  assert.ok(x.ok && y.ok);
  const {items}=await a.message({type:'PC_LIST'});
  assert.equal(items.length,1);
  assert.doesNotMatch(JSON.stringify(items),/kết thúc riêng|Ghi chú riêng|example.org|a{32}/);
  assert.equal(a.calls.length,0);
  await assert.rejects(a.message({type:'PC_LIST'},{tab:{id:1}}));
  const [sent,duplicate]=await Promise.all([1,2].map(()=>a.message({type:'PC_TRANSFER',id:items[0].id})));
  assert.equal(sent.ok,true);
  assert.equal(duplicate.ok,false);
  assert.equal(a.pushes().length,1);
  const body=a.pushes()[0].body;
  assert.equal(body.mode,'save');
  assert.equal(body.id,items[0].id);
  assert.equal(body.note,'Ghi chú riêng');
  assert.match(body.content,/kết thúc riêng$/);
  assert.equal(body.url,'');
  assert.equal((await a.message({type:'PC_LIST'})).items.length,0);
});

test('Nếu chưa nhận được biên nhận thì bài vẫn trên PC và giữ nguyên mã khi thử tay', async () => {
  const a=extension({failPost:true, selection:'Xin đọc'});
  const {items:[{id}]}=await a.message({type:'KEEP_ON_PC'});
  for(let i=1; i<=2; i++) {
    assert.equal((await a.message({type:'PC_TRANSFER',id})).ok,false);
    assert.equal(a.pushes().length,i);
    assert.equal(a.pushes().at(-1).body.id,id);
    assert.equal((await a.message({type:'PC_LIST'})).items[0].id,id);
  }
  const erased=await a.message({type:'PC_REMOVE',id});
  assert.deepEqual([...erased.items],[]);
  assert.equal(a.pushes().length,2);
});

test('Không ghi đè bài cũ hoặc cắt âm thầm khi PC đã đầy', async () => {
  const a=extension({selection:'Một câu'});
  for(let i=0;i<20;i++) assert.equal((await a.message({type:'KEEP_ON_PC',note:String(i)})).ok,true);
  const before=await a.message({type:'PC_LIST'});
  assert.equal(before.items.length,20);
  const next=await a.message({type:'KEEP_ON_PC',note:'ngoài hạn mức'});
  assert.equal(next.ok,false);
  assert.deepEqual((await a.message({type:'PC_LIST'})).items,before.items);
  assert.equal(a.calls.length,0);
  const b=extension({selection:'C'.repeat(7001)});
  assert.equal((await b.message({type:'KEEP_ON_PC'})).ok,false);
  assert.equal((await b.message({type:'PC_LIST'})).items.length,0);
});

test('Phím tắt dừng hoặc tạm dừng chỉ điều khiển đúng bài trên điện thoại, không gửi trang', async () => {
  for (const [deskState,cmd,action] of [['playing','toggle-reading','pause'],['paused','toggle-reading','resume'],
    ['preparing','stop-reading','stop'],['handoff','stop-reading','stop'],['paused','stop-reading','stop']]) {
    const a=extension({deskState});
    await a.listeners.command(cmd);
    assert.deepEqual(a.calls.filter(c => c.body).map(c=>c.body), [{id:'test-1',action}]);
    assert.equal(a.pushes().length,0);
  }
  for (const opts of [{deskState:'paused',pending:true},{deskState:'preparing'},{deskState:'completed'}, {active:true}]) {
    const a=extension(opts);
    await a.listeners.command('toggle-reading');
    assert.equal(a.calls.filter(c=>c.body).length,0);
  }
});

test('Chỉ gửi đoạn đã chọn trong ô soạn thảo, không gửi trang hoặc nội dung trường nhạy cảm', async () => {
  const field = {tagName:'TEXTAREA',value:'Riêng tư. Cà phê. Riêng tư.',selectionStart:10,selectionEnd:16};
  const a=extension({field});
  await a.listeners.command('send-to-eddy-call');
  assert.equal(a.pushes()[0].body.content,'Cà phê');
  assert.equal(a.pushes()[0].body.url,'');
  for (const input of [{...field, tagName:'INPUT',type:'password'}, {...field, selectionEnd:10},
    {tagName:'INPUT',type:'text',value:'không gửi',selectionStart:0,selectionEnd:0}]) {
    const b=extension({field:input});
    await b.listeners.command('send-to-eddy-call');
    assert.equal(b.pushes().length,0);
  }
});

test('Không gửi cả trang khi không đọc được phần chọn trong khung nhúng', async () => {
  const a=extension({field:{tagName:'IFRAME'}});
  await a.listeners.command('send-to-eddy-call');
  assert.equal(a.pushes().length,0);
  await a.listeners.menu({menuItemId:'eddy-read',selectionText:'Dòng trong khung'},a.page);
  assert.equal(a.pushes()[0].body.content,'Dòng trong khung');
});

test('Khi vừa chọn chữ vừa nhấp chuột phải vào liên kết thì ưu tiên đúng đoạn chữ', async () => {
  const a=extension();
  await a.listeners.menu({menuItemId:'eddy-read',selectionText:'Đoạn cần nghe',linkUrl:'https://example.net/link'},a.page);
  assert.equal(a.pushes()[0].body.content,'Đoạn cần nghe');
  assert.equal(a.pushes()[0].body.url,'');
});

test('Mất phản hồi sau POST không tự gửi trùng bài sang máy khác', async () => {
  const app = extension({failPost:true});
  const result = await app.message({type:'SEND_ACTIVE_TAB', mode:'read'});
  assert.equal(result.ok, false);
  assert.equal(app.pushes().length, 1);
  assert.equal(app.local.phoneIp,'192.168.1.5');
});

test('Từ chối token không được đổi máy hoặc tự thử khóa khác', async () => {
  const app = extension({status:401});
  const result = await app.message({type:'SEND_ACTIVE_TAB', mode:'read'});
  assert.equal(result.ok, false);
  assert.equal(app.pushes().length, 1);
  assert.match(result.error,/token|mã/i);
});

test('Popup và phím tắt chỉ báo đã nhận khi điện thoại xác nhận, giữ mã bài để điều khiển', async () => {
  const app = extension();
  const result = await app.message({type:'SEND_ACTIVE_TAB',mode:'read',note:'Chi phí?'});
  assert.equal(result.ok,true);
  assert.equal(app.pushes()[0].body.mode,'read');
  assert.equal(app.pushes()[0].body.note,'Chi phí?');
  assert.match(app.pushes()[0].body.id, /^[a-zA-Z0-9_-]{8,80}$/);
  assert.equal(result.data.state,'preparing');
});

test('Đang trong cuộc gọi thì chưa gửi thêm âm thanh', async () => {
  const app = extension({active:true});
  const result = await app.message({type:'SEND_ACTIVE_TAB',mode:'call'});
  assert.equal(result.ok,false);
  assert.equal(app.pushes().length,0);
  assert.match(result.error,/cuộc gọi/i);
});

test('Bài X lưu để đọc sau không rời mạng nội bộ', async () => {
  const a = extension();
  await a.listeners.menu({menuItemId:'eddy-save', linkUrl:'https://x.com/vn/status/12345'},a.page);
  assert.ok(a.calls.every(c=>new URL(c.url).hostname === a.local.phoneIp));
  assert.equal(a.pushes()[0].body.mode,'save');
});

test('Đọc trạng thái, điều khiển đúng mã bài và giữ thông tin xác thực ở nền', async () => {
  const a = extension();
  const {data,ok} = await a.message({type:'DESK_STATUS'});
  assert.ok(ok); assert.equal(data.state,'playing');
  assert.ok(!JSON.stringify(data).includes(a.local.token));
  for (const action of ['pause','resume','replay','stop']) {
    assert.ok((await a.message({type:'CONTROL_READING',id:data.id,action})).ok);
    const c = a.calls.at(-1);
    assert.ok(c.url.endsWith('/push/control'));
    assert.deepEqual(c.body,{id:data.id,action});
    assert.equal(c.headers['X-Eddy-Token'],a.local.token);
  }
  assert.equal((await a.message({type:'CONTROL_READING',id:data.id,action:'something-else'})).ok,false);
});

test('Thẻ duyệt chỉ được nhận từ khung chính Muse, không nhận lệnh gửi bài từ trang', async () => {
  const a = extension();
  const msg = {type:'REQUEST_APPROVAL',pairId:'active-pair',id:require('node:crypto').randomUUID(),summary:'Đọc tệp báo cáo?'};
  const sender = {url:'https://muse.ai/chat',frameId:0,id:'extension',tab:a.page};
  for (const bad of [{url:'https://muse.ai.example.org/'},{frameId:1},{id:'other'}]) {
    await assert.rejects(a.message(msg,{...sender,...bad}));
  }
  await assert.rejects(a.message({type:'SEND_ACTIVE_TAB',mode:'call'},sender));
  assert.equal(a.calls.length,0);
  const res = await a.message(msg,sender);
  assert.equal(res.status,'approved');
  assert.equal(res.id,msg.id);
  assert.ok(!JSON.stringify(res).includes(a.local.token));
  assert.equal(a.calls.filter(c=>c.url.endsWith('/approval/request')).length,1);
});

test('Phản hồi điện thoại sai mã không được áp dụng', async () => {
  const a = extension({auth:false});
  const msg = {type:'REQUEST_APPROVAL',pairId:'active-pair',id:require('node:crypto').randomUUID(),summary:'Đọc tệp báo cáo?'};
  const res = await a.message(msg,{url:'https://muse.ai/chat',frameId:0,id:'extension',tab:a.page});
  assert.equal(res.status,'cancelled');
  assert.equal(a.calls.at(-1).body.id,msg.id);
});

test('Đọc sau chỉ tải tiêu đề khi mở, gửi mã và phiên bản khi nghe, không lấy trang hiện tại', async () => {
  const a = extension();
  await a.message({type:'DESK_STATUS'});
  assert.equal(a.calls.some(c => c.url.endsWith('/desk/saved')),false);
  const list = await a.message({type:'SAVED_TITLES'});
  assert.deepEqual(JSON.parse(JSON.stringify(list.items)),[{id:'pc_one',title:'Bài đã lưu',updated_at:53}]);
  const item = list.items[0];
  const res = await a.message({type:'PLAY_SAVED',savedId:item.id,updatedAt:item.updated_at,mode:'read'});
  assert.equal(res.ok, true);
  const body = a.pushes()[0].body;
  assert.equal(body.saved_id, 'pc_one');
  assert.equal(body.saved_at, 53);
  assert.equal(body.mode, 'read');
  assert.equal(body.url, undefined);
  assert.equal(body.content, undefined);
  assert.ok(body.id);
  await assert.rejects(a.message({type:'SAVED_TITLES'}, {tab:a.page}));
});

test('Không gửi khi địa chỉ chứa mật khẩu, mất thông tin đoạn chọn hoặc dùng bản điện thoại cũ', async () => {
  const a = extension();
  await a.listeners.menu({menuItemId:'eddy-read',linkUrl:'https://a:secret@example.org/bai'},a.page);
  await a.listeners.menu({menuItemId:'eddy-read',selectionText:'  '},a.page);
  assert.equal(a.pushes().length,0);
  const old = extension({api:1});
  await old.listeners.command('send-to-eddy-call');
  assert.equal(old.pushes().length,0);
});

test('Đoạn chọn không mang tiêu đề hay URL riêng của trang, kể cả trang có tham số', async () => {
  const a = extension({selection:'Đọc riêng dòng này.'});
  a.page.url = 'https://example.org/client?access=private';
  await a.listeners.command('send-to-eddy-call');
  const body = a.pushes()[0].body;
  assert.equal(body.url,'');
  assert.equal(body.title,'');
  assert.equal(body.selected,true);
});

test('Bài dài báo rõ phạm vi trước khi nghe, không cắt mất nửa ký tự Unicode', async () => {
  const selection = 'x'.repeat(6999) + '🎯 còn nữa';
  const a = extension({selection});
  const r = await a.message({type:'SEND_ACTIVE_TAB',mode:'full'});
  assert.equal(r.ok,false);
  assert.match(r.error,/7.000/);
  assert.equal(a.pushes().length,0);
  const part = await a.message({type:'SEND_ACTIVE_TAB',mode:'read'});
  assert.equal(part.ok,true);
  assert.equal(part.truncated,true);
  assert.equal(a.pushes()[0].body.content,'x'.repeat(6999));
});

test('Restore only the selected Muse conversation, forget on stop', async () => {
  const a = extension();
  const url = 'https://muse.ai/chat/synthetic-a';
  Object.assign(a.page, {url, status:'complete'});
  const monitor = command => a.message({type:'MONITOR_TAB',tabId:a.page.id,command,url});
  assert.equal((await monitor('remember')).data.remembered,true);
  assert.ok(!JSON.stringify(a.local).includes('synthetic-a'));
  await a.listeners.startup();
  assert.equal(a.listeners.injections.length,2);
  a.page.url += '-other';
  await a.listeners.startup();
  assert.equal(a.listeners.injections.length,2);
  a.page.url = url;
  assert.equal((await monitor('stop')).data.remembered,false);
  await a.listeners.startup();
  assert.equal(a.listeners.injections.length,3);
});

test('Remember after popup closes only with permission on the original tab', async () => {
  const a = extension();
  const url = 'https://muse.ai/chat/selected';
  Object.assign(a.page, {url, status:'complete'});
  const monitor = command => a.message({type:'MONITOR_TAB',tabId:a.page.id,command,url});
  const grant = () => a.listeners.permissionAdded({origins:['https://muse.ai/*']});
  a.listeners.granted = false;
  assert.equal((await monitor('prepare')).ok,true);
  await grant();
  assert.equal(a.listeners.injections,undefined);
  assert.ok(!JSON.stringify(a.local).includes('selected'));
  a.listeners.granted = true;
  a.page.url += '-other';
  await grant();
  assert.equal(a.listeners.injections,undefined);
  a.page.url = url;
  await grant();
  assert.equal(a.listeners.injections.length,1);
  assert.equal((await monitor('status')).data.remembered,true);
  await monitor('forget');
  a.listeners.granted = false;
  await monitor('prepare');
  await monitor('cancel');
  a.listeners.granted = true;
  await grant();
  assert.equal((await monitor('status')).data.remembered,false);
});

test('Link và việc gửi riêng, không đọc ô nhập hay trang cha, không lấy nội dung qua bên thứ ba', async () => {
  const a=extension({field:{tagName:'INPUT', type:'password',value:'không gửi'}});
  const link='https://x.com/test/status/123?foo=1&bar=2#hash';
  const msg={type:'SEND_ACTIVE_TAB',mode:'task',link,note:'Lập bảng so sánh'};
  const sent=await a.message(msg);
  assert.equal(sent.ok,true);
  assert.deepEqual(a.calls.map(c=>new URL(c.url).pathname),['/health','/push']);
  assert.deepEqual(a.pushes()[0].body,{mode:'task',url:link,note:msg.note,id:sent.data.id});
  await assert.rejects(a.message(msg,{tab:{id:12}}));
});
test('Dán link vào ô dặn thêm hoặc lưu khi mất mạng vẫn bỏ qua trang đang mở', async () => {
  const a=extension({field:{tagName:'TEXTAREA',selectionStart:0,selectionEnd:0}});
  const link='https://example.net/bai';
  const note='So sánh giá\n'+link;
  const kept=await a.message({type:'KEEP_ON_PC',note});
  assert.equal(a.calls.length,0);
  assert.equal(a.local.pcArticles[0].page.url,link);
  assert.ok(kept.ok);
  for (const mode of ['task','read','chat','save']) {
    assert.ok((await a.message({type:'SEND_ACTIVE_TAB',mode,note})).ok);
    const body=a.pushes().at(-1).body;
    assert.equal(body.url,link);
    assert.equal(body.note,'So sánh giá');
    assert.ok(!body.content && !body.title);
  }
});
test('Không giao nhầm khi thiếu link, link lỗi, có mật khẩu, quá giới hạn hoặc điện thoại chưa hỗ trợ', async () => {
  const send=(a,link,note='')=>a.message({type:'SEND_ACTIVE_TAB',mode:'task',link,note});
  const a=extension();
  for (const link of ['', 'ftp://example.net/', 'https://u:p@a.net', 'https://a.net/ x',
    'javascript:alert(1)','https://a.net/'+ 'x'.repeat(1024)]) assert.equal((await send(a,link)).ok,false);
  assert.equal((await send(a,'https://a.net','x'.repeat(401))).ok,false);
  assert.equal(a.calls.length,0);
  const old=extension({linkApi:0});
  assert.equal((await send(old,'https://a.net')).ok,false);
  assert.equal(old.pushes().length,0);
});
test('A batch preserves order, sends no page text and remembers only its receipt', async () => {
  const a=extension({field:{tagName:'INPUT',type:'password',value:'private'}});
  const urls=['https://a.test/x?foo=1&bar=2#fragment','https://b.test/2','https://c.test/3'];
  const msg={type:'SEND_ACTIVE_TAB',mode:'task',link:urls.join('\r\n'),note:'Tóm tắt'};
  const res=await a.message(msg);
  assert.equal(res.ok,true,res.error);
  assert.equal(a.pushes().length,1);
  const body=a.pushes()[0].body;
  assert.deepEqual(body,{mode:'task',urls,note:msg.note,id:res.data.id});
  assert.equal(a.local.lastWorkId,'link_'+body.id);
  assert.doesNotMatch(JSON.stringify(a.local), /fragment|Tóm tắt|private/);
  await a.message({type:'DESK_STATUS'});
  assert.equal(new URL(a.calls.at(-1).url).searchParams.get('work_id'),a.local.lastWorkId);
  const b=extension();
  assert.equal((await b.message({...msg,link:'',note:'Tóm tắt\n'+urls.join(' ')})).ok,true);
  assert.deepEqual(b.pushes()[0].body.urls,urls);
  assert.equal(b.pushes()[0].body.note,'Tóm tắt');
});
test('Invalid batches, duplicates, unsupported devices and wrong receipts never report success',async()=>{
  const send=(a,link,mode='task')=>a.message({type:'SEND_ACTIVE_TAB',mode,link});
  const a=extension(), ok='https://a.test/a', two=ok+'\nhttps://b.test/';
  for(const suffix of ['x','https://name:pass@b.test/',ok,'file:///temp','javascript:alert(1)']) {
    assert.equal((await send(a,ok+'\n'+suffix)).ok,false);
  }
  assert.equal((await send(a,Array.from({length:11},(_,i)=>ok+i).join('\n'))).ok,false);
  for (const mode of ['chat','full','save','call']) assert.equal((await send(a,two,mode)).ok,false);
  assert.equal(a.pushes().length,0);
  const old=extension({queueApi:0});
  assert.equal((await send(old,two)).ok,false);
  assert.equal(old.pushes().length,0);
  const bad=extension({badReceipt:true});
  assert.equal((await send(bad,two)).ok,false);
  assert.equal(bad.pushes().length,1);
  const lost=extension({failPost:true});
  assert.equal((await send(lost,two)).ok,false);
  assert.equal(lost.pushes().length,1);
  assert.equal(lost.local.lastWorkId,'link_'+lost.pushes()[0].body.id);
});
test('An explicit health rejection never becomes a deferred send', async()=>{
  const a=extension();
  a.listeners.denied=true;
  const res=await a.message({type:'SEND_ACTIVE_TAB',mode:'task',link:'https://a.test/a',note:''});
  assert.equal(res.ok,false);
  assert.equal((await a.message({type:'LINK_PENDING'})).pending.length,0);
  assert.equal(a.pushes().length,0);
});
test('Offline batches resume in order once across simultaneous alarm and startup', async()=>{
  const a=extension();
  a.listeners.offline=true;
  const send = link=>a.message({type:'SEND_ACTIVE_TAB', mode:'task',link,note:'Tóm tắt'});
  const two='https://a.test/a\nhttps://b.test/b';
  assert.equal((await send(two)).queuedHere,2);
  assert.equal((await send(two)).ok,false);
  assert.equal((await send('https://c.test/c')).queuedHere,1);
  assert.equal(a.listeners.scheduled.periodInMinutes,1);
  const pending=await a.message({type:'LINK_PENDING'});
  assert.equal(pending.pending.length,2);
  assert.doesNotMatch(JSON.stringify(pending),/Tóm tắt|https:|a{32}/);
  assert.equal(a.pushes().length,0);
  a.listeners.offline=false;
  await Promise.all([a.listeners.alarm(a.listeners.scheduled),a.listeners.startup()]);
  assert.equal(a.pushes().length,2);
  assert.deepEqual(a.pushes()[0].body.urls,two.split('\n'));
  assert.equal(a.pushes()[1].body.url,'https://c.test/c');
  assert.equal(a.local.linkOutbox.length,0);
  assert.equal(a.listeners.scheduled,null);
});
test('Lost offline receipt is reconciled with GET only, including after restart',async()=>{
  const a=extension({failPost:true});
  a.listeners.offline=true;
  await a.message({type:'SEND_ACTIVE_TAB',mode:'task',link:'https://a.test/a'});
  a.listeners.offline=false;
  await a.listeners.startup();
  await a.listeners.alarm(a.listeners.scheduled);
  assert.equal(a.pushes().length,1);
  assert.equal(a.local.linkOutbox[0].checking,true);
  const work='link_'+a.pushes()[0].body.id;
  a.listeners.receipt={ok:true,work_id:work,work_items:[{id:work}]};
  await a.listeners.startup();
  assert.equal(a.local.linkOutbox.length,0);
  assert.equal(a.pushes().length,1);
});
test('A different pairing cannot receive a held request and removing it sends nothing',async()=>{
  const a=extension();
  a.listeners.offline=true;
  await a.message({type:'SEND_ACTIVE_TAB',mode:'task',link:'https://a.test/a'});
  a.local.token='b'.repeat(32);
  a.listeners.offline=false;
  await a.listeners.startup();
  const {pending}=await a.message({type:'LINK_PENDING'});
  assert.match(pending[0].status,/Khác/);
  assert.ok((await a.message({type:'LINK_DROP',id:pending[0].id})).ok);
  assert.equal(a.local.linkOutbox.length,0);
  assert.equal(a.pushes().length,0);
});
test('Shared history replies are identified, read-only and unavailable to web pages',async()=>{
  const a=extension();
  const request={type:'LINK_HISTORY',id:'link_sample'};
  a.listeners.history={ok:true,id:request.id,result:'Chào anh'};
  assert.equal((await a.message(request)).result,'Chào anh');
  assert.equal((await a.message({...request,id:'link_wrong'})).ok,false);
  await assert.rejects(a.message(request,{tab:a.page}));
  assert.equal(a.pushes().length,0);
});
test('Replay and lookup never create another Muse turn or accept page commands',async()=>{
  const app=extension();
  for(const action of ['read_result','read_full','skip_audio','cancel_waiting','sync_result']) {
    const cmd={type:'LINK_CONTROL',action,id:'link_item_2'};
    await assert.rejects(app.message(cmd,{tab:app.page}));
    assert.ok((await app.message(cmd)).ok);
    assert.ok(app.calls.at(-1).url.endsWith('/push/control'));
    assert.deepEqual(app.calls.at(-1).body,{id:cmd.id,action});
  }
  assert.equal((await app.message({type:'LINK_CONTROL',action:'send',id:'link_item'})).ok,false);
  assert.equal(app.pushes().length,0);
});
test('Phím tắt chỉ nhận URL đã chọn, không tự lấy bản nháp', async () => {
  const link='https://example.org/test?id=1';
  const a=extension({field:{tagName:'TEXTAREA',value:link,selectionStart:0,selectionEnd:link.length}});
  await a.listeners.command('send-to-eddy-call');
  assert.equal(a.pushes()[0].body.url,link);
  assert.equal(a.pushes()[0].body.content,'');
});
test('Phản hồi kết quả bấm thẻ và nút tắt mic nhanh kiểm tra đúng nguồn và tham số', async () => {
  const app = extension();
  const id = '123e4567-e89b-12d3-a456-426614174000';
  await assert.rejects(app.message({type:'REPORT_APPROVAL_RESULT',pairId:'active-pair',id,applied:true},{id:'extension',tab:{id:1},frameId:0,url:'https://example.org/'}));
  const ack = await app.message({type:'REPORT_APPROVAL_RESULT',pairId:'active-pair',id,applied:true,detail:'Đã bấm'},{id:'extension',tab:{id:1},frameId:0,url:'https://muse.ai/t/1'});
  assert.equal(ack.ok,true);
  assert.ok(app.calls.at(-1).url.endsWith('/approval/result'));
  assert.deepEqual(app.calls.at(-1).body,{id,applied:true,detail:'Đã bấm'});
  await assert.rejects(app.message({type:'SET_MUTE',minutes:30},{tab:app.page}));
  assert.equal((await app.message({type:'SET_MUTE',minutes:30})).ok,true);
  assert.ok(app.calls.at(-1).url.endsWith('/desk/mute'));
  assert.deepEqual(app.calls.at(-1).body,{minutes:30});
  assert.equal((await app.message({type:'SET_MUTE',minutes:999})).ok,false);
});

test('Từ chối địa chỉ ngoài LAN, mã sai định dạng và trang giả mạo ngay trước khi lưu', async () => {
  const a = extension();
  delete a.local.phoneIp;
  delete a.local.token;
  delete a.local.pairId;
  const msg = {type:'SAVE_PAIRING', phoneIp:'172.16.1.4', token:'b'.repeat(32), shortcut:'save'};
  assert.equal((await a.message({type:'DESK_STATUS'})).ok,false);
  for (const phoneIp of ['example.org','8.8.8.8','127.0.0.1','172.15.1.1','172.32.0.1','10.0.0.256',
    '10.0.0.01','10.0.0.1:1234','10.0.0.1@example.org','10.0.0.1/path',['10.0.0.8']]) {
    assert.equal((await a.message({...msg,phoneIp})).ok,false);
  }
  assert.equal((await a.message({...msg,token:'not-a-lan-code'})).ok,false);
  for (const sender of [{}, {id:'extension',url:'https://muse.ai/'},
    {id:'other',url:'chrome-extension://extension/popup.html'}]) {
    await assert.rejects(a.message(msg,sender));
  }
  assert.equal(a.local.token,undefined);
  assert.equal(a.calls.length,0);
  assert.ok((await a.message(msg)).ok);
  const cfg = await a.message({type:'DESK_CONFIG'});
  assert.equal(cfg.token,undefined);
  assert.equal(cfg.phoneIp,msg.phoneIp);
  assert.equal(cfg.shortcut,'save');
  assert.equal(a.calls.length,0);
});

test('Chỉ gửi mã sau khi có quyền trên đúng IP và nhận dạng đúng điện thoại',async()=>{
  const a = extension();
  a.local.port=8000;
  a.listeners.granted=false;
  assert.equal((await a.message({type:'DESK_STATUS'})).ok,false);
  assert.equal(a.calls.length,0);
  assert.deepEqual([...a.listeners.check.origins],['http://'+a.local.phoneIp+'/*']);
  a.listeners.granted=true;
  a.listeners.device='Unknown';
  assert.equal((await a.message({type:'DESK_STATUS'})).ok,false);
  assert.equal(a.calls.length,1);
  assert.equal(a.calls[0].headers['X-Eddy-Token'],undefined);
  a.listeners.device='EddyDesk';
  assert.ok((await a.message({type:'DESK_STATUS'})).ok);
  assert.ok(a.calls.every(c=>new URL(c.url).origin==='http://'+a.local.phoneIp+':8788' &&
    c.redirect==='error' && c.credentials==='omit'));
  assert.equal(a.calls.at(-1).headers['X-Eddy-Token'],a.local.token);
});

test('Không dùng lại mã khi đổi IP. Quên điện thoại sẽ xóa hàng chờ và thu hồi quyền IP',async()=>{
  const a = extension();
  const prev=a.local.phoneIp;
  a.listeners.offline=true;
  await a.message({type:'SEND_ACTIVE_TAB',mode:'task',link:'https://example.org/test'});
  assert.equal(a.local.linkOutbox.length,1);
  for (const token of ['',a.local.token]) {
    assert.equal((await a.message({type:'SAVE_PAIRING',phoneIp:'10.0.0.1',token})).ok,false);
  }
  assert.equal(a.local.phoneIp,prev);
  assert.ok((await a.message({type:'FORGET_PAIRING'})).ok);
  assert.equal(a.local.token,undefined);
  assert.equal(a.local.phoneIp,undefined);
  assert.equal(a.local.linkOutbox,undefined);
  assert.equal(a.listeners.scheduled,null);
  assert.deepEqual([...a.listeners.revoke.origins],['http://'+prev+'/*']);
  a.listeners.offline=false;
  await a.listeners.startup();
  assert.equal(a.pushes().length,0);
});

test('Đường dẫn X không được chuyển qua máy chủ trung gian ở bất kỳ chế độ nào',async()=>{
  const a = extension();
  for (const mode of ['save','read','call','chat','full']) {
    const res = await a.message({type:'SEND_ACTIVE_TAB',mode,link:'https://x.com/example/status/1'});
    assert.ok(res.ok);
  }
  assert.ok(a.calls.every(c=>new URL(c.url).hostname===a.local.phoneIp));
});

test('Không tự chuyển duyệt hoặc tin đã nhớ từ máy cũ sang máy mới', async () => {
  const a=extension();
  const url='https://muse.ai/chat/old';
  Object.assign(a.page,{url,status:'complete'});
  const monitor=await a.message({type:'MONITOR_TAB',tabId:a.page.id,url,command:'remember'});
  assert.ok(monitor.data.remembered);
  const old=a.local.pairId;
  assert.ok((await a.message({type:'FORGET_PAIRING'})).ok);
  assert.ok((await a.message({type:'SAVE_PAIRING',phoneIp:'10.2.3.4',token:'c'.repeat(32),shortcut:'read'})).ok);
  assert.notEqual(a.local.pairId,old);
  await a.listeners.startup();
  assert.equal(a.listeners.injections.length,1);
  const sender={id:'extension',tab:a.page,frameId:0,url};
  for (const type of ['REQUEST_APPROVAL','REPORT_APPROVAL_RESULT','CANCEL_APPROVAL']) {
    const stale={type,id:require('node:crypto').randomUUID(),pairId:old,summary:'Test',applied:true};
    assert.equal((await a.message(stale,sender)).ok,false);
  }
  assert.equal(a.calls.length,0);
});
