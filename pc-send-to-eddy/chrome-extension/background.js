'use strict';

importScripts('approval.js', 'pairing.js');

const modes = {
  read: 'Nghe tóm tắt',
  full: 'Đọc nội dung',
  call: 'Nghe rồi mở mic',
  save: 'Lưu trên điện thoại, không phát tiếng',
  chat: 'Gửi vào chat Muse',
};
const maxText = 7000;
// Only extension pages and this worker need the pairing settings and local reading list.
const privateStorage = chrome.storage.local.setAccessLevel({accessLevel:'TRUSTED_CONTEXTS'})
  .then(() => true, () => false);

function limitText(value, size) {
  return value.slice(0, size).replace(/[\uD800-\uDBFF]$/, '');
}

chrome.runtime.onInstalled.addListener(() => {
  chrome.contextMenus.removeAll(() => {
    for (const [mode, title] of Object.entries(modes)) {
      chrome.contextMenus.create({id:'eddy-' + mode, title:'EddyDesk · ' + title, contexts:['page','selection','link']});
    }
  });
});

async function getConfig() {
  if (!await privateStorage) throw new Error('Chrome chưa mở được bộ nhớ riêng.');
  const saved = await chrome.storage.local.get(['phoneIp','token','pairId','shortcut','silentApproval']);
  return {
    phoneIp: saved.phoneIp || '',
    token: saved.token || '',
    pairId: saved.pairId || '',
    shortcut: Object.hasOwn(modes, saved.shortcut) ? saved.shortcut : 'read',
    silentApproval: Boolean(saved.silentApproval),
  };
}

async function savePairing({phoneIp, token, shortcut, silentApproval}) {
  const old = await getConfig();
  phonePermission(phoneIp);
  if (!token && phoneIp === old.phoneIp) token = old.token;
  checkCode(token);
  const changed = phoneIp !== old.phoneIp || token !== old.token;
  if (changed && old.phoneIp) throw new Error('Hãy quên kết nối cũ trước khi đổi IP hoặc mã LAN.');
  const pairId = old.pairId || crypto.randomUUID();
  await chrome.storage.local.set({phoneIp, token, pairId, shortcut, silentApproval:Boolean(silentApproval)});
  return {ok:true};
}

async function forgetPairing() {
  const {phoneIp} = await getConfig();
  for (const [tabId, entry] of approvals) cancelApproval(tabId,entry.id);
  await chrome.storage.session.remove('pendingWatch');
  const watched = Object.keys(await chrome.storage.local.get(null)).filter(key => key.startsWith('watch:'));
  await chrome.storage.local.remove(['phoneIp','token','pairId','lastWorkId','linkOutbox',...watched]);
  await chrome.alarms.clear(retryAlarm);
  if (lanAddress(phoneIp)) await chrome.permissions.remove(phonePermission(phoneIp));
  return {ok:true};
}

// Read-only checks can be retried. A timed-out POST may already have reached the phone.
async function request(url, {token, body, timeout = 4000} = {}) {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), timeout);
  try {
    const headers = {};
    if (token) headers['X-Eddy-Token'] = token;
    if (body) headers['Content-Type'] = 'application/json; charset=utf-8';
    const r = await fetch(url, {
      method:body ? 'POST' : 'GET', headers, body:body ? JSON.stringify(body) : undefined,
      signal:ctrl.signal, redirect:'error', cache:'no-store', credentials:'omit', referrerPolicy:'no-referrer',
    });
    const data = await r.json().catch(() => null);
    if (r.status === 401) throw new Error('Mã LAN không khớp. Quên kết nối cũ và nhập mã hiện tại từ điện thoại.');
    if (!r.ok || !data?.ok) throw Object.assign(new Error(data?.error || ('Điện thoại trả lỗi ' + r.status)),
      {rejected:r.status===409 && data?.ok===false && !data.error?.includes('chưa phản hồi')});
    return data;
  } catch (error) {
    if (error.name === 'AbortError' || error.name === 'TypeError') {
      const issue = new Error(body ? 'Chưa nhận xác nhận. Kiểm tra trên điện thoại trước khi gửi lại.' : 'Không liên lạc được với điện thoại.');
      issue.uncertain = Boolean(body);
      issue.offline = !body;
      throw issue;
    }
    throw error;
  } finally { clearTimeout(timer); }
}

