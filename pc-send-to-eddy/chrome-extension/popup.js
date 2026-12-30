'use strict';

const $ = id => document.getElementById(id);
let commands = {};
let workId = '';
const modes = [...document.querySelectorAll('[data-mode]')];
let desk = {};
let health = {};
let busy = false;
let checking = false;
let generation = 0;
let museTabId, museUrl;
let monitoring = false;
let shelfRequest = 0;
let pcItems = [];
let connectionIssue = '';
let historyEpoch = 0;
let pendingHere = false;

function notice(message, error = false) {
  $('status').textContent = message;
  $('status').className = error ? 'error' : '';
}

function updateCount() {
  const value = $('link').value.trim();
  const n = value ? value.split(/\s+/).length : 0;
  $('linkCount').textContent = n + ' / 10';
  $('linkCount').className = n > 10 ? 'error' : '';
  document.querySelector('[data-mode=task]').textContent = !health.ok ? 'Giữ link và tự gửi khi điện thoại kết nối' :
    n > 1 ? 'Xếp hàng · ' + n + ' link' : 'Giao việc cho Muse';
}
$('link').addEventListener('input', updateCount);

function renderWork() {
  const box = $('workItems');
  const items = desk.work_id === workId && Array.isArray(desk.work_items) ? desk.work_items : [];
  const queued = desk.link_waiting || 0;
  $('workStatus').hidden = !workId && !queued;
  const label = desk.work_id === workId && desk.work_label || 'Chưa đồng bộ';
  $('workStatus').textContent = items.length ?
    'Đã đọc ' + items.filter(x=>['Đã đọc','Đã đọc tóm tắt'].includes(x.voice)).length + '/' + items.length + ' link' :
    workId ? label + ' · Xem Việc Muse trên điện thoại' : '';
  if (queued) $('workStatus').textContent += (workId ? ' · ' : '') + queued + ' chờ gửi trên điện thoại';
  box.hidden = !items.length;
  const key = JSON.stringify([items,busy]);
  if (box.dataset.key === key) return;
  box.dataset.key = key;
  const offset = box.scrollTop;
  box.replaceChildren();
  for (const item of items) {
    const row = document.createElement('div');
    const text = document.createElement('span');
    text.textContent = ['Bài ' + (item.position || 1), item.label, item.voice].filter(Boolean).join(' · ');
    text.className = item.voice?.startsWith('Đã đọc') ? 'done' : item.voice === 'Đang đọc' ? 'speaking' : '';
    row.append(text);
    if (item.waiting || item.can_read || item.can_sync) {
      const btn = document.createElement('button');
      btn.textContent = item.waiting ? 'Bỏ chờ' : item.can_read ? 'Nghe lại' : 'Tìm kết quả';
      btn.disabled = busy || item.in_queue && !item.waiting;
      btn.addEventListener('click', () => perform({type:'LINK_CONTROL',id:item.id,
        action:item.waiting ? 'cancel_waiting' : item.can_read ? 'read_result' : 'sync_result'}));
      row.append(btn);
    }
    box.append(row);
  }
  box.scrollTop = offset;
}

function smallButton(parent,label,click) {
  const button = document.createElement('button');
  button.textContent = label;
  button.addEventListener('click',click);
  parent.append(button);
  return button;
}

