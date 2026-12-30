"""Real MV3 popup and service worker with synthetic network. Temporary Chromium profile only."""
from playwright.sync_api import sync_playwright
from pathlib import Path
import tempfile, shutil, json, time
src=Path(__file__).resolve().parents[1]/'chrome-extension'

PROBE=r"""
chrome.runtime.onMessage.addListener((m, sender, resolve) => {
  if(m.type!=="UITEST")return false;
  const elem=document.querySelector(m.selector||'body');
  if(m.click && elem) elem.click();
  if(m.val && elem) { elem.value=m.val; elem.dispatchEvent(new Event('input')); }
  resolve({found:!!elem,text:elem?.innerText,disabled:elem?.disabled,
    width:document.documentElement.scrollWidth,height:document.body.scrollHeight,
    visible: !!elem?.getClientRects().length,overflow:elem?.scrollWidth>elem?.clientWidth+2});
  return false;
});
"""
MOCK=r"""
() => {
 self.calls=[];
 self.testDesk={ok:true,new_notices:2,open_tasks:3,saved_count:2, active:false,state:'idle',id:''};
 self.health={ok:true,device:'EddyDesk',push_api:2,link_task_api:1,link_queue_api:1,link_history_api:1,saved_api:1,connected:true};
 self.fetch=async (url,config={})=> {
   const path=new URL(url).pathname;
   const body=JSON.parse(config.body||'null');
   self.calls.push({path,body});
   let data;
   if(path==='/health') data=self.health;
   else if(path==='/desk') data=self.testDesk;
   else if(path==='/desk/links') data=new URL(url).searchParams.has('id') ?
     {ok:true,id:'link_other',result:'Kết quả từ máy còn lại <b>thử</b>'} :
     {ok:true,items:[{id:'link_other',position:2,title:'example.test · Việc máy khác',at:1700000000000,
       voice:'Đã đọc tóm tắt',label:'Đã trả lời',can_read:true}]};
   else if(path==='/desk/saved') data={ok:true,items:[{id:'pc_test',title:'Riêng bài đã chọn',updated_at:47},{id:'pc_test2',title:'Đoạn ngắn',updated_at:48}]};
   else if(path==='/push') {
     if(body.mode==='task') {
       self.testDesk.work_id='link_'+body.id;
       self.testDesk.work_label='Đã trả lời';
       data={ok:true,accepted:true,mode:'task',id:body.id,work_id:self.testDesk.work_id,work_label:'Đang gửi'};
       if (body.urls) {
         data.work_ids=body.urls.map((_,i)=>data.work_id+(i?'_'+(i+1):''));
         self.testDesk.work_items=data.work_ids.map((id,i)=>({id,position:i+1,label:i?'Đang xếp hàng':'Đã trả lời',
           voice:i?'':'Đã đọc',waiting:i>0,can_read:!i}));
       }
     }
     else if(body.mode==='save') data={ok:true,accepted:true,state:'saved',id:body.id};
     else {
       Object.assign(self.testDesk,{accepted:true,id:body.id,mode:body.mode,title:'Bài gửi từ PC',state:'playing',active:true,label:'Đang đọc'});
       data=self.testDesk;
     }
   } else if(path==='/push/control' && ['cancel_waiting','read_result'].includes(body.action)) {
     data={ok:true,id:body.id};
   } else if(path==='/push/control') {
     const action=body.action;
     Object.assign(self.testDesk,{active:action!=='stop',state:action==='pause'?'paused':action==='stop'?'stopped':'playing'});
     data=self.testDesk;
   } else throw new Error('Unexpected request');
   return new Response(JSON.stringify(data),{status:200});
 };
}
"""
with tempfile.TemporaryDirectory() as tmp, sync_playwright() as p:
 ext=Path(tmp)/"ext"
 shutil.copytree(src,ext)
 # openPopup() lacks the activeTab grant of a physical click. Grant just the local test fixture.
 manifest=ext/'manifest.json'
 config=json.loads(manifest.read_text(encoding='utf-8'))
 config["host_permissions"]=["https://example.test/*","https://desk-fixture.muse.ai/*","http://192.168.1.42/*"]
 manifest.write_text(json.dumps(config),encoding='utf-8')
 (ext/'probe.js').write_text(PROBE)
 page=ext/'popup.html'
 page.write_text(page.read_text(encoding='utf-8').replace('</body>','<script src="probe.js"></script></body>'),encoding='utf-8')
 ctx=p.chromium.launch_persistent_context(str(Path(tmp)/'profile'),channel='chromium',headless=True,args=[f'--disable-extensions-except={ext}',f'--load-extension={ext}'])
 try:
  ctx.set_default_timeout(5500)
  worker=ctx.service_workers[0] if ctx.service_workers else ctx.wait_for_event("serviceworker")
  print("Shortcuts",worker.evaluate("chrome.commands.getAll().then(all=>all.map(c=>[c.name,c.shortcut]))"))
  worker.evaluate(MOCK)
  tab=ctx.pages[0]
  tab.route("https://example.test/**",lambda r:r.fulfill(status=200,content_type="text/html",body="<title>Trang thu tren may tinh</title><article>Lua chon</article>"))
  tab.goto('https://example.test/bai')
  worker.evaluate('chrome.action.openPopup()')
  def ui(selector='body',click=False,val=None):
   return worker.evaluate('(data)=>chrome.runtime.sendMessage(data)',dict(type='UITEST',selector=selector,click=click,val=val))
  def wait_for(selector,key,expected,seconds=3):
   end=time.monotonic()+seconds
   while time.monotonic()<end:
    try:
     v=ui(selector)
     if v and v.get(key)==expected: return
    except Exception: pass
    tab.wait_for_timeout(80)
   raise AssertionError((selector,key,expected,ui()))
  wait_for('#health','text','Chưa ghép')
  assert ui('#phoneIp')['visible'] and not ui('#deskPanel')['visible']
  assert worker.evaluate('self.calls.length')==0
  ui('#phoneIp',val='example.com')
  ui('#btnSave',True)
  assert 'IPv4' in ui('#pairStatus')['text']
  ui('#phoneIp',val='192.168.1.42')
  ui('#token',val='a'*32)
  ui('#btnSave',True)
  wait_for('#health','text','Đã kết nối')
  assert worker.evaluate('chrome.storage.local.get("phoneIp").then(s=>s.phoneIp)')=='192.168.1.42'
  assert 'a'*32 not in ui()['text']
  assert not ui('#pairStatus')['text']
  print('OK first pairing and status')
  assert '2 tin mới' in ui()['text']
  assert ui()['width']<=375
  for setting, reason in [({'report_mode':'Im lặng'},'Im lặng'),({'report_mode':'Tập trung'},'Tập trung'),
                          ({'focus':True},'Tập trung'),({'quiet':True},'Giờ yên tĩnh')]:
   worker.evaluate('s=>Object.assign(self.testDesk,{report_mode:"Bình thường",focus:false,quiet:false},s)', setting)
   wait_for('#hint','text',reason + ' · điện thoại nhận việc nhưng không tự đọc kết quả link.',5)
   assert ui('#hint')['visible'] and not ui('[data-mode=task]')['disabled']
   assert not ui('#hint')['overflow']
  worker.evaluate('self.testDesk.quiet=false')
  wait_for('#hint','visible',False,5)
  ui('#shelf summary',True)
  wait_for('#shelfItems button','visible',True)
  ui('#shelfMode',val='full')
  ui('#shelfItems button',True)
  wait_for('#controls','visible',True)
  assert worker.evaluate('self.calls.filter(x=>x.path==="/push").length')==1
  assert worker.evaluate('self.calls.find(x=>x.path==="/push").body.mode')=='full'
  ui('#pause',True)
  wait_for('#pause','text','Đọc tiếp')
  ui('#pause',True)
  wait_for('#pause','text','Tạm dừng')
  ui('#replay',True)
  wait_for('#stop','disabled',False)
  ui('#stop',True)
  wait_for('#controls','visible',False)
  assert worker.evaluate('self.calls.filter(x=>x.path==="/push/control").map(c=>c.body.action)')==['pause','resume','replay','stop']
  worker.evaluate('self.health.connected=false')
  wait_for('#health','text','Chưa nối Muse')
  assert ui('[data-mode=read]')['disabled'] and not ui('[data-mode=save]')['disabled']
  worker.evaluate('self.health.ok=false')
  wait_for('#health','text','Mất kết nối')
  ui('#note',val='Giữ bài')
  ui('#keepPc',True)
  wait_for('#pcItems .transfer','visible',True)
  assert ui('#pcItems .transfer')['disabled']
  assert worker.evaluate('self.calls.filter(x=>x.path==="/push").length')==1
  worker.evaluate('self.health.ok=true')
  wait_for('#pcItems .transfer','disabled',False)
  assert worker.evaluate('self.calls.filter(x=>x.path==="/push").length')==1
  ui('#pcItems .transfer',True)
  wait_for('#pcShelf','visible',False)
  body=worker.evaluate('self.calls.filter(x=>x.path==="/push").at(-1).body')
  assert body["mode"]=='save' and body["note"]=='Giữ bài' and body["content"]=='Lua chon', body
  assert not worker.evaluate('chrome.storage.local.get("pcArticles").then(v=>v.pcArticles.length)')
  worker.evaluate('self.health.connected=true')
  wait_for('[data-mode=task]','disabled',False)
  ui('#link', val='https://example.org/read?a=1#item')
  ui('#note', val='Tìm ba ý chính')
  ui('[data-mode=task]', True)
  wait_for('#workStatus','text','Đã trả lời · Xem Việc Muse trên điện thoại')
  body=worker.evaluate('self.calls.filter(x=>x.path==="/push").at(-1).body')
  assert body==dict(mode='task',url='https://example.org/read?a=1#item',note='Tìm ba ý chính',id=body['id'])
  links=['https://example.test/a','https://example.test/b']
  ui('#link',val='\n'.join(links))
  wait_for('[data-mode=task]','text','Xếp hàng · 2 link')
  ui('[data-mode=task]',True)
  wait_for('#workStatus','text','Đã đọc 1/2 link')
  assert ui()['width']<=375
  assert worker.evaluate('self.calls.filter(x=>x.path==="/push").at(-1).body.urls')==links
  assert 'Nghe lại' in ui('#workItems')['text'] and 'Bỏ chờ' in ui('#workItems')['text']
  ui('#workItems button',True)
  wait_for('#status','text','Đã yêu cầu đọc lại kết quả trên điện thoại.')
  assert worker.evaluate('self.calls.filter(x=>x.path==="/push/control").at(-1).body.action')=='read_result'
  assert worker.evaluate('self.calls.filter(x=>x.path==="/push" && x.body.urls).length')==1
  print("OK multiline queue and local replay control")
  ui('#history summary',True)
  wait_for('#historyList article button','visible',True)
  assert 'Đọc đủ' in ui('#historyList')['text']
  ui('#historyList article button',True)
  wait_for('#historyList p','text','Kết quả từ máy còn lại <b>thử</b>')
  assert not ui('#historyList b')['found'] and not ui('#historyList')['overflow']
  assert ui()['width']<=375
  ui('#history summary',True)
  print('OK shared history from another PC, text-only result')
  print("OK Chromium popup, shelf, controls, offline keep and explicit transfer")
  # Intercept the synthetic conversation locally. No live site, task or decision.
  root = 'https://desk-fixture.muse.ai/conversation/'
  tab.route(root+'**',lambda route:route.fulfill(status=200,content_type='text/html',body='<p>Fixture</p>'))
  tab.goto(root+'chosen')
  tab_id = worker.evaluate('activeTab().then(t=>t.id)')
  def command(cmd):
   return worker.evaluate('([id,cmd,url])=>monitor(id,cmd,url)', [tab_id,cmd,tab.url])['data']
  assert command('remember')['remembered']
  tab.reload()
  def active():
   return worker.evaluate('(id)=>chrome.scripting.executeScript({target:{tabId:id}, func:()=>Boolean(globalThis.__eddyDeskMonitorV1)}).then(r=>r[0].result)',tab_id)
  for _ in range(40):
   if active(): break
   tab.wait_for_timeout(75)
  assert active()
  tab.goto(root+'unrelated')
  tab.wait_for_timeout(500)
  assert not active()
  tab.goto(root+'chosen')
  tab.wait_for_timeout(500)
  assert active()
  assert not command('stop')['remembered']
  tab.reload()
  tab.wait_for_timeout(500)
  assert not active()
  print('OK remembered Muse URL, unrelated tab isolation, stop and reload')
 finally: ctx.close()