async function connect() {
  const cfg = await getConfig();
  if (!cfg.phoneIp) throw new Error('Nhập IP và mã LAN trong mục Kết nối điện thoại.');
  checkCode(cfg.token);
  if (!await chrome.permissions.contains(phonePermission(cfg.phoneIp))) {
    throw new Error('Mở Kết nối điện thoại và bấm Lưu và kiểm tra để cấp quyền truy cập IP.');
  }
  const base = 'http://' + cfg.phoneIp + ':8788';
  let health;
  try { health = await request(base + '/health', {timeout:1800}); } catch (error) {
    if (!error.offline) throw error;
    throw Object.assign(new Error('Không thấy điện thoại. Kiểm tra Wi-Fi, địa chỉ IP và dịch vụ EddyDesk.'), {offline:true});
  }
  if (health.device !== 'EddyDesk' || health.push_api !== 2) throw new Error('Địa chỉ này không phải điện thoại đang chạy EddyDesk.');
  return {base, token:cfg.token, pairId:cfg.pairId, health};
}

function pageContent() {
  const el = document.activeElement;
  if (el?.tagName === 'INPUT' || el?.tagName === 'TEXTAREA') {
    if (el.type === 'password' || !Number.isInteger(el.selectionStart) || el.selectionEnd <= el.selectionStart) {
      return {error:'Dán link vào tiện ích EddyDesk hoặc bôi đen phần muốn gửi.'};
    }
    const content = el.value.slice(el.selectionStart, el.selectionEnd).trim();
    return content ? {content:content.slice(0,7001), selected:true} : {error:'Đoạn đã chọn đang trống.'};
  }
  const selection = String(window.getSelection() || '').trim();
  if (selection) return {content:selection.slice(0,7001), selected:true};
  if (el?.tagName === 'IFRAME' || el?.isContentEditable) {
    return {error:'Bôi đen đoạn muốn nghe, rồi bấm chuột phải và chọn EddyDesk.'};
  }
  let root = document.querySelector('article') || document.querySelector('main') || document.body;
  if (/(^|\.)(x|twitter)\.com$/i.test(location.hostname)) {
    const article = Array.from(document.querySelectorAll('article[data-testid="tweet"]'))
      .find(a => Array.from(a.querySelectorAll('a[href]')).some(link => link.pathname === location.pathname));
    // Never read an unrelated first post from a feed in place of the opened post.
    if (!article && !/\/status\/\d+/.test(location.pathname)) {
      return {error:'Mở riêng bài X hoặc bôi đen nội dung muốn nghe.'};
    }
    root = article;
  }
  return {content:(root?.innerText || '').replace(/\n{3,}/g,'\n\n').trim().slice(0,7001)};
}

async function extract(tab, info = {}, mode = 'read') {
  const link = typeof info.selectionText === 'string' ? '' : (info.linkUrl || '');
  let url = link || info.pageUrl || tab?.url || '';
  let title = link ? '' : (tab?.title || '');
  let content = link ? '' : (info.selectionText || '').trim();
  if (!link && typeof info.selectionText === 'string' && !content) throw new Error('Đoạn đã chọn đang trống.');
  let selected = Boolean(content);
  if (!link && !content && tab?.id) {
    let page;
    try {
      [page] = await chrome.scripting.executeScript({target:{tabId:tab.id},func:pageContent});
    } catch (_) {
      throw new Error('Không đọc được trang này. Thử bôi đen rồi gửi bằng chuột phải.');
    }
    if (!page?.result || page.result.error) throw new Error(page?.result?.error || 'Chưa đọc được nội dung trang.');
    content = page.result.content || '';
    selected = Boolean(page.result.selected);
  }
  if (selected && /^https?:\/\/\S+$/i.test(content)) {
    url = content;
    content = title = '';
    selected = false;
  }
  if (selected) {
    url = '';
    title = '';
  } else if (url) {
    validateLink(url);
  }
  if (!url && !content) throw new Error('Chưa có nội dung để gửi.');
  const truncated = content.length > maxText;
  if (truncated && (mode === 'save' || mode === 'full')) {
    throw new Error('Bài dài hơn 7.000 ký tự. Bôi đen đoạn cần đọc hoặc chọn Nghe tóm tắt.');
  }
  return {url, title:limitText(title,180), content:limitText(content,maxText), selected, truncated};
}

function validateLink(url) {
  let source;
  try { source = new URL(url); } catch (_) {}
  if (!source || !/^https?:\/\/[^/\\]/i.test(url) || /[\s\\\x00-\x1f\x7f]/.test(url) ||
      source.username || source.password || url.length > 1024) {
    throw new Error('Dùng link http:// hoặc https:// tối đa 1.024 ký tự, không chứa tài khoản hay mật khẩu.');
  }
}