async function loadHistory() {
  const epoch = ++historyEpoch;
  const list = $('historyList');
  if (!$('history').open) { list.replaceChildren(); delete list.dataset.key; return; }
  const res = await send({type:'LINK_HISTORY'});
  if (epoch !== historyEpoch || !$('history').open) return;
  if (!res.ok || !res.history?.length) {
    list.textContent = res.error || 'Chưa có link trên điện thoại.';
    delete list.dataset.key;
    return;
  }
  const key = JSON.stringify(res.history);
  if (key === list.dataset.key) return;
  list.dataset.key = key;
  const offset = list.scrollTop;
  const old = new Map([...list.children].map(row=>[row.dataset.id,row]));
  const articles = res.history.map(item=>{
    const row = document.createElement('article');
    row.dataset.id = item.id;
    const title = document.createElement('strong');
    title.textContent = (item.position ? 'Bài '+item.position+' · ' : '') + item.title;
    const state = document.createElement('small');
    const date = new Date(item.at).toLocaleString('vi-VN',{day:'2-digit',month:'2-digit',hour:'2-digit',minute:'2-digit'});
    state.textContent = [date,item.label,item.voice].filter(Boolean).join(' · ');
    row.append(title,state);
    const control = (label,action)=>smallButton(row,label,()=>perform({type:'LINK_CONTROL',id:item.id,action}));
    if (item.can_read) {
      const copy = old.get(item.id)?.querySelector('p') || document.createElement('p');
      const show = smallButton(row,copy.textContent ? 'Thu gọn' : 'Xem kết quả',async()=>{
        if (copy.textContent) { copy.textContent=''; copy.hidden=true; show.textContent='Xem kết quả'; return; }
        show.disabled=true;
        const res=await send({type:'LINK_HISTORY',id:item.id});
        show.disabled=false;
        if (!res.ok) return notice(res.error,true);
        copy.textContent=res.result || 'Chưa có nội dung.';
        copy.hidden=false;
        show.textContent='Thu gọn';
      });
      if (!item.in_queue) {
        control('Nghe lại','read_result');
        control('Đọc đủ','read_full');
      }
      copy.hidden=!copy.textContent;
      row.append(copy);
    } else if (item.can_sync) control('Tìm kết quả','sync_result');
    if (item.waiting) control('Bỏ chờ','cancel_waiting');
    if (item.in_queue && !item.skipped) control('Bỏ lượt đọc','skip_audio');
    return row;
  });
  list.replaceChildren(...articles);
  list.scrollTop=offset;
}
$('history').addEventListener('toggle',loadHistory);

async function pendingStatus() {
  const data = await send({type:'LINK_PENDING'});
  if (!data.ok || !Array.isArray(data.pending)) return;
  const box = $('pendingItems');
  const key = JSON.stringify(data.pending);
  if (box.dataset.key===key) return;
  box.dataset.key=key;
  if (pendingHere && !data.pending.length) {
    workId = '';
    if ($('status').textContent.startsWith('Đã giữ ') && $('status').textContent.includes('Chrome tự gửi')) notice('');
  }
  pendingHere = data.pending.length>0;
  $('outbox').hidden = !pendingHere;
  box.replaceChildren();
  for (const item of data.pending) {
    const row=document.createElement('div');
    const label=document.createElement('span');
    label.textContent=item.count+' link · '+item.host+' · '+item.status;
    row.append(label);
    smallButton(row,'Bỏ',()=>{
      if (confirm('Bỏ nhóm này trên máy tính? Việc đã tới điện thoại vẫn được giữ.'))
        perform({type:'LINK_DROP',id:item.id});
    });
    box.append(row);
  }
}
$('retryLinks').addEventListener('click',()=>perform({type:'LINK_RETRY'}));

