const app = document.querySelector('#app');
const toast = document.querySelector('#toast');
const title = 'Online-Based Parish Records and Emerging Management System for St. Joseph Cathedral Parish In Alaminos City';
const types = ['Baptism','Confirmation','Marriage','Death'];
const statuses = ['Pending','Processing','Ready','Released'];
const pages = [
  ['dashboard','Dashboard','⌂'],['parishioners','Parishioners','♙'],['records','Sacramental Records','▤'],
  ['requests','Certificate Requests','▣'],['reports','Reports','▥'],['users','Users','♧'],['audit','Audit Log','≡'],['backups','Backups','▱']
];
let user;
let quickSignIn = true;
let page = 'dashboard';
let filters = {};
let revision = 0;
let noticeTimer;
const e = (value) => String(value ?? '').replace(/[&<>"']/g,c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const fmt = (value) => value ? new Intl.DateTimeFormat('en-PH',{dateStyle:'medium',timeZone:'Asia/Manila'}).format(new Date(value)) : '—';
const when = (value) => value ? new Intl.DateTimeFormat('en-PH',{dateStyle:'medium',timeStyle:'short',timeZone:'Asia/Manila'}).format(new Date(value)) : '—';
const isAdmin = () => user?.role === 'Administrator';
const button = (label, action, style='alt', id='') => '<button type="button" class="btn ' + style + '" data-action="' + e(action) + '" data-id="' + e(id) + '">' + e(label) + '</button>';
const badge = (name) => '<span class="badge ' + e(name) + '">' + e(name) + '</span>';
const icon = '<span class="mark" aria-hidden="true">✝</span>';
const brand = '<div class="brand">' + icon + '<div><strong>St. Joseph Cathedral Parish</strong><small>Alaminos City, Pangasinan</small></div></div>';
const option = (value,label,selected) => '<option value="' + e(value) + '"' + (String(value)===String(selected) ? ' selected' : '') + '>' + e(label) + '</option>';
function alertText(message) {
  toast.textContent = message;
  clearTimeout(noticeTimer);
  noticeTimer = setTimeout(() => { toast.textContent = ''; },4500);
}
async function api(path,method='GET',body) {
  const result = await fetch('/api/' + path,{method,...(body ? {headers:{'Content-Type':'application/json'},body:JSON.stringify(body)} : {})});
  const data = await result.json();
  if (!result.ok) {
    if (result.status === 401 && path !== 'login' && user) { user = null; render(); }
    throw Error(data.error);
  }
  return data;
}
function field(label,name,value='',kind='text',required=false) {
  const requiredAttr = required ? ' required' : '';
  return '<label>' + e(label) + '<input name="' + e(name) + '" type="' + e(kind) + '" value="' + e(value) + '"' + requiredAttr + '></label>';
}
function select(label,name,values,current='',blank) {
  return '<label>' + e(label) + '<select name="' + e(name) + '">' +
    (blank === undefined ? '' : option('',blank,current)) +
    values.map(value => Array.isArray(value) ? option(value[0],value[1],current) : option(value,value,current)).join('') + '</select></label>';
}
function note(label,name,value='') { return '<label class="full">' + e(label) + '<textarea name="' + e(name) + '" rows="3">' + e(value) + '</textarea></label>'; }
function pageHead(name,copy,action='') { return '<header class="page-head"><div class="row between"><h1>' + e(name) + '</h1>' + action + '</div><p class="muted">' + e(copy) + '</p></header>'; }
function table(head,rows,empty='No matching entries.') {
  if (!rows.length) return '<p class="empty">' + e(empty) + '</p>';
  return '<div class="table-scroll" tabindex="0" aria-label="Scrollable results"><table><thead><tr>' +
    head.map(cell=>'<th scope="col">' + e(cell) + '</th>').join('') + '</tr></thead><tbody>' +
    rows.map(row=>'<tr>' + row.map(cell=>'<td>' + cell + '</td>').join('') + '</tr>').join('') + '</tbody></table></div>';
}
function login() {
  const changing = user?.must_reset;
  app.innerHTML = '<main class="auth"><section class="auth-identity">' + icon +
    '<p>Parish Office · Alaminos City, Pangasinan</p><h1>' + e(title) + '</h1></section><section class="auth-panel"><article class="stack">' +
    '<h2>' + (changing ? 'Choose a new password' : 'Staff sign-in') + '</h2><p class="muted">' +
    (changing ? 'Your temporary password must be changed before you continue.' : 'Use your assigned parish office account.') +
    '</p><form id="auth-form" class="stack">' +
    (changing ? field('Current password','current','','password',true) : '<label>Email address<input name="email" type="email" autocomplete="username" required></label>') +
    '<label>Password<span class="password"><input name="password" type="password" autocomplete="' +
    (changing?'new-password':'current-password') + '" required><button type="button" class="btn alt" data-action="password-toggle" aria-pressed="false">Show</button></span></label>' +
    (changing ? '<p class="hint">At least 8 characters, including an uppercase letter, a number, and a special character.</p>' : '') +
    '<p class="error" role="alert"></p><button class="btn">' + (changing ? 'Save password' : 'Sign in') + '</button></form>' +
    (changing ? button('Sign out','logout') : quickSignIn ?
      '<div class="footer-note stack"><div><strong>Classroom demo</strong><p class="hint">Demo accounts use fictional records and simulated identity checks.</p></div><div class="row">' +
      button('Use staff demo','demo','alt','staff') + button('Use administrator demo','demo','alt','admin') + '</div></div>' : '<p class="footer-note hint">Classroom demo. Use fictional information only.</p>') +
    '</article></section></main>';
  document.querySelector('#auth-form').addEventListener('submit',async event => {
    event.preventDefault();
    const form = event.currentTarget, submit = form.querySelector('button:not([type="button"])');
    submit.disabled = true;
    try {
      const data = Object.fromEntries(new FormData(form));
      if (changing) { await api('password','POST',data); user = await api('me'); }
      else user = await api('login','POST',data);
      await render();
    } catch (error) {
      form.querySelector('.error').textContent = error.message;
      submit.disabled = false;
    }
  });
}
function shell() {
  app.innerHTML = '<div class="frame"><aside class="sidebar" id="sidebar">' + brand +
    '<nav aria-label="Parish office">' + pages.filter((_,i)=>i<5||isAdmin()).map(([key,label,glyph]) =>
      '<button type="button" class="nav-item ' + (key===page?'active':'') + '" data-action="nav" data-id="' + key + '"' +
      (key===page?' aria-current="page"':'') + '><span class="nav-icon" aria-hidden="true">' + glyph + '</span>' + label + '</button>').join('') +
    '</nav><footer><strong>' + e(user.name) + '</strong><div class="hint"><button class="text-btn" type="button" data-action="logout">Sign out</button></div></footer></aside>' +
    '<div class="workspace"><header class="topbar"><div class="row"><button class="btn alt mobile" type="button" data-action="menu" aria-expanded="false" aria-controls="sidebar">Menu</button><strong>St. Joseph Cathedral Parish</strong></div><span class="role">' + e(user.role) +
    '</span></header><main class="content" id="content"><p class="spinner" role="status">Loading parish office…</p></main></div></div>';
}
function requestTable(data) {
  if (!data.length) return '<p class="empty">There are no requests in this view.</p>';
  const desktop = table(['Reference','Name on record','Certificate type','Received','Status','Action'],data.map(r=>[
    e(r.ref),e(r.subject),e(r.type),fmt(r.received),badge(r.status),button('Open request','request','alt',r.id)
  ]));
  const mobile = data.map(r=>'<li><div class="row between"><strong>'+e(r.subject)+'</strong>'+badge(r.status)+'</div>'+
    '<p class="hint">'+e(r.type)+' · '+fmt(r.received)+'</p><div class="row between"><span class="hint">'+e(r.ref)+'</span>'+
    button('Open request','request','alt',r.id)+'</div></li>').join('');
  return '<div class="request-table">'+desktop+'</div><ul class="request-list">'+mobile+'</ul>';
}
function dashboard(data) {
  const cards = [['Total parishioners',data.parishioners,'parishioners'],['Sacramental records',data.records,'records'],
    ['Pending requests',data.pending,'requests:Pending'],['Ready for pickup',data.ready,'requests:Ready']];
  return '<section class="hero"><div><h1>Parish Office</h1><p class="muted">Find parish records and process certificate requests.</p></div>' +
    '<div class="row between"><form class="searchrow" id="record-search"><input name="q" type="search" aria-label="Find a record" placeholder="Find a record by name or reference" required><button class="btn">Find a record</button></form>' +
    button('New certificate request','request-new','') + '</div></section><section class="metrics" aria-label="Office summary">' +
    cards.map(([label,count,target])=>'<button type="button" class="metric" data-action="nav" data-id="' + target + '"><span>' + label + '</span><strong>' + count + '</strong></button>').join('') +
    '</section><div class="grid"><section class="card"><div class="row between"><h2>Requests to process</h2>' + button('All requests','nav','alt','requests') +
    '</div>' + requestTable(data.requests) + '</section><aside class="card stack"><h2>Notifications</h2><p>' +
    (data.ready ? data.ready + ' ' + (data.ready===1?'certificate is':'certificates are') + ' ready for pickup.' : 'No certificates are waiting for pickup.') +
    '</p><p class="notice hint">Classroom demo. Use fictional information only.</p></aside></div>';
}
function filterForm(options,section) {
  return '<form id="filters" class="filters" aria-label="Filter results">' +
    (options.search ? field(options.search,'q',filters.q,'search') : '') +
    (options.type ? select('Type','type',types,filters.type,'All types') : '') +
    (options.status ? select('Status','status',statuses,filters.status,'All statuses') : '') +
    (options.dates ? field('From','from',filters.from,'date') + field('To','to',filters.to,'date') : '') +
    (options.range ? select('Period','days',[['1','Daily'],['7','Weekly'],['30','Monthly']],filters.days || '30') : '') +
    '<div class="row"><button class="btn">Apply</button>' + button('Clear','nav','alt',section) + '</div></form>';
}
function listPage(data) {
  if (page==='parishioners') return pageHead('Parishioners','Search and maintain parishioner profiles.',button('Add parishioner','person-new','')) +
    '<section class="card">' + filterForm({search:'Search by name'},page) +
    table(['Name','Birth date','Address','Action'],data.map(p=>[e(p.name),fmt(p.birth),e(p.address||'—'),button('Open profile','person','alt',p.id)])) + '</section>';
  if (page==='records') return pageHead('Sacramental Records','Find parish register entries by name, date, type, or reference.',button('Add record','record-new','')) +
    '<section class="card">' + filterForm({search:'Name or register reference',type:true,dates:true},page) +
    table(['Name','Type','Record date','Book / page / entry','Action'],data.map(r=>[e(r.name),e(r.type),fmt(r.date),e([r.book,r.page,r.entry].filter(Boolean).join(' / ')||'—'),button('Open record','record','alt',r.id)])) + '</section>';
  return pageHead('Certificate Requests','Process requests from intake to release.',button('New certificate request','request-new','')) +
    '<section class="card">' + filterForm({search:'Name or request reference',type:true,status:true,dates:true},page) + requestTable(data) + '</section>';
}
function report(data) {
  const cards = statuses.map(status=>'<div class="metric"><span>' + status + '</span><strong>' + data.requests.filter(r=>r.status===status).length + '</strong></div>').join('');
  return pageHead('Reports','Request activity, certificate issuance, and sacramental record counts.',button('Print report','print','')) +
    '<section class="card">' + filterForm({dates:true,range:true},page) + '<p class="section"><strong>Reporting period</strong> ' + fmt(data.from) + ' to ' + fmt(data.to) +
    '</p><div class="metrics">' + cards + '</div><h2>Certificate issuance</h2>' +
    table(['Certificate','Request','Type','Issued','Staff'],data.issuance.map(r=>[e(r.number),e(r.ref),e(r.type),when(r.issued),e(r.staff)]),'No certificates issued in this period.') +
    '<h2 class="section">Sacramental records</h2>' + table(['Type','Records'],types.map(type=>[e(type),String(data.counts.find(row=>row.type===type)?.count || 0)])) + '</section>';
}
function management(data) {
  if (page==='users') return pageHead('Users','Manage staff accounts and review simulated identity checks.',button('Add staff account','user-new','')) +
    '<section class="card">' + table(['Name','Email','Role','Account','Demo identity','Action'],data.map(u=>[e(u.name),e(u.email),e(u.role),badge(u.active?'Active':'Inactive'),e(u.verification),button('Manage','user','alt',u.id)])) + '</section>';
  if (page==='audit') return pageHead('Audit Log','Recent record access, account activity, and certificate transactions.') +
    '<section class="card">' + filterForm({search:'Search audit activity'},page) +
    table(['Date and time','Actor','Action','Item'],data.map(a=>[when(a.at),e(a.actor),e(a.action),e(a.target)])) + '</section>';
  return pageHead('Backups','Create or restore the most recent local database snapshot.') + '<section class="card stack"><h2>Local backup</h2><p>' +
    e(data.schedule) + '</p><p>' + (data.exists ? 'A snapshot is available.' : 'Create the first snapshot to enable recovery.') +
    '</p><div class="row">' + button('Create backup','backup','') + (data.exists ? button('Restore latest backup','restore','danger alt') : '') + '</div></section>';
}
async function render() {
  const version = ++revision;
  app.removeAttribute('aria-busy');
  if (!user || user.must_reset) { login(); return; }
  shell();
  const query = new URLSearchParams(filters).toString();
  try {
    const data = await api(page + (query ? '?' + query : ''));
    if (revision !== version) return;
    document.querySelector('#content').innerHTML = page==='dashboard' ? dashboard(data) :
      ['parishioners','records','requests'].includes(page) ? listPage(data) : page==='reports' ? report(data) : management(data);
  } catch (error) {
    if (revision === version) document.querySelector('#content').innerHTML = '<p role="alert" class="card error">' + e(error.message) + '</p>';
  }
}
function go(target, custom) {
  const [name,status] = target.split(':');
  page = name;
  filters = custom || (status ? {status} : {});
  return render();
}
function modal(heading,html,onSave,label='Save',confirmation='Save these changes?') {
  document.querySelector('dialog')?.close();
  const dialog = document.createElement('dialog');
  dialog.setAttribute('aria-labelledby','modal-title');
  dialog.innerHTML = '<div class="row between"><h2 id="modal-title">' + e(heading) + '</h2><button type="button" class="close" data-action="close" aria-label="Close">×</button></div>' +
    (onSave ? '<form class="stack section">' + html + '<p class="error" role="alert"></p><div class="row"><button class="btn">' +
      e(label) + '</button>' + button('Cancel','close') + '</div></form>' : '<div class="stack section">' + html + '</div>');
  document.body.append(dialog);
  dialog.addEventListener('close',()=>dialog.remove(),{once:true});
  dialog.showModal();
  if (onSave) dialog.querySelector('form').addEventListener('submit',async event => {
    event.preventDefault();
    if (confirmation && !confirm(confirmation)) return;
    const form = event.currentTarget;
    const submit = form.querySelector('button:not([type="button"])');
    submit.disabled = true;
    try {
      const payload = Object.fromEntries(new FormData(form));
      for (const checkbox of form.querySelectorAll('input[type="checkbox"]')) payload[checkbox.name] = checkbox.checked;
      const result = await onSave(payload);
      dialog.close();
      if (typeof result === 'function') await result();
    } catch (error) {
      form.querySelector('.error').textContent = error.message;
      submit.disabled = false;
    }
  });
  return dialog;
}
const list = (pairs) => '<dl>' + pairs.map(([k,v])=>'<div><dt>' + e(k) + '</dt><dd>' + e(v || '—') + '</dd></div>').join('') + '</dl>';
const details = (id,type) => api(type + '/' + id);
function personForm(p = {}) {
  modal(p.id?'Edit parishioner':'Add parishioner','<div class="fields">' +
    field('Full name','name',p.name,'text',true) + field('Birth date','birth',p.birth,'date',true) +
    field('Address','address',p.address) + field('Contact number','contact',p.contact,'tel') + '</div>',
    async body=>{ const result = await api(p.id?'parishioners/'+p.id:'parishioners',p.id?'PUT':'POST',body);
      alertText('Parishioner profile saved.'); return async()=>{await go('parishioners'); await openPerson(result.id);};
    });
}
async function openPerson(id) {
  const {person:p,records} = await details(id,'parishioners');
  modal(p.name,list([['Birth date',fmt(p.birth)],['Address',p.address],['Contact',p.contact]]) +
    '<div class="row">' + button('Edit profile','person-edit','alt',id) + button('Add linked record','record-new','',id) +
    (isAdmin()?button('Delete profile','person-delete','danger alt',id):'') + '</div><h3>Linked records</h3>' +
    table(['Type','Date','Action'],records.map(r=>[e(r.type),fmt(r.date),button('Open record','record','alt',r.id)]),'No linked records yet.'));
}
const detailLabels = {Baptism:'Parents, sponsors, and baptism details',Confirmation:'Sponsor and confirmation details',Marriage:'Spouse, witnesses, and marriage details',Death:'Burial place and death record details'};
async function recordForm(r={},personId) {
  const people = await api('parishioners');
  if (!people.length) { personForm(); alertText('Add a parishioner before creating a record.'); return; }
  const dialog = modal(r.id?'Edit sacramental record':'Add sacramental record','<div class="fields">' +
    select('Parishioner','person',people.map(p=>[p.id,p.name]),r.person||personId) +
    select('Record type','type',types,r.type) + field('Record date','date',r.date,'date',true) +
    field('Minister','minister',r.minister) + field('Register book','book',r.book) + field('Register page','page',r.page) +
    field('Register entry','entry',r.entry) + note(detailLabels[r.type || 'Baptism'],'detail',r.detail) +
    '<label class="full row"><input type="checkbox" class="check" name="similar"> I checked any similar record and confirmed this one is distinct.</label></div>',
    async body=>{const result=await api(r.id?'records/'+r.id:'records',r.id?'PUT':'POST',body);
      alertText('Sacramental record saved.'); return async()=>{await go('records');await openRecord(result.id);};
    });
  dialog.querySelector('[name=type]').addEventListener('change',event=>{
    const label=dialog.querySelector('[name=detail]').parentElement;
    label.firstChild.textContent=detailLabels[event.target.value];
  });
}
async function openRecord(id) {
  const {record:r,history} = await details(id,'records');
  modal(r.type + ' record',list([['Name',r.name],['Date',fmt(r.date)],['Minister',r.minister],['Book / page / entry',[r.book,r.page,r.entry].filter(Boolean).join(' / ')],['Details',r.detail]]) +
    '<div class="row">' + button('Edit record','record-edit','alt',id) + (isAdmin()?button('Delete record','record-delete','danger alt',id):'') +
    '</div><h3>Edit history</h3>' + table(['Date','Staff','Action'],history.map(h=>[when(h.at),e(h.actor),e(h.action)]),'This record was included in the demo dataset.'));
}
function requestForm() {
  modal('New certificate request','<div class="fields">' + field('Requester name','requester','','text',true) +
    field('Name on parish record','subject','','text',true) + select('Certificate type','type',types) + note('Office notes','notes') + '</div>',
    async body=>{const result=await api('requests','POST',body);alertText('Request received. Reference ' + result.ref);
      return async()=>{await go('requests');await openRequest(result.id);};
    },'Save request','Save this certificate request?');
}
async function openRequest(id) {
  const {request:r,record,history} = await details(id,'requests');
  const records = !r.number ? await api('records?type='+encodeURIComponent(r.type)) : [];
  const next = statuses[statuses.indexOf(r.status)+1];
  const action = {Processing:'Start processing',Ready:'Issue certificate',Released:'Mark released'}[next];
  const searchField = !r.number ? '<div class="fields">' + field('Find matching records','recordQuery','','search') +
    select('Source record','record',records.map(item=>[item.id,item.name+' · '+fmt(item.date)+' · #'+item.id]),r.record,'Choose a record') + '</div>' : '';
  const pdf = record ? '<a class="btn alt" href="/api/requests/' + e(r.id) + '/pdf" target="_blank" rel="noopener">' + (r.number ? 'Open issued PDF' : 'Preview sample PDF') + '</a>' : '';
  const info = '<div class="row">' + badge(r.status) + pdf + '</div>' +
    list([['Requester',r.requester],['Name on record',r.subject],['Certificate type',r.type],['Received',fmt(r.received)],['Linked record',record?record.name+' · '+fmt(record.date):'Awaiting verification'],['Certificate number',r.number],['Released',when(r.released)]]);
  const update = async (body,status) => {
    await api('requests/'+id,'PUT',{notes:body.notes,record:r.number?r.record:body.record,status,verified:body.verified});
    alertText(status===r.status?'Request updated.':'Request marked ' + status.toLowerCase() + '.');
    return async()=>{await render();await openRequest(id);};
  };
  const dialog = modal(r.ref,info + searchField + note('Office notes','notes',r.notes) +
    (next==='Ready'?'<label class="row"><input type="checkbox" class="check" name="verified"> I verified the source record before issuance.</label>':'') +
    (action?'<div class="row">' + button(action,'advance','alt',next) + '</div>':'') +
    '<details><summary>Request activity</summary>' + table(['Date','Staff','Activity'],history.map(h=>[when(h.at),e(h.actor),e(h.action)])) + '</details>',
    body=>update(body,r.status),'Save details','Save the request details?');
  const search = dialog.querySelector('[name=recordQuery]');
  if (search) search.addEventListener('input',()=>{
    const select = dialog.querySelector('[name=record]');
    const chosen = select.value;
    const normalize = (value)=>String(value).normalize('NFD').replace(/\p{Diacritic}/gu,'').toLowerCase();
    const matches = records.filter(item=>String(item.id)===chosen || normalize([item.name,item.id,item.book,item.page,item.entry].join(' ')).includes(normalize(search.value)));
    select.innerHTML = option('','Choose a record',chosen) +
      matches.map(item=>option(item.id,item.name+' · '+fmt(item.date)+' · #'+item.id,chosen)).join('');
  });
  dialog.querySelector('[data-action=advance]')?.addEventListener('click',async event => {
    event.stopPropagation();
    if (!confirm(action + ' for ' + r.ref + '?')) return;
    const form = event.currentTarget.closest('form');
    const data = Object.fromEntries(new FormData(form));
    const clicked = event.currentTarget;
    clicked.disabled = true;
    try {
      const after = await update({...data,verified:!!data.verified},next);
      dialog.close();
      await after();
    } catch(error) {
      form.querySelector('.error').textContent=error.message;
      clicked.disabled=false;
    }
  });
}
function userForm() {
  modal('Add staff account','<p class="notice">Identity verification is simulated for classroom use.</p><div class="fields">' +
    field('Full name','name','','text',true) + field('Assigned email','email','','email',true) +
    select('Role','role',['Parish Staff','Administrator']) + field('Temporary password','password','','password',true) +
    select('Simulated ID and face check','simulate',[['review','Unsuccessful · send for review'],['pass','Successful']]) +
    '</div><p class="hint">Use at least 8 characters with an uppercase letter, a number, and a special character.</p>',
    async body=>{await api('users','POST',body);alertText('Staff account created.');return render;},'Create account');
}
async function openUser(id) {
  const account=(await api('users')).find(u=>String(u.id)===String(id));
  if (!account) throw Error('Account could not be found.');
  modal(account.name,list([['Email',account.email],['Role',account.role],['Account',account.active?'Active':'Inactive'],['Identity check',account.verification]]) +
    '<div class="row">' + button('Reset password','user-reset','alt',id) +
    (String(id)!==String(user.id)?button(account.active?'Deactivate':'Activate','user-action','alt',id+':'+(account.active?'deactivate':'activate')):'') +
    (account.verification==='Awaiting administrator review' ? button('Approve demo check','user-action','alt',id+':approve')+button('Reject demo check','user-action','danger alt',id+':reject'):'') + '</div>');
}
document.addEventListener('submit',event=>{
  if (event.target.id==='filters' || event.target.id==='record-search') {
    event.preventDefault();
    const query=Object.fromEntries(new FormData(event.target));
    if (event.target.id==='record-search') { go('records',query); return; }
    filters=Object.fromEntries(Object.entries(query).filter(([,v])=>v));
    render();
  }
});
document.addEventListener('click',async event=>{
  const target=event.target.closest('[data-action]');
  if (!target) return;
  const {action,id}=target.dataset;
  try {
    if (action==='nav') await go(id);
    if (action==='menu') {
      const sidebar=document.querySelector('#sidebar');
      target.setAttribute('aria-expanded',String(sidebar.classList.toggle('open')));
    }
    if (action==='close') target.closest('dialog').close();
    if (action==='logout') { await api('logout','POST',{}); user=null; page='dashboard'; filters={}; await render(); }
    if (action==='demo') {
      const form=document.querySelector('#auth-form');
      form.elements.email.value=id+'@parish.test';
      form.elements.password.value='ParishDemo!26';
      form.requestSubmit();
    }
    if (action==='password-toggle') {
      const input=target.previousElementSibling;
      const visible=input.type==='password';
      input.type=visible?'text':'password';
      target.textContent=visible?'Hide':'Show';
      target.setAttribute('aria-pressed',String(visible));
    }
    if (action==='person-new') personForm();
    if (action==='person') await openPerson(id);
    if (action==='person-edit') personForm((await details(id,'parishioners')).person);
    if (action==='record-new') await recordForm({},id);
    if (action==='record') await openRecord(id);
    if (action==='record-edit') await recordForm((await details(id,'records')).record);
    if (action==='request-new') requestForm();
    if (action==='request') await openRequest(id);
    if (action==='print') window.print();
    if (action==='user-new') userForm();
    if (action==='user') await openUser(id);
    if (action==='user-reset') modal('Reset staff password',field('New temporary password','password','','password',true),
      async body=>{await api('users/'+id,'PUT',{...body,action:'reset'});alertText('Temporary password saved.');return render;},'Reset password');
    if (action==='user-action') {
      const [account,operation]=id.split(':');
      if (confirm('Confirm account action: '+operation+'?')) {
        await api('users/'+account,'PUT',{action:operation});
        target.closest('dialog').close(); alertText('Staff account updated.'); await render();
      }
    }
    if (action==='person-delete' || action==='record-delete') {
      const entity=action==='person-delete'?'parishioners':'records';
      if (confirm('Permanently delete this ' + (entity==='records'?'sacramental record':'parishioner profile') + '?')) {
        await api(entity+'/'+id,'DELETE',{});
        target.closest('dialog').close(); alertText('Entry deleted.'); await render();
      }
    }
    if (action==='backup') {
      await api('backups','POST',{});alertText('Database snapshot created.');await render();
    }
    if (action==='restore') modal('Restore latest backup',
      '<p>This replaces current parishioner, record, request, and certificate data with the latest snapshot.</p>' + field('Type RESTORE to confirm','confirm','','text',true),
      async body=>{await api('backups/restore','POST',body);alertText('Database snapshot restored.');return render;},'Restore data',null);
  } catch(error) { alertText(error.message); }
});
app.innerHTML='<p class="spinner" role="status">Loading parish office…</p>';
try { const config=await api('config'); quickSignIn=config.quickSignIn; user=await api('me'); await render(); }
catch(error) { app.innerHTML='<p class="spinner" role="alert">' + e(error.message) + '</p>'; }
