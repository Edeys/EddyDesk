'use strict';

// Bind to the document checked by the worker, even when navigation races injection.
function eddyApprovalTab(command, expectedUrl, pairId) {
  if (expectedUrl && location.href !== expectedUrl) return {enabled:false};
  if (!/^https:\/\/(?:[a-z0-9-]+\.)*muse\.ai$/i.test(location.origin)) return {enabled:false};
  const key = '__eddyDeskMonitorV1';
  let existing = globalThis[key];
  if (existing && existing.pairId !== pairId) {
    existing.stop();
    existing = null;
  }
  if (command === 'status') return existing?.status() || {enabled:false};
  if (command === 'stop') {
    existing?.stop();
    return {enabled:false};
  }
  if (command !== 'start' || existing) return existing?.status() || {enabled:false};

  const root = location.href;
  const allow = /^(allow once|allow this time|approve once|cho phép (một lần|1 lần|lần này)|duyệt một lần|phê duyệt lần này)$/i;
  const deny = /^(deny|reject|decline|từ chối|không cho phép)$/i;
  const clean = v => String(v || '').replace(/\s+/g, ' ').trim();
  const attr = (el,k) => el.getAttribute(k) || '';
  const visible = el => {
    if (!el.isConnected || !el.getClientRects().length || el.closest('[inert], [hidden], [aria-hidden="true"]')) return false;
    const style = getComputedStyle(el);
    return style.display !== 'none' && style.visibility === 'visible' && Number(style.opacity) > 0;
  };
  let pending = null, timer, enabled = true, message = 'Đang chờ thẻ trên tab này.';
  const handled = new WeakSet();
  const status = () => ({enabled, message, pending:!!pending});

  // Keep the complete text for identity and risk checks. Only the known site-wide
  // tooltip and button labels are omitted from the one-time decision on the phone.
  function siteShare(text, buttons, yes, no) {
    const extra = buttons.find(b => b !== yes && b !== no);
    if (!extra || !/^luôn cho phép trang web này$/i.test(clean(extra.innerText))) return null;
    const question = /^(Cho phép [\p{L}\p{M}\p{N} ._-]{1,32} chia sẻ thông tin với ((?:[a-z0-9][a-z0-9-]*\.)+[a-z]{2,63})\?)/iu.exec(text);
    if (!question || question[2].length > 120) return null;
    const domain = question[2];
    let detail = text.slice(question[0].length).trim();
    const hint = /^["“]Luôn cho phép["”] áp dụng cho (\S+) và tất cả các miền phụ kèm theo, chứ không chỉ trang này\.\s*/i.exec(detail);
    if (hint && hint[1] !== domain) return null;
    if (hint) detail = detail.slice(hint[0].length);
    for (const button of [...buttons].reverse()) {
      const label = clean(button.innerText);
      if (!detail.endsWith(label)) return null;
      detail = detail.slice(0, -label.length).trim();
    }
    if (!detail || /luôn cho phép|always allow|cho phép tất cả/i.test(detail)) return null;
    const summary = question[0] + ' ' + detail;
    return summary.length <= 300 ? {domain, summary} : null;
  }

  function inspect() {
    if (location.href !== root) return null;
    const cards = [...document.querySelectorAll('[data-testid="hatch-inline-approval-card"]')].filter(visible);
    if (cards.length !== 1) return null;
    const card = cards[0];
    if (card.querySelectorAll('[role="button"][aria-expanded]').length > 1 ||
        card.querySelector('[aria-haspopup="menu"], [data-maa-purchase="1"]') ||
        attr(card, 'data-hatch-background-approval-surface') === 'true' ||
        !['', 'clean'].includes(attr(card, 'data-maa-state')) ||
        !['', '0', 'false'].includes(attr(card, 'data-maa-purchase'))) return null;
    let summary = clean(card.innerText);
    const policy = attr(card, 'data-maa-policy');
    if (!summary || summary.length > 650 || /[\u202a-\u202e\u2066-\u2069]/.test(summary) ||
        /(?:payment|purchase|checkout|credit card|chuyển tiền|thanh toán|mua hàng|đặt hàng|pay now)/i.test(policy + ' ' + summary)) return null;
    const buttons = [...card.querySelectorAll('button, [role="button"]')].filter(el =>
      !el.hasAttribute('aria-expanded') && visible(el));
    if (![2,3].includes(buttons.length) || buttons.some(el => el.disabled || attr(el,'aria-disabled') === 'true')) return null;
    const yes = buttons.find(el => allow.test(clean(el.innerText)));
    const no = buttons.find(el => deny.test(clean(el.innerText)));
    if (!yes || !no || attr(yes,'data-maa-scope') ||
        !['', 'allow_once'].includes(attr(yes,'data-maa-option-kind')) ||
        !['', 'allow_once'].includes(attr(yes,'data-maa-label-kind')) ||
        !['', 'deny'].includes(attr(no,'data-maa-option-kind')) ||
        (attr(yes,'aria-label') && !allow.test(clean(attr(yes,'aria-label')))) ||
        (attr(no,'aria-label') && !deny.test(clean(attr(no,'aria-label'))))) return null;
    let domain = '';
    if (buttons.length === 3) {
      const share = siteShare(summary, buttons, yes, no);
      if (!share) return null;
      ({domain, summary} = share);
    }
    if (summary.length > 300) return null;
    const signature = JSON.stringify([policy, attr(card,'data-maa-approval-id'), card.innerText,
      yes.innerText, no.innerText, attr(yes,'aria-label'), attr(no,'aria-label')]);
    return {card, yes, no, summary, domain, signature};
  }

  function matches(a,b) {
    return a && b && a.card === b.card && a.yes === b.yes && a.no === b.no && a.signature === b.signature;
  }

  function cancel() {
    if (!pending) return;
    const {id} = pending;
    pending = null;
    message = 'Thẻ đã thay đổi. Kiểm tra trực tiếp trong Muse.';
    try { chrome.runtime.sendMessage({pairId, type:'CANCEL_APPROVAL', id}).catch(() => {}); } catch (_) {}
  }

  async function scan() {
    if (!enabled) return;
    if (location.href !== root || !chrome.runtime?.id) return stop();
    const card = inspect();
    if (pending && !matches(pending,card)) cancel();
    if (!card || pending || handled.has(card.card)) return;
    handled.add(card.card);
    const id = crypto.randomUUID();
    pending = {...card, id};
    message = 'Đang chờ bạn bấm trên điện thoại.';
    let answer;
    try { answer = await chrome.runtime.sendMessage({pairId, type:'REQUEST_APPROVAL', id, summary:card.summary, domain:card.domain}); }
    catch (_) { answer = null; }
    if (!enabled || pending?.id !== id) return;
    pending = null;
    if (!answer?.ok || answer.id !== id || !['approved','denied'].includes(answer.status)) {
      message = 'Chưa thao tác. Bạn kiểm tra thẻ trong Muse nhé.';
      return;
    }
    if (!matches(card,inspect())) {
      message = 'Thẻ đã thay đổi trước khi bấm. Kiểm tra trong Muse nhé.';
      try { chrome.runtime.sendMessage({pairId, type:'REPORT_APPROVAL_RESULT', id, applied:false, detail:'Thẻ đã đổi trên tab Muse'}).catch(() => {}); } catch (_) {}
      return;
    }
    const action = answer.status === 'approved' ? card.yes : card.no;
    action.click();
    message = 'Đã bấm ' + clean(action.innerText) + ' trong Muse.';
    try { chrome.runtime.sendMessage({pairId, type:'REPORT_APPROVAL_RESULT', id, applied:true, detail:message}).catch(() => {}); } catch (_) {}
  }

  const observer = new MutationObserver(() => {
    if (timer || !enabled) return;
    timer = setTimeout(() => { timer = null; scan(); }, 200);
  });
  function stop() {
    enabled = false;
    observer.disconnect();
    clearTimeout(timer);
    removeEventListener('pagehide', stop);
    removeEventListener('popstate', stop);
    cancel();
    delete globalThis[key];
  }
  globalThis[key] = {status,stop,pairId};
  addEventListener('pagehide', stop);
  addEventListener('popstate', stop);
  observer.observe(document.documentElement, {childList:true, subtree:true, characterData:true, attributes:true,
    attributeFilter:['aria-label','disabled','aria-disabled','data-maa-state','data-maa-approval-id','hidden','inert','aria-hidden',
      'class','style','data-maa-option-kind','data-maa-label-kind','data-maa-purchase','data-maa-scope','data-hatch-background-approval-surface']});
  scan();
  return status();
}