function render() {
  const online = Boolean(health.ok);
  const connected = online && health.connected;
  const pending = desk.approval_pending;
  const blocked = busy || desk.active || health.call_active || pending;
  $('health').className = connected ? 'ok' : 'error';
  $('health').textContent = !online ? 'Mất kết nối' : !connected ? 'Chưa nối Muse' :
    health.call_active ? 'Đang gọi' : pending ? 'Chờ bạn duyệt' : 'Đã kết nối';
  $('player').hidden = !desk.id || !online;
  $('playingTitle').textContent = desk.error || desk.title || '';
  $('state').textContent = desk.label || '';
  $('deviceLine').textContent = ['Android', desk.work_running && desk.work_running + ' đang làm',
    desk.work_unknown && desk.work_unknown + ' chưa đồng bộ', desk.open_tasks && desk.open_tasks + ' ghi chú',
    desk.new_notices && desk.new_notices + ' tin mới'].filter(Boolean).join(' · ');
  $('deviceLine').className = desk.new_notices ? 'fresh' : '';
  $('shelf').hidden = !online || health.saved_api !== 1;
  $('history').hidden = !online || health.link_history_api !== 1;
  if ($('history').hidden) $('history').open=false;
  $('retryLinks').disabled = busy;
  $('keepPc').hidden = online;
  $('keepPc').disabled = busy;
  $('link').disabled = $('note').disabled = busy;
  updateCount();
  renderWork();
  $('pcShelf').hidden = !pcItems.length;
  $('pcCount').textContent = '· ' + pcItems.length;
  for (const button of $('pcItems').querySelectorAll('button')) {
    button.disabled = busy || (button.className === 'transfer' && (!online || health.push_api !== 2));
  }
  $('savedCount').textContent = '· ' + (desk.saved_count || 0) + ' bài';
  for (const item of $('shelfItems').querySelectorAll('button')) item.disabled = blocked || !connected;
  $('controls').hidden = !desk.active || desk.mode === 'chat';
  $('pause').textContent = desk.state === 'paused' ? 'Đọc tiếp' : 'Tạm dừng';
  $('pause').disabled = $('replay').disabled = busy || pending || !['playing','paused'].includes(desk.state);
  $('stop').disabled = busy;
  const quietReason = ['Im lặng','Tập trung'].includes(desk.report_mode) ? desk.report_mode :
    desk.focus ? 'Tập trung' : desk.quiet ? 'Giờ yên tĩnh' : '';
  const muted = Boolean(desk.muted);
  const muteLeft = muted && desk.mute_until ? Math.max(1, Math.ceil((desk.mute_until - Date.now()) / 60000)) : 0;
  $('muteBar').hidden = !online || health.mute_api !== 1;
  $('mute30').hidden = $('mute60').hidden = muted;
  $('unmuteBtn').hidden = !muted;
  if (muted) $('unmuteBtn').textContent = muteLeft ? 'Bật lại mic (còn ' + muteLeft + 'p)' : 'Bật lại mic';
  $('mute30').disabled = $('mute60').disabled = $('unmuteBtn').disabled = busy;
  const queuedLabel = desk.approval_queued ? ' (+' + desk.approval_queued + ' thẻ chờ)' : '';
  const hint = !online ? connectionIssue : pending ? 'Có yêu cầu cần xác nhận trên điện thoại' + queuedLabel + '.' :
    !connected && health.link_history_api===1 ? 'Điện thoại sẽ giữ link đến khi Muse kết nối lại.' :
    health.call_active ? 'Đang trong cuộc gọi. Bạn có thể lưu bài để đọc sau.' :
    connected && quietReason ? quietReason + ' · điện thoại nhận việc nhưng không tự đọc kết quả link.' :
    connected && desk.wake_reason ? desk.wake_reason : '';
  $('hint').hidden = !hint;
  $('hint').textContent = hint;
  for (const button of modes) {
    if (button.dataset.mode==='task' && (!online || health.link_history_api===1)) {
      button.disabled=busy;
      continue;
    }
    const mayQueue = button.dataset.mode === 'task' && health.link_queue_api === 1 && !health.call_active;
    button.disabled = !online || (button.dataset.mode === 'save' ? busy : (mayQueue ? busy : blocked) || !connected);
  }
}

async function send(message) {
  try { return await chrome.runtime.sendMessage(message) || {ok:false, error:'Hãy tải lại tiện ích EddyDesk.'}; }
  catch (_) { return {ok:false, error:'Mất kết nối với tiện ích. Đóng rồi mở lại.'}; }
}

async function refresh() {
  if (checking || busy || document.hidden) return;
  checking = true;
  const version = generation;
  const res = await send({type:'DESK_STATUS',workId});
  checking = false;
  if (version !== generation) return;
  const wasOffline = !health.ok;
  health = res.health || {};
  desk = res.data || {};
  if (desk.work_id) workId = desk.work_id;
  connectionIssue = res.ok ? '' : res.error;
  if (!res.ok && !wasOffline) {
    $('shelf').open = false;
    $('shelfItems').replaceChildren();
  }
  render();
  await pendingStatus();
  if (wasOffline && health.ok && pendingHere) send({type:'LINK_RETRY'});
  if ($('history').open) await loadHistory();
}