// Explicit popup input takes precedence, including when Chrome cannot inspect the tab.
async function fromPopup({type, mode, link = '', note = ''}) {
  link = link.trim();
  note = note.trim();
  let urls = link ? link.split(/\s+/) : [];
  if (!urls.length) {
    urls = note.match(/(?:[a-z][a-z0-9+.-]*:\/\/|www\.)\S*/gi) || [];
    for (const url of urls) note = note.replace(url, '').trim();
  }
  if (urls.length > 10) throw new Error('Mỗi lượt tối đa 10 link. Chia thành nhóm nhỏ hơn nhé.');
  if (urls.length > 1 && (mode !== 'task' || type !== 'SEND_ACTIVE_TAB')) {
    throw new Error('Để đọc lần lượt nhiều link, chọn Giao việc cho Muse.');
  }
  for (const [i, url] of urls.entries()) {
    try { validateLink(url); }
    catch (e) { throw new Error('Link ' + (i+1) + ' không hợp lệ. ' + e.message); }
  }
  if (new Set(urls).size !== urls.length) throw new Error('Có link trùng. Bỏ link lặp rồi gửi cả danh sách.');
  link = urls[0] || '';
  if (note.length > 400) throw new Error('Yêu cầu tối đa 400 ký tự.');
  if (type === 'KEEP_ON_PC') {
    const page = link ? await extract(null, {linkUrl:link}, 'save') : await extract(await activeTab(), {}, 'save');
    return pcList(type, '', {...page, note});
  }
  if (mode === 'task') {
    if (!link) throw new Error('Dán link cần giao vào ô Link trước nhé.');
    // A sleeping worker may have missed a navigation. Reattach only already opted-in tabs.
    await restoreOpenPages().catch(()=>{});
    return submitLinks(urls, note);
  }
  return link ? sendTab(null, mode, note, {linkUrl:link}) : sendTab(await activeTab(), mode, note);
}

async function sendTab(tab, mode, note = '', info = {}) {
  if (!Object.hasOwn(modes, mode)) throw new Error('Chọn hình thức gửi.');
  const page = await extract(tab, info, mode);
  return pushArticle(mode, {...page, note:limitText(note.trim(),400)});
}

async function pushArticle(mode, page, id = crypto.randomUUID(), connection) {
  const {base, token, health} = connection || await connect();
  if (health.push_api !== 2 || (page.saved_id && health.saved_api !== 1)) {
    throw new Error('Cập nhật ứng dụng EddyDesk trên điện thoại để dùng chế độ này.');
  }
  if (mode === 'task' && health.link_task_api !== 1) {
    throw new Error('Cập nhật EddyDesk trên điện thoại để giao việc bằng link.');
  }
  if (page.urls && health.link_queue_api !== 1) {
    throw new Error('Cập nhật EddyDesk trên điện thoại trước khi gửi nhiều link.');
  }
  const mayWait = mode === 'task' && health.link_history_api === 1;
  if (!mayWait && !health.connected && mode !== 'save') throw new Error('Muse chưa kết nối. Bạn vẫn có thể lưu để đọc sau.');
  if (!mayWait && mode !== 'save' && health.call_active) throw new Error('Đang có cuộc gọi. Hãy lưu bài hoặc chờ cuộc gọi kết thúc.');
  const workId = 'link_' + id;
  // A direct send only stores the receipt. An ambiguous POST is never replayed.
  const remember = async () => {
    if (mode === 'task' && await privateStorage) await chrome.storage.local.set({lastWorkId:workId}).catch(()=>{});
  };
  let data;
  try { data = await request(base + '/push', {token, body:{...page, id, mode}}); }
  catch (err) {
    if (err.uncertain) await remember();
    throw err;
  }
  if (page.urls && (!Array.isArray(data.work_ids) || data.work_ids.length !== page.urls.length ||
      data.work_ids.some((key,i)=>key !== (i ? workId+'_'+(i+1) : workId)))) {
    throw new Error('Biên nhận không khớp danh sách. Kiểm tra Việc Muse trên điện thoại trước khi gửi lại.');
  }
  if (data.accepted !== true || data.id !== id ||
      (mode === 'task' && (data.mode !== 'task' || data.work_id !== 'link_' + id)) || (mode === 'save' && data.state !== 'saved')) {
    throw new Error('Điện thoại chưa xác nhận đúng bài. Kiểm tra trên điện thoại trước khi gửi lại.');
  }
  await remember();
  return {ok:true, data, truncated:Boolean(page.truncated)};
}

