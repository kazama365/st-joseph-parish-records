import { createServer } from 'node:http';
import { DatabaseSync, backup } from 'node:sqlite';
import { createHash, randomBytes, scryptSync, timingSafeEqual } from 'node:crypto';
import { mkdirSync, readFileSync, existsSync } from 'node:fs';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { join, resolve } from 'node:path';
import { certificatePDF } from './certificate.mjs';
import { openHostedStorage } from './hosted-storage.mjs';

const root = fileURLToPath(new URL('.', import.meta.url));
const data = resolve(process.env.PARISH_DATA_DIR || join(root, 'data'));
mkdirSync(data, { recursive: true });
const webHost = process.env.RENDER_EXTERNAL_URL;
const hosted = process.env.DATABASE_URL ? await openHostedStorage({
  connectionString:process.env.DATABASE_URL,secret:process.env.PARISH_SNAPSHOT_KEY,directory:data
}) : null;
if (webHost && (!hosted || !process.env.PARISH_DEMO_PASSWORD)) {
  throw Error('Configure DATABASE_URL, PARISH_SNAPSHOT_KEY and PARISH_DEMO_PASSWORD for this hosted demo.');
}
const db = new DatabaseSync(join(data, 'parish.sqlite'));
db.exec('PRAGMA journal_mode=WAL; PRAGMA busy_timeout=3000;');
db.exec(readFileSync(join(root, 'schema.sql'), 'utf8'));
const all = (sql, ...args) => db.prepare(sql).all(...args);
const get = (sql, ...args) => db.prepare(sql).get(...args);
const run = (sql, ...args) => db.prepare(sql).run(...args);
const iso = () => new Date().toISOString();
const today = () => new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Manila', year: 'numeric', month: '2-digit', day: '2-digit' }).format(new Date());
const types = ['Baptism', 'Confirmation', 'Marriage', 'Death'];
const states = ['Pending', 'Processing', 'Ready', 'Released'];
const demoPassword = process.env.PARISH_DEMO_PASSWORD || 'ParishDemo!26';
const hash = (value) => createHash('sha256').update(value).digest('hex');
const sessionsCookie = 'parish_session';
const passwordHash = (password, salt = randomBytes(16).toString('hex')) =>
  salt + ':' + scryptSync(password, salt, 64).toString('hex');