async function perform(message) {
  if (busy) return;
  busy = true;
  generation++;
  render();
  notice('Đang gửi…');
  const res = await send(message);
  if (!res.ok) {
    if (message.mode === 'task') workId = '';
    notice(res.error, true);
  }
  else if (res.queuedHere) {
    $('link').value = $('note').value = '';
    notice('Đã giữ '+res.queuedHere+' link trên máy này. Chrome tự gửi khi điện thoại kết nối.');
  }
  else if (message.type === 'LINK_DROP' || message.type === 'LINK_RETRY') {
    notice(message.type === 'LINK_DROP' ? 'Đã bỏ nhóm trên máy này.' : 'Đã kiểm tra hàng chờ.');
    workId = '';
  }
  else if (message.type === 'SET_MUTE') {
    desk = {...desk, ...res.data};
    notice(message.minutes ? 'Đã tắt mic & báo chủ động trên điện thoại trong ' + message.minutes + ' phút.' : 'Đã bật lại mic.');
  }
  else if (message.type === 'LINK_CONTROL') {
    notice(message.action === 'cancel_waiting' ? 'Đã bỏ link chưa gửi.' :
      message.action === 'skip_audio' ? 'Đã bỏ lượt đọc. Muse vẫn xử lý việc.' :
      message.action === 'sync_result' ? 'Đang kiểm tra Chat, không giao lại việc.' : 'Đã yêu cầu đọc lại kết quả trên điện thoại.');
  }
  else if (res.items) {
    showPcList(res.items);
    if (message.type === 'KEEP_ON_PC') {
      $('link').value = $('note').value = '';
      $('pcShelf').open = true;
      notice('Đã giữ bài trên PC. Bài chỉ chuyển khi bạn bấm Chuyển.');
    } else if (message.type === 'PC_TRANSFER') {
      notice('Đã chuyển vào Đọc sau trên điện thoại.');
      if ($('shelf').open) loadShelf();
    } else notice('Đã bỏ bài trên PC.');
  }
  else if (message.mode === 'task') {
    delete desk.work_items;
    workId = res.data.work_id;
    desk.work_id = workId;
    desk.work_label = res.data.work_label;
    $('link').value = $('note').value = '';
    notice('');
  }
  else if (message.type === 'SEND_ACTIVE_TAB' || message.type === 'PLAY_SAVED') {
    const saved = res.data.state === 'saved';
    notice(saved ? 'Đã lưu trong Đọc sau trên điện thoại.' : res.truncated ?
      'Bài dài. Đã gửi 7.000 ký tự đầu để tóm tắt.' : 'Điện thoại đã nhận bài.');
    if (!saved) desk = {...desk, ...res.data};
    if (message.type === 'SEND_ACTIVE_TAB') $('link').value = $('note').value = '';
    if (saved && $('shelf').open) loadShelf();
    if (message.type === 'PLAY_SAVED') $('shelf').open = false;
  } else {
    desk = {...desk, ...res.data};
    notice('');
  }
  busy = false;
  render();
  await refresh();
}

function showPcList(items) {
  pcItems = items;
  const box = $('pcItems');
  box.replaceChildren();
  for (const item of items) {
    const row = document.createElement('div');
    const title = document.createElement('span');
    title.textContent = item.title;
    const move = document.createElement('button');
    move.textContent = 'Chuyển';
    move.className = 'transfer';
    move.title = 'Chuyển sang Đọc sau trên điện thoại, không mở mic';
    move.addEventListener('click', () => perform({type:'PC_TRANSFER', id:item.id}));
    const remove = document.createElement('button');
    remove.textContent = 'Bỏ';
    remove.title = 'Bỏ bài khỏi PC';
    remove.addEventListener('click', () => {
      if (window.confirm('Bỏ bài này khỏi PC?')) perform({type:'PC_REMOVE', id:item.id});
    });
    row.append(title, move, remove);
    box.appendChild(row);
  }
}