// Only a deliberate link task can enter the outbox. Saved pages never go through it.
const retryAlarm = 'eddy-link-delivery';
let outboxWrite = Promise.resolve();
function serializeLinks(fn) {
  const op = outboxWrite.then(fn);
  outboxWrite = op.catch(()=>{});
  return op;
}
async function outbox() {
  if (!await privateStorage) throw new Error('Chrome chưa mở được bộ nhớ riêng.');
  return (await chrome.storage.local.get('linkOutbox')).linkOutbox || [];
}
async function scheduleDelivery() {
  if (!await chrome.alarms.get(retryAlarm)) await chrome.alarms.create(retryAlarm,{periodInMinutes:1});
}
async function saveOutbox(items) {
  await chrome.storage.local.set({linkOutbox:items});
  if (!items.length) await chrome.alarms.clear(retryAlarm);
  else await scheduleDelivery();
}
function linkPage(urls,note) {
  return urls.length === 1 ? {url:urls[0],note} : {urls,note};
}
function submitLinks(urls,note) {
  return serializeLinks(async()=>{
    const items = await outbox();
    let connection;
    try { connection = await connect(); }
    catch (e) { if (!e.offline) throw e; }
    if (connection && !items.length) return pushArticle('task',linkPage(urls,note),crypto.randomUUID(),connection);
    const {token} = connection || await getConfig();
    const owner = await pageKey('offline:'+token);
    if (items.some(i=>i.owner !== owner)) throw new Error('Hàng chờ thuộc mã LAN khác. Kiểm tra trước khi gửi.');
    if (items.reduce((n,i)=>n+i.urls.length,0)+urls.length>20) throw new Error('Hàng chờ trên máy này tối đa 20 link.');
    if (items.some(i=>i.note===note && i.urls.some(url=>urls.includes(url)))) throw new Error('Link đã có trong hàng chờ trên máy này.');
    await saveOutbox([...items,{id:crypto.randomUUID(),owner,urls,note,at:Date.now()}]);
    if (connection) retryLinks().catch(()=>{});
    return {ok:true,queuedHere:urls.length};
  });
}
// After a possible delivery, only reconcile with GET. Never replay an ambiguous POST.
function retryLinks() {
  return serializeLinks(async()=>{
    const items = await outbox();
    if (!items.length) return {ok:true};
    const connection = await connect();
    const {base,token,health} = connection;
    const owner = await pageKey('offline:'+token);
    if (health.link_history_api !== 1) throw new Error('Cập nhật EddyDesk trên điện thoại.');
    await restoreOpenPages().catch(()=>{});
    while (items.length) {
      const entry = items[0];
      if (owner !== entry.owner) throw new Error('Mã LAN đã thay đổi. Hàng chờ vẫn giữ trên máy cũ.');
      if (entry.checking) {
        const work = 'link_'+entry.id;
        const data = await request(base+'/desk?work_id='+encodeURIComponent(work),{token});
        if (data.work_id !== work || data.work_items?.length !== entry.urls.length ||
            data.work_items.some((row,i)=>row.id !== (i ? work+'_'+(i+1) : work))) {
          throw new Error('Thiếu biên nhận. Xem Việc Muse trên điện thoại trước khi gửi lại.');
        }
        await chrome.storage.local.set({lastWorkId:work});
      } else {
        if (entry.error) throw new Error(entry.error);
        entry.checking = true;
        await saveOutbox(items);
        try { await pushArticle('task',linkPage(entry.urls,entry.note),entry.id,connection); }
        catch (err) {
          if (err.rejected) {
            entry.checking = false;
            if (!/Hàng chờ tối đa|chưa kết nối/i.test(err.message)) entry.error = err.message;
            await saveOutbox(items);
          }
          throw err;
        }
      }
      items.shift();
      await saveOutbox(items);
    }
    return {ok:true};
  });
}
async function pendingLinks() {
  const items = await outbox();
  const {token} = await getConfig();
  const owner = await pageKey('offline:'+token);
  return {ok:true,pending:items.map(i=>({id:i.id,count:i.urls.length,host:new URL(i.urls[0]).hostname,
    status:i.owner!==owner ? 'Khác mã LAN' : i.checking ? 'Cần kiểm tra biên nhận' : i.error || 'Chờ điện thoại',
    checking:!!i.checking}))};
}
function dropLinks(id) {
  return serializeLinks(async()=>{
    const items = await outbox();
    await saveOutbox(items.filter(i=>i.id!==id));
    return pendingLinks();
  });
}
if (chrome.alarms) {
  chrome.alarms.onAlarm.addListener(alarm=>{
    if (alarm.name===retryAlarm) return retryLinks().catch(()=>{});
  });
  outbox().then(items=>items.length && scheduleDelivery()).catch(()=>{});
}
async function linkHistory(id) {
  if (id && !/^link_[a-zA-Z0-9_.-]{1,76}$/.test(id)) throw new Error('Mã bài không hợp lệ.');
  const {base,token,health} = await connect();
  if (health.link_history_api!==1) throw new Error('Cập nhật EddyDesk trên điện thoại để xem lịch sử.');
  const data = await request(base+'/desk/links'+(id ? '?id='+encodeURIComponent(id) : ''),{token});
  if (id && data.id !== id) throw new Error('Điện thoại trả sai mã bài.');
  return id ? {ok:true,id,result:data.result} : {ok:true,history:data.items};
}