const checkPassword = (password, stored) => {
  const [salt] = stored.split(':');
  return timingSafeEqual(Buffer.from(passwordHash(password, salt)), Buffer.from(stored));
};
function transaction(fn) {
  db.exec('BEGIN IMMEDIATE');
  try {
    const result = fn();
    db.exec('COMMIT');
    return result;
  } catch (error) {
    db.exec('ROLLBACK');
    throw error;
  }
}
function seed() {
  if (get('SELECT id FROM users LIMIT 1')) return;
  transaction(() => {
    for (const [name, email, role] of [['Demo Administrator','admin@parish.test','Administrator'],['Demo Parish Staff','staff@parish.test','Parish Staff']]) {
      run('INSERT INTO users(name,email,password,role,verification) VALUES(?,?,?,?,?)',name,email,passwordHash(demoPassword),role,'Simulated verification passed');
    }
    const list = [
      ['María Elena Dela Cruz','1998-07-14','Poblacion, Alaminos City','Baptism'],
      ['Gabriel Mendoza','2001-03-08','San Vicente, Alaminos City','Confirmation'],
      ['Sofia Ramos','1994-11-03','Magsaysay, Alaminos City','Marriage'],
      ['José Navarro','1953-09-19','Poblacion, Alaminos City','Death'],
      ['Isabel Santos','2007-10-02','Alaminos City','Baptism'],
      ['Mateo Rivera','2012-05-12','Alaminos City','Confirmation'],
      ['Lucia Garcia','1993-08-11','Alaminos City','Marriage'],
      ['Ana Reyes','2004-02-09','Alaminos City','Baptism']
    ];
    for (const [i,[name,birth,address,type]] of list.entries()) {
      const person = run('INSERT INTO parishioners(name,birth,address,contact) VALUES(?,?,?,?)',name,birth,address,'').lastInsertRowid;
      const date = type === 'Baptism' ? birth : '2025-0' + (i + 1) + '-14';
      run('INSERT INTO records(person,type,date,book,page,entry,minister,detail) VALUES(?,?,?,?,?,?,?,?)',person,type,date,'A',String(i + 1),'01','Demo Parish Minister',type === 'Marriage' ? 'Demo spouse' : '');
      if (i < 5) {
        const status = ['Pending','Processing','Ready','Pending','Pending'][i];
        const request = run('INSERT INTO requests(ref,requester,subject,type,status,received,record,notes) VALUES(?,?,?,?,?,?,?,?)',
          'REQ-DEMO-00' + (i + 1),name,name,type,status,today(),i === 1 || i === 2 ? person : null,'').lastInsertRowid;
        if (i === 2) {
          const record = recordDetails(person);
          run('INSERT INTO certificates(request,number,issued,actor,snapshot) VALUES(?,?,?,?,?)',request,'CERT-DEMO-001',iso(),1,JSON.stringify(record));
        }
      }
    }
    run('INSERT INTO audit(at,actor,action,target) VALUES(?,?,?,?)',iso(),'System','Initialized','Fictional demonstration records');
  });
}
const fail = (message, status = 400) => { throw Object.assign(new Error(message), {status}); };
const clean = (value, label, required = false, length = 160) => {
  const valueText = String(value ?? '').trim();
  if (required && !valueText) fail(label + ' is required.');
  if (valueText.length > length) fail(label + ' must be ' + length + ' characters or fewer.');
  return valueText;
};
function validDate(value, label) {
  const date = new Date(value + 'T00:00:00Z');
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value) || !Number.isFinite(+date) || date.toISOString().slice(0,10) !== value) fail('Enter a valid ' + label + '.');
  return value;
}
function validPassword(value) {
  const password = String(value ?? '');
  if (password.length < 8 || password.length > 128 || !/[A-Z]/.test(password) || !/\d/.test(password) || !/[^a-zA-Z0-9\s]/.test(password)) fail('Use 8–128 characters with an uppercase letter, a number, and a special character.');
  return password;
}
function validEmail(value) {
  const email = clean(value,'Email',true).toLowerCase();
  if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) fail('Enter a valid email address.');
  return email;
}
const admin = (user) => { if (user.role !== 'Administrator') fail('Administrator access is required.',403); };
const audit = (user, action, target, entity = null) => run('INSERT INTO audit(at,actor,action,target,entity) VALUES(?,?,?,?,?)',iso(),user.name,action,target,entity);
const safeUser = ({id,name,email,role,must_reset}) => ({id,name,email,role,must_reset});
const recordDetails = (id) => get('SELECT r.*,p.name,p.birth FROM records r JOIN parishioners p ON p.id=r.person WHERE r.id=?',id);
const requestDetails = (id) => get('SELECT r.*,c.number,c.issued FROM requests r LEFT JOIN certificates c ON c.request=r.id WHERE r.id=?',id);
const take = (value, message = 'This item could not be found.') => { if (!value) fail(message,404); return value; };
const folded = (value) => String(value ?? '').normalize('NFD').replace(/\p{Diacritic}/gu,'').toLocaleLowerCase('en');
const checkType = (value) => { if (!types.includes(value)) fail('Choose a certificate or record type.'); return value; };
const listRange = (day, from, to) => (!from || day >= from) && (!to || day <= to);
function personFields(body) {
  return [clean(body.name,'Full name',true),validDate(body.birth,'birth date'),clean(body.address,'Address',false,240),clean(body.contact,'Contact')];
}
function recordFields(body) {
  const person = Number(body.person);
  take(get('SELECT id FROM parishioners WHERE id=?',person),'Choose an existing parishioner.');
  return [person,checkType(body.type),validDate(body.date,'record date'),clean(body.book,'Book'),clean(body.page,'Page'),
    clean(body.entry,'Entry'),clean(body.minister,'Minister'),clean(body.detail,'Record notes',false,320)];
}
function likelyDuplicate(person, type, date, id) {
  const previous = all('SELECT id,date FROM records WHERE person=? AND type=? AND id<>?',person,type,id || 0);
  if (previous.some(row => row.date === date)) fail('A record for this parishioner, type, and date already exists.',409);
  return previous.length > 0;
}
function writeBackup() {
  const file = join(data,'latest.sqlite');
  return backup(db, file).then(() => ({updated:iso()}));
}
export async function route(method, path, query, user, body = {}, token) {
  if (path === '/config' && method === 'GET') return {quickSignIn:!webHost};
  if (path === '/me' && method === 'GET') return user ? safeUser(user) : null;
  if (path === '/login' && method === 'POST') {
    const email = validEmail(body.email);
    const found = get('SELECT * FROM users WHERE email=?',email);
    const password = String(body.password ?? '');
    if (!found || !found.active || password.length > 128 || !checkPassword(password,found.password)) fail('Check your email and password.',401);
    if (!['Simulated verification passed','Approved by administrator'].includes(found.verification)) {
      audit(found,'Demo verification failed','Sign-in requires an administrator review',found.id);
      fail('Demo identity verification requires administrator review.',403);
    }
    const next = randomBytes(32).toString('hex');
    transaction(() => {
      if (token) run('DELETE FROM sessions WHERE token=?',hash(token));
      run('DELETE FROM sessions WHERE seen<?',Date.now()-1800000);
      run('INSERT INTO sessions(token,user_id,seen) VALUES(?,?,?)',hash(next),found.id,Date.now());
      audit(found,'Demo verification passed','Staff sign-in',found.id);
    });
    return {cookie:next,data:safeUser(found)};
  }
  if (!user) fail('Sign in to continue.',401);
  if (path === '/logout' && method === 'POST') {
    run('DELETE FROM sessions WHERE token=?',hash(token));
    return {cookie:'',data:null};
  }
  if (path === '/password' && method === 'POST') {
    const password = validPassword(body.password);
    if (!checkPassword(String(body.current ?? '').slice(0,128),user.password)) fail('Enter the correct current password.',403);
    transaction(() => {
      run('UPDATE users SET password=?,must_reset=0 WHERE id=?',passwordHash(password),user.id);
      run('DELETE FROM sessions WHERE user_id=? AND token<>?',user.id,hash(token));
      audit(user,'Changed password','Staff account',user.id);
    });
    return {ok:true};
  }
  if (user.must_reset) fail('Change your temporary password to continue.',403);

  if (path === '/dashboard' && method === 'GET') {
    return {
      parishioners:get('SELECT count(*) AS n FROM parishioners').n,
      records:get('SELECT count(*) AS n FROM records').n,
      pending:get("SELECT count(*) AS n FROM requests WHERE status='Pending'").n,
      ready:get("SELECT count(*) AS n FROM requests WHERE status='Ready'").n,
      requests:all("SELECT * FROM requests WHERE status<>'Released' ORDER BY received DESC,id DESC LIMIT 6")
    };
  }
  const search = folded(query.get('q')).slice(0,160);
  const from = query.get('from'), to = query.get('to');
  const type = query.get('type'), status = query.get('status');
  if (path === '/parishioners' && method === 'GET') {
    return all('SELECT * FROM parishioners ORDER BY name COLLATE NOCASE').filter(p => folded(p.name).includes(search));
  }
  if (path === '/parishioners' && method === 'POST') {
    return transaction(() => {
      const fields = personFields(body);
      const id = run('INSERT INTO parishioners(name,birth,address,contact) VALUES(?,?,?,?)',...fields).lastInsertRowid;
      audit(user,'Added parishioner',fields[0],id);
      return {id};
    });
  }
  const personId = path.match(/^\/parishioners\/(\d+)$/);
  if (personId) {
    const id = Number(personId[1]);
    const person = take(get('SELECT * FROM parishioners WHERE id=?',id));
    if (method === 'GET') {
      audit(user,'Viewed parishioner',person.name,id);
      return {person,records:all('SELECT * FROM records WHERE person=? ORDER BY date DESC',id)};
    }
    if (method === 'PUT') return transaction(() => {
      run('UPDATE parishioners SET name=?,birth=?,address=?,contact=? WHERE id=?',...personFields(body),id);
      audit(user,'Updated parishioner',person.name,id);
      return {id};
    });
    if (method === 'DELETE') return transaction(() => {
      admin(user);
      if (get('SELECT id FROM records WHERE person=? LIMIT 1',id)) fail('This parishioner still has linked records.',409);
      run('DELETE FROM parishioners WHERE id=?',id);
      audit(user,'Deleted parishioner',person.name,id);
      return {id};
    });
  }
  if (path === '/records' && method === 'GET') {
    return all('SELECT r.*,p.name FROM records r JOIN parishioners p ON p.id=r.person ORDER BY r.date DESC,r.id DESC')
      .filter(r => (!type || r.type===type) && listRange(r.date,from,to) && folded([r.name,r.id,r.book,r.page,r.entry,[r.book,r.page,r.entry].join('/')].join(' ')).includes(search));
  }
  if (path === '/records' && method === 'POST') return transaction(() => {
    const fields = recordFields(body);
    if (likelyDuplicate(...fields.slice(0,3)) && body.similar !== true) fail('This parishioner already has a record of this type. Check the existing records and confirm that the new record is distinct.',409);
    const id = run('INSERT INTO records(person,type,date,book,page,entry,minister,detail) VALUES(?,?,?,?,?,?,?,?)',...fields).lastInsertRowid;
    audit(user,'Added record',fields[1] + ' #' + id,id);
    return {id};
  });
  const recordId = path.match(/^\/records\/(\d+)$/);
  if (recordId) {
    const id = Number(recordId[1]);
    const record = take(recordDetails(id));
    if (method === 'GET') {
      audit(user,'Viewed record',record.type + ' #' + id,id);
      return {record,history:all("SELECT * FROM audit WHERE entity=? AND action IN ('Added record','Updated record') ORDER BY id DESC",id)};
    }
    if (method === 'PUT') return transaction(() => {
      const fields = recordFields(body);
      if (likelyDuplicate(...fields.slice(0,3),id) && body.similar !== true && (fields[0] !== record.person || fields[1] !== record.type || fields[2] !== record.date)) fail('Review the similar existing record and confirm that this record is distinct.',409);
      if (record.type !== fields[1] && get('SELECT id FROM requests WHERE record=? LIMIT 1',id)) fail('The type of a record linked to a request cannot be changed.',409);
      run('UPDATE records SET person=?,type=?,date=?,book=?,page=?,entry=?,minister=?,detail=? WHERE id=?',...fields,id);
      audit(user,'Updated record',record.type + ' #' + id,id);
      return {id};
    });
    if (method === 'DELETE') return transaction(() => {
      admin(user);
      if (get('SELECT id FROM requests WHERE record=?',id)) fail('This record is linked to a certificate request.',409);
      run('DELETE FROM records WHERE id=?',id);
      audit(user,'Deleted record',record.type + ' #' + id,id);
      return {id};
    });
  }

  if (path === '/requests' && method === 'GET') return all('SELECT * FROM requests ORDER BY id DESC')
    .filter(r => (!type || r.type===type) && (!status || r.status===status) && listRange(r.received,from,to) && folded([r.ref,r.requester,r.subject].join(' ')).includes(search));
  if (path === '/requests' && method === 'POST') return transaction(() => {
    const ref = 'REQ-' + randomBytes(6).toString('hex').toUpperCase();
    const id = run('INSERT INTO requests(ref,requester,subject,type,received,notes) VALUES(?,?,?,?,?,?)',
      ref,clean(body.requester,'Requester',true),clean(body.subject,'Name on record',true),checkType(body.type),today(),clean(body.notes,'Notes',false,600)).lastInsertRowid;
    audit(user,'Received request',ref,id);
    return {id,ref};
  });
  const requestId = path.match(/^\/requests\/(\d+)(?:\/(pdf))?$/);
  if (requestId) {
    const id = Number(requestId[1]);
    const request = take(requestDetails(id));
    if (method === 'GET' && requestId[2]) {
      const issued = get('SELECT * FROM certificates WHERE request=?',id);
      const record = issued ? JSON.parse(issued.snapshot) : take(recordDetails(request.record),'Link a source record first.');
      audit(user,issued ? 'Opened issued certificate' : 'Previewed certificate',request.ref,id);
      return {pdf:certificatePDF(record,issued)};
    }
    if (method === 'GET') {
      audit(user,'Viewed request',request.ref,id);
      return {request,record:request.record ? recordDetails(request.record) : null,history:all("SELECT * FROM audit WHERE entity=? AND target=? ORDER BY id DESC LIMIT 25",id,request.ref)};
    }
    if (method === 'PUT' && !requestId[2]) return transaction(() => {
      const notes = clean(body.notes,'Notes',false,600);
      const next = body.status || request.status;
      const record = body.record ? take(recordDetails(Number(body.record)),'Choose an existing record.') : null;
      if (record && record.type !== request.type) fail('Choose a record of the requested type.');
      if (request.number && request.record !== (record?.id ?? null)) fail('An issued certificate must retain its source record.');
      if (next !== request.status && states.indexOf(next) !== states.indexOf(request.status) + 1) fail('Choose the next step in the request workflow.');
      if (next === 'Ready' && request.status !== 'Ready') {
        if (!record || body.verified !== true) fail('Review and confirm the source record before issuance.');
        const number = 'CERT-' + today().slice(0,4) + '-' + randomBytes(5).toString('hex').toUpperCase();
        run('INSERT INTO certificates(request,number,issued,actor,snapshot) VALUES(?,?,?,?,?)',id,number,iso(),user.id,JSON.stringify(record));
        audit(user,'Issued certificate ' + number,request.ref,id);
      }
      const released = next === 'Released' ? request.released || iso() : null;
      run('UPDATE requests SET status=?,record=?,notes=?,released=? WHERE id=?',next,record?.id ?? null,notes,released,id);
      audit(user,next === request.status ? 'Updated request' : 'Changed status to ' + next,request.ref,id);
      return {id,status:next};
    });
  }

  if (path === '/reports' && method === 'GET') {
    const days = Math.max(1,Math.min(366,Number(query.get('days')) || 30));
    const start = from || new Date(Date.parse(today() + 'T00:00:00Z')-(days-1)*86400000).toISOString().slice(0,10);
    const end = to || today();
    return {from:start,to:end,
      requests:all('SELECT * FROM requests WHERE received BETWEEN ? AND ? ORDER BY received DESC',start,end),
      issuance:all('SELECT c.number,c.issued,r.ref,r.type,u.name AS staff FROM certificates c JOIN requests r ON r.id=c.request JOIN users u ON u.id=c.actor WHERE date(c.issued,\'+8 hours\') BETWEEN ? AND ? ORDER BY c.issued DESC',start,end),
      counts:all('SELECT type,count(*) AS count FROM records WHERE date BETWEEN ? AND ? GROUP BY type',start,end)
    };
  }
  if (path === '/users') {
    admin(user);
    if (method === 'GET') return all('SELECT id,name,email,role,active,verification,must_reset FROM users ORDER BY id');
    if (method === 'POST') return transaction(() => {
      const name = clean(body.name,'Full name',true);
      const email = validEmail(body.email);
      const role = ['Administrator','Parish Staff'].includes(body.role) ? body.role : fail('Select a role.');
      const verification = body.simulate === 'pass' ? 'Simulated verification passed' : 'Awaiting administrator review';
      const id = run('INSERT INTO users(name,email,password,role,verification,must_reset) VALUES(?,?,?,?,?,1)',name,email,passwordHash(validPassword(body.password)),role,verification).lastInsertRowid;
      audit(user,'Created staff account',email,id);
      audit(user,'Demo identity result',verification,id);
      return {id};
    });
  }
  const userId = path.match(/^\/users\/(\d+)$/);
  if (userId && method === 'PUT') {
    admin(user);
    return transaction(() => {
      const id = Number(userId[1]);
      const account = take(get('SELECT * FROM users WHERE id=?',id));
      if (body.action === 'deactivate' && id === user.id) fail('You cannot deactivate your own account.');
      if (body.action === 'activate' || body.action === 'deactivate') {
        run('UPDATE users SET active=? WHERE id=?',body.action === 'activate' ? 1 : 0,id);
        if (body.action === 'deactivate') run('DELETE FROM sessions WHERE user_id=?',id);
      } else if (body.action === 'approve' || body.action === 'reject') {
        run('UPDATE users SET verification=? WHERE id=?',body.action === 'approve' ? 'Approved by administrator' : 'Rejected by administrator',id);
        if (body.action === 'reject') run('DELETE FROM sessions WHERE user_id=?',id);
      } else if (body.action === 'reset') {
        run('UPDATE users SET password=?,must_reset=1 WHERE id=?',passwordHash(validPassword(body.password)),id);
        run('DELETE FROM sessions WHERE user_id=?',id);
      } else fail('Choose an account action.');
      audit(user,'Account action ' + body.action,account.email,id);
      return {id};
    });
  }
  if (path === '/audit' && method === 'GET') {
    admin(user);
    return all('SELECT * FROM audit ORDER BY id DESC LIMIT 300').filter(item => folded([item.actor,item.action,item.target].join(' ')).includes(search));
  }
  if (path === '/backups') {
    admin(user);
    const file = join(data,'latest.sqlite');
    if (method === 'GET') return {exists:existsSync(file),schedule:'Daily while the demo server is running'};
    if (method === 'POST') {
      audit(user,'Created backup','Local database snapshot');
      return writeBackup();
    }
  }
  if (path === '/backups/restore' && method === 'POST') {
    admin(user);
    if (body.confirm !== 'RESTORE') fail('Type RESTORE to confirm.');
    const file = join(data,'latest.sqlite');
    if (!existsSync(file)) fail('Create a backup first.',404);
    // Restore domain data while preserving the current accounts, sessions, and audit trail.
    db.prepare('ATTACH DATABASE ? AS saved').run(file);
    try {
      transaction(() => {
        for (const table of ['certificates','requests','records','parishioners']) db.exec('DELETE FROM main.' + table);
        for (const table of ['parishioners','records','requests','certificates']) db.exec('INSERT INTO main.' + table + ' SELECT * FROM saved.' + table);
        audit(user,'Restored backup','Parishioners, records, requests and certificates');
      });
    } finally {
      db.exec('DETACH DATABASE saved');
    }
    return {ok:true};
  }
  fail('This page could not be found.',404);
}