function compose(type, mode) {
  return perform({type, mode, link:$('link').value.trim(), note:$('note').value.trim()});
}

$('keepPc').addEventListener('click', () => compose('KEEP_ON_PC'));

async function loadShelf() {
  const serial = ++shelfRequest;
  const box = $('shelfItems');
  box.textContent = 'Đang lấy danh sách…';
  const res = await send({type:'SAVED_TITLES'});
  if (serial !== shelfRequest || !$('shelf').open) return;
  if (!res.ok) { box.textContent = res.error; return; }
  box.textContent = res.items.length ? '' : 'Chưa có bài lưu.';
  for (const item of res.items) {
    const button = document.createElement('button');
    button.textContent = '▶  ' + item.title;
    button.addEventListener('click', () => perform({
      type:'PLAY_SAVED', savedId:item.id, updatedAt:item.updated_at, mode:$('shelfMode').value,
    }));
    box.appendChild(button);
  }
  render();
}

$('shelf').addEventListener('toggle', () => {
  if ($('shelf').open) loadShelf();
  else { ++shelfRequest; $('shelfItems').replaceChildren(); }
});

for (const button of modes) button.addEventListener('click', () =>
  compose('SEND_ACTIVE_TAB', button.dataset.mode));
$('mute30').addEventListener('click', () => perform({type:'SET_MUTE', minutes:30}));
$('mute60').addEventListener('click', () => perform({type:'SET_MUTE', minutes:60}));
$('unmuteBtn').addEventListener('click', () => perform({type:'SET_MUTE', minutes:0}));
for (const id of ['pause','replay','stop']) $(id).addEventListener('click', () =>
  perform({type:'CONTROL_READING', id:desk.id, action:id === 'pause' && desk.state === 'paused' ? 'resume' : id}));

function showPairing(message, error = false) {
  $('pairStatus').textContent = message;
  $('pairStatus').className = error ? 'error' : '';
}

function showPhone(ip) {
  $('phoneIp').value = ip;
  $('phoneIp').readOnly = $('token').disabled = Boolean(ip);
  $('token').placeholder = ip ? 'Đã lưu trên máy này' : '32 ký tự, không dùng SDK Token';
  $('token').value = '';
  $('settings').open = !ip;
  $('forget').hidden = !ip;
  $('deskPanel').hidden = !ip;
}

function preferences() {
  return {shortcut:$('shortcut').value, silentApproval:$('silentApproval').checked};
}

$('btnSave').addEventListener('click', async () => {
  const phoneIp = $('phoneIp').value.trim();
  const token = $('token').value.trim().toLowerCase();
  try {
    const permission = phonePermission(phoneIp);
    if (!$('token').disabled) checkCode(token);
    $('btnSave').disabled = true;
    // Chrome may dismiss the popup to ask for access. The worker stores the
    // explicit pairing, but never contacts this IP without the permission.
    const saving = send({type:'SAVE_PAIRING',phoneIp,token,...preferences()});
    const granted = await chrome.permissions.request(permission).catch(() => false);
    const result = await saving;
    if (!result.ok) return showPairing(result.error,true);
    const firstPair = !$('token').disabled;
    showPhone(phoneIp);
    if (firstPair) await startDesk();
    if (!granted && !await chrome.permissions.contains(permission)) {
      $('settings').open = true;
      return showPairing('Chưa có quyền truy cập IP. Bấm Lưu và kiểm tra để cấp lại.',true);
    }
    showPairing('');
    if (firstPair) return;
    generation++;
    await refresh();
  } catch (error) { showPairing(error.message,true); }
  finally { $('btnSave').disabled = false; }
});

$('savePrefs').addEventListener('click', async () => {
  const result = await send({type:'SAVE_PAIRING',phoneIp:$('phoneIp').value,...preferences()});
  if (!result.ok) return notice(result.error,true);
  shortcutLabel();
  notice('Đã lưu tùy chọn.');
});