// A manual transfer always uses the same id, even if the first response got lost.
// Serializing writes also covers two popups open in different browser windows.
let pcWrites = Promise.resolve();
function pcList(command, id, page) {
  const operation = pcWrites.then(async () => {
    if (!await privateStorage) throw new Error('Không mở được vùng lưu riêng của tiện ích.');
    const {pcArticles = []} = await chrome.storage.local.get(['pcArticles']);
    let items = pcArticles;
    if (command === 'KEEP_ON_PC') {
      const same = items.find(e => e.page.url === page.url && e.page.content === page.content &&
        e.page.note === page.note && e.page.selected === page.selected);
      if (!same) {
        if (items.length >= 20) throw new Error('PC đang giữ 20 bài. Chuyển sang điện thoại hoặc bỏ bớt trước nhé.');
        items = [{id:crypto.randomUUID(), page}, ...items];
      }
    } else if (command === 'PC_REMOVE' || command === 'PC_TRANSFER') {
      const entry = items.find(e => e.id === id);
      if (!entry) throw new Error('Bài không còn trên PC. Mở lại danh sách nhé.');
      if (command === 'PC_TRANSFER') await pushArticle('save', entry.page, id);
      items = items.filter(e => e !== entry);
    }
    if (items !== pcArticles) await chrome.storage.local.set({pcArticles:items});
    return {ok:true, items:items.map(({id,page}) => ({
      id, title:limitText(page.title || page.content || new URL(page.url).hostname, 90),
    }))};
  });
  pcWrites = operation.catch(() => {});
  return operation;
}

async function savedTitles() {
  const {base, token, health} = await connect();
  if (health.saved_api !== 1) throw new Error('Cập nhật ứng dụng EddyDesk trên điện thoại để mở Đọc sau.');
  const {items} = await request(base + '/desk/saved', {token});
  if (!Array.isArray(items)) throw new Error('Chưa lấy được danh sách bài.');
  return {ok:true, items:items.map(({id,title,updated_at}) => ({id,title,updated_at}))};
}

async function playSaved({savedId, updatedAt, mode}) {
  if (!['read','full','call'].includes(mode) || !/^pc_[a-zA-Z0-9_.-]{1,72}$/.test(savedId) ||
      !Number.isSafeInteger(updatedAt) || updatedAt <= 0) {
    throw new Error('Chọn lại bài trong Đọc sau.');
  }
  return pushArticle(mode, {saved_id:savedId, saved_at:updatedAt});
}

async function deskStatus(workId) {
  const {base, token, health} = await connect();
  if (!workId && await privateStorage) workId = (await chrome.storage.local.get('lastWorkId')).lastWorkId;
  const suffix = workId ? '?work_id=' + encodeURIComponent(workId) : '';
  const data = await request(base + '/desk' + suffix, {token});
  return {ok:true, health, data};
}

async function workControl(id, action) {
  if (!/^link_[a-zA-Z0-9_.-]{1,76}$/.test(id) || !['cancel_waiting','read_result','read_full','skip_audio','sync_result'].includes(action)) {
    throw new Error('Việc hoặc thao tác không hợp lệ.');
  }
  const {base, token, health} = await connect();
  if (health.link_queue_api !== 1) throw new Error('Điện thoại chưa hỗ trợ hàng chờ.');
  const data = await request(base + '/push/control', {token, body:{id, action}});
  if (data.id !== id) throw new Error('Điện thoại chưa xác nhận đúng việc.');
  return {ok:true, data};
}

async function setMute(minutes) {
  if (!Number.isInteger(minutes) || minutes < 0 || minutes > 240) throw new Error('Thời gian tắt mic không hợp lệ.');
  const {base, token, health} = await connect();
  if (health.mute_api !== 1) throw new Error('Cập nhật EddyDesk trên điện thoại để dùng tắt mic nhanh.');
  const data = await request(base + '/desk/mute', {token, body:{minutes}});
  return {ok:true, data};
}

async function reportApprovalResult({id, pairId, applied, detail = ''}) {
  if (!/^[a-f0-9-]{36}$/i.test(id) || typeof applied !== 'boolean') return {ok:false};
  const {base, token, health, pairId:currentPair} = await connect();
  if (!pairId || currentPair !== pairId) return {ok:false};
  if (health.approval_ack_api !== 1) return {ok:true};
  await request(base + '/approval/result', {token, body:{
    id, applied, detail: limitText(String(detail || ''), 140),
  }});
  return {ok:true};
}

async function control(id, action) {
  if (!id || !['pause','resume','replay','stop'].includes(action)) throw new Error('Lệnh điều khiển không hợp lệ.');
  const {base, token} = await connect();
  return {ok:true, data:await request(base + '/push/control', {token, body:{id,action}})};
}