const assets = {'/':['index.html','text/html; charset=utf-8'],'/app.js':['app.js','text/javascript; charset=utf-8'],'/styles.css':['styles.css','text/css; charset=utf-8']};
const headers = {
  'Cache-Control':'no-store','X-Content-Type-Options':'nosniff','Referrer-Policy':'no-referrer',
  'Content-Security-Policy':"default-src 'self'; style-src 'self'; script-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"
};
const cookie = (value) => sessionsCookie + '=' + value + '; HttpOnly; SameSite=Strict; Path=/' + (webHost ? '; Secure' : '') + (value ? '' : '; Max-Age=0');
const json = (res,status,value,extra={}) => { res.writeHead(status,{...headers,'Content-Type':'application/json; charset=utf-8',...extra}); res.end(JSON.stringify(value)); };
async function readBody(req) {
  if (!(req.headers['content-type'] || '').startsWith('application/json')) fail('Send JSON data.',415);
  const chunks = [];
  let size = 0;
  for await (const chunk of req) {
    size += chunk.length;
    if (size > 24000) fail('This submission is too large.',413);
    chunks.push(chunk);
  }
  try {
    const body = JSON.parse(Buffer.concat(chunks));
    if (!body || Array.isArray(body) || typeof body !== 'object') fail('Send a JSON object.');
    return body;
  } catch { fail('Form data could not be read.'); }
}
seed();
if (hosted && !hosted.initialized) await hosted.save(db);
const server = createServer(async (req,res) => {
  try {
    const url = new URL(req.url,'http://localhost');
    if (req.method === 'GET' && assets[url.pathname]) {
      const [file,contentType] = assets[url.pathname];
      res.writeHead(200,{...headers,'Content-Type':contentType});
      res.end(readFileSync(join(root,file)));
      return;
    }
    if (!url.pathname.startsWith('/api/')) fail('This page could not be found.',404);
    const mutate = req.method !== 'GET';
    if (mutate && req.headers.origin && req.headers.origin !== (webHost || 'http://' + req.headers.host)) fail('This request came from a different site.',403);
    const body = mutate ? await readBody(req) : {};
    const token = (req.headers.cookie || '').split(/;\s*/).find(value => value.startsWith(sessionsCookie + '='))?.split('=')[1];
    const work = async () => {
      const before = get('SELECT total_changes() AS count').count;
      const user = token ? get('SELECT u.* FROM users u JOIN sessions s ON s.user_id=u.id WHERE s.token=? AND s.seen>? AND u.active=1',hash(token),Date.now()-1800000) : null;
      if (user) run('UPDATE sessions SET seen=? WHERE token=?',Date.now(),hash(token));
      let response;
      let routeError;
      try { response = await route(req.method,url.pathname.slice(4),url.searchParams,user,body,token); }
      catch (error) { routeError = error; }
      if (hosted && before !== get('SELECT total_changes() AS count').count) {
        try { await hosted.save(db,req.method === 'POST' && url.pathname === '/api/backups'); }
        catch (error) {
          console.error('Hosted checkpoint failed:',error.message);
          setTimeout(()=>process.exit(1),100).unref();
          fail('The database is reconnecting. Try again shortly.',503);
        }
      }
      if (routeError) throw routeError;
      return response;
    };
    const result = await (hosted ? hosted.ordered(work) : work());
    if (result?.pdf) {
      res.writeHead(200,{...headers,'Content-Type':'application/pdf','Content-Disposition':'inline; filename="sample-parish-certificate.pdf"'});
      res.end(result.pdf);
    } else if (result && Object.hasOwn(result,'cookie')) json(res,200,result.data,{'Set-Cookie':cookie(result.cookie)});
    else json(res,200,result);
  } catch (error) {
    const constraint = String(error.message).includes('UNIQUE constraint failed');
    if (!error.status && !constraint) console.error(error);
    json(res,error.status || (constraint ? 409 : 500),{error:error.status ? error.message : constraint ? 'An entry with the same identifying information already exists.' : 'The parish office service could not complete this action.'});
  }
});
export { db, server };
if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const scheduleBackup = async () => {
    await writeBackup();
    if (hosted) await hosted.save(db,true);
  };
  const timer = setInterval(() => (hosted ? hosted.ordered(scheduleBackup) : scheduleBackup()).catch(console.error),86400000);
timer.unref();
server.listen(Number(process.env.PORT || 4310),webHost ? '0.0.0.0' : '127.0.0.1',() => console.log('Parish Records running at http://127.0.0.1:' + server.address().port));
}