$('forget').addEventListener('click', async () => {
  if (!confirm('Xóa mã LAN và mọi link chờ gửi trên máy này? Bài đã lưu trên PC vẫn được giữ.')) return;
  const result = await send({type:'FORGET_PAIRING'});
  if (!result.ok) return showPairing(result.error,true);
  location.reload();
});

function shortcutLabel() {
  const key = commands['send-to-eddy-call'];
  $('shortcutHint').textContent = key ? key + ' · ' + $('shortcut').selectedOptions[0].textContent : 'Chưa gán phím gửi';
  $('shortcuts').textContent = [
    'Gửi nhanh · ' + (key || 'Chưa gán'),
    'Tạm dừng / đọc tiếp · ' + (commands['toggle-reading'] || 'Chưa gán'),
    'Dừng hẳn · ' + (commands['stop-reading'] || 'Chưa gán'),
  ].join('\n');
  $('pause').title = commands['toggle-reading'] || '';
  $('stop').title = commands['stop-reading'] || '';
}
$('editShortcuts').addEventListener('click', () => chrome.tabs.create({url:'chrome://extensions/shortcuts'}));

async function setMonitor(command) {
  $('monitor').disabled = true;
  const response = await send({type:'MONITOR_TAB',tabId:museTabId,command,url:museUrl});
  $('monitor').disabled = false;
  if (!response.ok) return notice(response.error,true);
  monitoring = response.data.enabled;
  $('rememberMuse').checked = Boolean(response.data.remembered);
  $('monitor').textContent = monitoring ? 'Tắt duyệt trên điện thoại cho tab này' : 'Duyệt thẻ của tab này trên điện thoại';
  $('monitorStatus').textContent = monitoring ?
    response.data.message + (response.data.remembered ? ' Tự nối lại đúng trang này.' : ' Tự tắt khi tải lại trang.') :
    'Chỉ áp dụng thẻ có nút cho phép một lần và từ chối. Bạn tự bấm từng quyết định.';
}
$('rememberMuse').addEventListener('change', async () => {
  if (!$('rememberMuse').checked) return setMonitor('forget');
  // Keep request() in the original click gesture, even on a slow worker.
  const grant = command => send({type:'MONITOR_TAB',tabId:museTabId,command,url:museUrl});
  const prepared = grant('prepare');
  try {
    if (await chrome.permissions.request({origins:[new URL(museUrl).origin + '/*']})) {
      await prepared;
      return await setMonitor('remember');
    }
  } catch (_) {}
  await prepared;
  await grant('cancel');
  $('rememberMuse').checked = false;
  notice('Chưa cấp quyền. Bạn vẫn có thể bật riêng cho tab đang mở.', true);
});
$('monitor').addEventListener('click', () => setMonitor(monitoring ? 'stop' : 'start'));
async function init() {
  for (const button of modes) button.disabled = true;
  const all = await chrome.commands.getAll();
  commands = Object.fromEntries(all.map(c => [c.name,c.shortcut]));
  const cfg = await send({type:'DESK_CONFIG'});
  if (!cfg.ok) {
    $('settings').open = true;
    $('health').textContent = 'Lỗi tiện ích';
    return showPairing(cfg.error || 'Thử tải lại tiện ích trong Chrome.', true);
  }
  $('silentApproval').checked = Boolean(cfg.silentApproval);
  $('shortcut').value = cfg.shortcut;
  showPhone(cfg.phoneIp);
  shortcutLabel();
  if (!cfg.phoneIp) {
    $('health').textContent = 'Chưa ghép';
    return;
  }
  await startDesk();
}

async function startDesk() {
  const [tab] = await chrome.tabs.query({active:true,currentWindow:true});
  $('tabTitle').textContent = tab?.title || tab?.url || 'Chưa có trang';
  if (/^https:\/\/(?:[a-z0-9-]+\.)*muse\.ai\//i.test(tab?.url || '')) {
    museTabId = tab.id;
    museUrl = tab.url;
    $('approval').hidden = false;
    await setMonitor('status');
  }
  const local = await send({type:'PC_LIST'});
  if (local.ok) showPcList(local.items);
  await refresh();
  setInterval(refresh, 2200);
}
init();