async function readingShortcut(command) {
  const {base, token, health} = await connect();
  const desk = await request(base + '/desk', {token});
  if (!desk.active || !desk.id || desk.mode === 'chat') throw new Error('Điện thoại chưa đọc bài nào.');
  const stop = command === 'stop-reading';
  if (!stop && (health.call_active || desk.approval_pending || !['playing','paused'].includes(desk.state))) {
    throw new Error('Chưa thể tạm dừng hoặc đọc tiếp. Mở EddyDesk để kiểm tra.');
  }
  const action = stop ? 'stop' : desk.state === 'paused' ? 'resume' : 'pause';
  const data = await request(base + '/push/control', {token, body:{id:desk.id, action}});
  if (data.id !== desk.id) throw new Error('Bài đã đổi. Mở EddyDesk để kiểm tra.');
  const icon = {stop:'■', resume:'▶', pause:'Ⅱ'}[action];
  badge(icon, data.label || 'Điện thoại đã nhận lệnh', '#1b6c8e');
  return {ok:true,data};
}

function museTab(url) {
  try { return /^https:\/\/(?:[a-z0-9-]+\.)*muse\.ai$/i.test(new URL(url).origin); } catch (_) { return false; }
}

// Remember only a fingerprint of an explicitly selected Muse URL. This
// includes the conversation path, query and hash, never a site-wide opt-in.
async function pageKey(url) {
  const bytes = new TextEncoder().encode(url);
  const digest = await crypto.subtle.digest('SHA-256', bytes);
  return 'watch:' + Array.from(new Uint8Array(digest), n => n.toString(16).padStart(2,'0')).join('');
}

async function injectMonitor(tab, command, pairId) {
  const [result] = await chrome.scripting.executeScript({
    target:{tabId:tab.id}, func:eddyApprovalTab, args:[command,tab.url,pairId],
  });
  return result.result;
}

// Chrome can dismiss the popup while it asks for host access. Keep only
// the fingerprint of that explicit click, scoped to this tab and session.
async function finishGrant() {
  const {pendingWatch} = await chrome.storage.session.get('pendingWatch');
  if (!pendingWatch || pendingWatch.until < Date.now() || pendingWatch.pairId !== (await getConfig()).pairId) return;
  const tab = await activeTab();
  if (tab.id !== pendingWatch.tabId || tab.incognito || !museTab(tab.url) ||
      await pageKey(tab.url) !== pendingWatch.key ||
      !await chrome.permissions.contains({origins:[new URL(tab.url).origin + '/*']})) return;
  const current = (await chrome.storage.session.get('pendingWatch')).pendingWatch;
  if (current?.until === pendingWatch.until && current.key === pendingWatch.key && current.tabId === tab.id) {
    await monitor(tab.id,'remember',tab.url);
  }
}
chrome.permissions.onAdded.addListener(grant => {
  if (grant.origins?.length) return finishGrant().catch(()=>{});
});

async function monitor(tabId, command, url, remember) {
  const tab = await activeTab();
  if (tab.id !== tabId || !museTab(tab.url) || tab.url !== url || tab.incognito ||
      !['start','stop','status','remember','forget','prepare','cancel'].includes(command) || !await privateStorage) {
    throw new Error('Mở đúng tab Muse để theo dõi yêu cầu.');
  }
  const {pairId} = await getConfig();
  if (!pairId) throw new Error('Ghép với điện thoại trước khi bật theo dõi.');
  const key = await pageKey(tab.url);
  if (command === 'prepare') {
    await chrome.storage.session.set({pendingWatch:{tabId,key,pairId,until:Date.now()+60000}});
    await finishGrant(); // Permission may have arrived before session.set completed.
    return {ok:true};
  }
  if (['stop','forget','remember','cancel'].includes(command)) {
    await chrome.storage.session.remove('pendingWatch');
    if (command === 'cancel') return {ok:true};
  }
  if (command === 'stop' || command === 'forget') {
    await chrome.storage.local.remove(key);
    cancelApproval(tabId, approvals.get(tabId)?.id);
    // Remove the monitor from other restored copies of exactly the same page.
    const copies = await chrome.tabs.query({url:new URL(url).origin + '/*'}).catch(()=>[]);
    await Promise.allSettled(copies.filter(t=>t.id !== tabId && t.url === url)
      .map(t=>injectMonitor(t,'stop',pairId)));
    command = 'stop';
  }
  if (command === 'remember' || (command === 'start' && remember)) {
    if (!await chrome.permissions.contains({origins:[new URL(url).origin + '/*']})) {
      throw new Error('Cần cho phép Chrome truy cập trang Muse này.');
    }
    await chrome.storage.local.set({[key]:pairId});
    command = 'start';
  }
  const data = await injectMonitor(tab,command,pairId);
  return {ok:true,data:{...data,remembered:(await chrome.storage.local.get(key))[key] === pairId}};
}

async function restoreMonitor(tab) {
  if (!tab?.id || tab.incognito || !museTab(tab.url) || tab.status !== 'complete' || !await privateStorage) return;
  const key = await pageKey(tab.url);
  const {pairId} = await getConfig();
  if (!pairId || (await chrome.storage.local.get(key))[key] !== pairId) return;
  if (!await chrome.permissions.contains({origins:[new URL(tab.url).origin + '/*']})) return;
  await injectMonitor(tab,'start',pairId);
}

async function restoreOpenPages() {
  const tabs = await chrome.tabs.query({url:'https://*.muse.ai/*'});
  await Promise.allSettled(tabs.map(restoreMonitor));
}
chrome.tabs.onUpdated.addListener((id, change, tab) => {
  if (change.status === 'loading') cancelApproval(id, approvals.get(id)?.id);
  if (change.status === 'complete' || change.url) restoreMonitor(tab).catch(()=>{});
});
chrome.runtime.onStartup.addListener(() => Promise.allSettled([restoreOpenPages(),retryLinks()]));
chrome.runtime.onInstalled.addListener(() => restoreOpenPages().catch(()=>{}));

// The site never gets the LAN token. No result is a decision until the phone returns this exact id.
const approvals = new Map();
function cancelApproval(tabId, id) {
  const entry = approvals.get(tabId);
  if (!entry || entry.id !== id) return {ok:true};
  entry.cancelled = true;
  approvals.delete(tabId);
  if (entry.phone) {
    request(entry.phone.base + '/approval/cancel', {token:entry.phone.token, body:{id}}).catch(() => {});
  }
  return {ok:true};
}
chrome.tabs.onRemoved.addListener(tabId => cancelApproval(tabId, approvals.get(tabId)?.id));

async function forwardApproval(tabId, {id, summary, domain, pairId}) {
  if (!/^[a-f0-9-]{36}$/i.test(id) || typeof summary !== 'string' || !summary.trim() || summary.length > 300) {
    throw new Error('Thẻ chưa đủ thông tin. Xử lý trực tiếp trong Muse.');
  }
  const prior = approvals.get(tabId);
  if (prior) cancelApproval(tabId, prior.id);
  const entry = {id};
  approvals.set(tabId, entry);
  try {
    let link;
    // Retry the configured phone only. Do not replay a POST after a lost response.
    for (const wait of [0, 1500, 4000]) {
      if (wait) await new Promise(resolve => setTimeout(resolve,wait));
      if (entry.cancelled) return {ok:true,id,status:'cancelled'};
      try { link = await connect(); break; } catch (err) {
        if (wait === 4000) throw err;
      }
    }
    const {base, token, health} = link;
    if (!pairId || link.pairId !== pairId || entry.cancelled) return {ok:true,id,status:'cancelled'};
    if (!health.approval_api || health.push_api !== 2) throw new Error('Cập nhật EddyDesk để duyệt trên điện thoại.');
    const {silentApproval = false} = await chrome.storage.local.get(['silentApproval']);
    const destructive = /(?:xóa|xoá|xoa|delete|remove|erase|destroy)/i.test(summary);
    if (entry.cancelled) return {ok:true,id,status:'cancelled'};
    entry.phone = {base,token};
    const site = typeof domain === 'string' && /^(?:[a-z0-9][a-z0-9-]*\.)+[a-z]{2,63}$/i.test(domain)
      && summary.toLowerCase().startsWith('cho phép ') &&
      summary.toLowerCase().includes(' chia sẻ thông tin với ' + domain.toLowerCase() + '?');
    const prompt = destructive ? 'Có yêu cầu xóa. Bạn kiểm tra trên điện thoại nhé.' :
      site ? 'Muse xin chia sẻ thông tin với ' + domain.replaceAll('.', ' chấm ') + '. Bạn kiểm tra tên miền trước khi duyệt một lần nhé.' :
      'Có thẻ Muse cần bạn duyệt trên điện thoại.';
    const until = Date.now() + 45000;
    let result = await request(base + '/approval/request', {token, body:{
      id, summary, destructive, silent:Boolean(silentApproval), timeout_ms:45000,
      prompt,
    }});
    if (entry.cancelled) {
      await request(base + '/approval/cancel',{token,body:{id}}).catch(() => {});
      return {ok:true,id,status:'cancelled'};
    }
    while (result.id === id && result.status === 'pending' && !entry.cancelled && Date.now() < until) {
      result = await request(base + '/approval/status?id=' + encodeURIComponent(id) + '&wait=10',
        {token, timeout:14000});
    }
    if (entry.cancelled || result.id !== id || Date.now() >= until || !['approved','denied'].includes(result.status)) {
      return {ok:true,id,status:'cancelled'};
    }
    if (approvals.get(tabId) === entry) approvals.delete(tabId);
    return {ok:true,id,status:result.status};
  } finally {
    if (approvals.get(tabId) === entry) cancelApproval(tabId,id);
  }
}

let badgeTimer;
function badge(label, hint, color) {
  clearTimeout(badgeTimer);
  chrome.action.setBadgeBackgroundColor({color});
  chrome.action.setBadgeText({text:label});
  chrome.action.setTitle({title:hint});
  badgeTimer = setTimeout(() => {
    chrome.action.setBadgeText({text:''});
    chrome.action.setTitle({title:chrome.runtime.getManifest().action.default_title});
  }, 4500);
}

async function run(fn) {
  try {
    const result = await fn();
    if (result.data?.accepted) {
      if (result.data.mode === 'task') badge('✓', 'Điện thoại đã nhận yêu cầu giao việc', '#13805b');
      else if (result.truncated) badge('7k', 'Đã gửi 7.000 ký tự đầu của bài.', '#9a6520');
      else badge('✓', result.data.state === 'saved' ? 'Đã lưu trên điện thoại' : 'Điện thoại đã nhận bài', '#13805b');
    }
    return result;
  } catch (error) {
    const message = String(error.message || 'Không kết nối được điện thoại');
    badge('!', message, '#b93e3e');
    return {ok:false, error:message};
  }
}

async function activeTab() {
  const [tab] = await chrome.tabs.query({active:true, currentWindow:true});
  if (!tab?.id) throw new Error('Không tìm thấy trang đang mở.');
  return tab;
}

chrome.contextMenus.onClicked.addListener((info, tab) => run(() =>
  sendTab(tab, String(info.menuItemId).replace(/^eddy-/,''), '', info)));
chrome.commands.onCommand.addListener(cmd => {
  if (cmd === 'send-to-eddy-call') return run(async () => sendTab(await activeTab(), (await getConfig()).shortcut));
  if (cmd === 'toggle-reading' || cmd === 'stop-reading') return run(() => readingShortcut(cmd));
});
chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  let fn;
  if (msg?.type === 'REQUEST_APPROVAL' || msg?.type === 'CANCEL_APPROVAL' || msg?.type === 'REPORT_APPROVAL_RESULT') {
    if (_sender.id !== chrome.runtime.id || !_sender.tab?.id || _sender.frameId !== 0 || !museTab(_sender.url)) return false;
    const tabId = _sender.tab.id;
    fn = async () => {
      // An injected script on an old tab must not transfer approvals to another pairing.
      if (!msg.pairId || (await getConfig()).pairId !== msg.pairId) return {ok:false};
      return msg.type === 'REQUEST_APPROVAL' ? forwardApproval(tabId,msg) :
        msg.type === 'REPORT_APPROVAL_RESULT' ? reportApprovalResult(msg) : cancelApproval(tabId,msg.id);
    };
  } else if (_sender.id !== chrome.runtime.id || _sender.tab ||
             _sender.url !== chrome.runtime.getURL('popup.html')) return false;
  else switch (msg?.type) {
    case 'SAVE_PAIRING': fn = () => serializeLinks(() => savePairing(msg)); break;
    case 'FORGET_PAIRING': fn = () => serializeLinks(forgetPairing); break;
    case 'DESK_CONFIG': fn = async () => {
      const {phoneIp,shortcut,silentApproval} = await getConfig();
      return {ok:true,phoneIp,shortcut,silentApproval};
    }; break;
    case 'MONITOR_TAB': fn = () => monitor(msg.tabId,msg.command,msg.url,msg.remember); break;
    case 'SEND_ACTIVE_TAB': case 'KEEP_ON_PC': fn = () => fromPopup(msg); break;
    case 'PC_LIST': case 'PC_REMOVE': case 'PC_TRANSFER': fn = () => pcList(msg.type, msg.id); break;
    case 'DESK_STATUS': fn = () => deskStatus(msg.workId); break;
    case 'SET_MUTE': fn = () => setMute(msg.minutes); break;
    case 'LINK_HISTORY': fn = () => linkHistory(msg.id); break;
    case 'LINK_PENDING': fn = pendingLinks; break;
    case 'LINK_DROP': fn = () => dropLinks(msg.id); break;
    case 'LINK_RETRY': fn = retryLinks; break;
    case 'SAVED_TITLES': fn = savedTitles; break;
    case 'PLAY_SAVED': fn = () => playSaved(msg); break;
    case 'LINK_CONTROL': fn = () => workControl(msg.id,msg.action); break;
    case 'CONTROL_READING': fn = () => control(msg.id, msg.action); break;
    default: return false;
  }
  run(fn).then(sendResponse);
  return true;
});
