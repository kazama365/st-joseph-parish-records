import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.*;
import org.bouncycastle.crypto.generators.SCrypt;
import javax.crypto.Cipher;
import javax.crypto.spec.*;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.sql.*;
import java.text.Normalizer;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

public final class Parish {
    static final ObjectMapper JSON = new ObjectMapper();
    static final SecureRandom RANDOM = new SecureRandom();
    static final ZoneId MANILA = ZoneId.of("Asia/Manila");
    static final List<String> TYPES = List.of("Baptism","Confirmation","Marriage","Death");
    static final List<String> STATES = List.of("Pending","Processing","Ready","Released");
    static final String ADMIN = "Administrator", STAFF = "Parish Staff";
    static final int FILE_LIMIT = 2 * 1024 * 1024, TOTAL_LIMIT = 20 * 1024 * 1024;
    static final long ID_REVIEW_WINDOW = Duration.ofDays(7).toMillis();
    static final long ID_SETUP_WINDOW = Duration.ofDays(3).toMillis();
    static final String[] DOMAIN = {"parishioners","records","requests","certificates","request_verifications","record_files","priest_slots","appointments","visitor_appointments","visitor_requests"};
    final Path folder, database, backup;
    final Connection db;
    final Hosted hosted;
    final Passkeys passkeys;
    final Passkeys visitorPasskeys;
    final String demoPassword;
    record Reply(Object data, String token, String ticket) {}
    record VisitorReply(String token,String ticket) {}
    record FileBytes(byte[] bytes,String type,String name,boolean inline) {}
    record User(long id,String name,String email,String role,int mustReset) {}
    static final class Problem extends RuntimeException {
        final int status;
        Problem(int status,String message) { super(message); this.status=status; }
    }
    @FunctionalInterface interface Change { Object apply() throws Exception; }

    Parish() throws Exception {
        var databaseUrl=System.getenv("DATABASE_URL");
        hosted=databaseUrl==null || databaseUrl.isBlank()?null:new Hosted(databaseUrl,env("PARISH_SNAPSHOT_KEY",""));
        if (System.getenv("RENDER_EXTERNAL_URL")!=null && (hosted==null || System.getenv("PARISH_DEMO_PASSWORD")==null)) {
            throw new IllegalStateException("Host database, snapshot key and demo password are required.");
        }
        demoPassword=env("PARISH_DEMO_PASSWORD","ParishDemo!26");
        folder=hosted==null?Path.of(env("PARISH_DATA_DIR","data")).toAbsolutePath():Files.createTempDirectory("parish-db-");
        Files.createDirectories(folder);
        database=folder.resolve("parish.sqlite");
        backup=folder.resolve("latest.sqlite");
        if(hosted!=null) hosted.load(database,backup);
        db=DriverManager.getConnection("jdbc:sqlite:"+database);
        exec("PRAGMA journal_mode=WAL");
        exec("PRAGMA secure_delete=ON");
        exec("PRAGMA busy_timeout=3000");
        String schema = Files.readString(Path.of(env("PARISH_SCHEMA","schema.sql"))).replace("\uFEFF","");
        for(String statement:schema.split(";")) if(!statement.isBlank()) exec(statement);
        passkeys=new Passkeys(this,false);
        visitorPasskeys=new Passkeys(this,true);
        seed();
        if(hosted!=null && hosted.revision==0) save(false);
    }

    static String env(String key,String fallback) { return Objects.requireNonNullElse(System.getenv(key),fallback); }
    static String now() { return Instant.now().toString(); }
    static String day() { return LocalDate.now(MANILA).toString(); }
    static byte[] random(int size) { var bytes=new byte[size]; RANDOM.nextBytes(bytes); return bytes; }
    static String hex(byte[] bytes) { return HexFormat.of().formatHex(bytes); }
    static byte[] sha(String value) throws Exception { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); }
    static String passwordHash(String password,String salt) {
        return salt+":"+hex(SCrypt.generate(password.getBytes(StandardCharsets.UTF_8),salt.getBytes(StandardCharsets.UTF_8),16384,8,1,64));
    }
    static String passwordHash(String password) { return passwordHash(password,hex(random(16))); }
    static boolean checkPassword(String value,String stored) {
        return value.length()<=128 && MessageDigest.isEqual(passwordHash(value,stored.split(":")[0]).getBytes(StandardCharsets.UTF_8),stored.getBytes(StandardCharsets.UTF_8));
    }
    static Map<String,Object> object(Object... pairs) {
        var map=new LinkedHashMap<String,Object>();
        for(int i=0;i<pairs.length;i+=2) map.put((String)pairs[i],pairs[i+1]);
        return map;
    }
    static String str(Map<String,Object> map,String key) { return Objects.toString(map.get(key),""); }
    static long num(Object value) { try{return Long.parseLong(Objects.toString(value,""));}catch(NumberFormatException e){return 0;} }
    static boolean yes(Map<String,Object> map,String key) { return Boolean.TRUE.equals(map.get(key)); }
    static Problem fail(int status,String message) { return new Problem(status,message); }
    static <T> T require(T value,String message) { if(value==null) throw fail(404,message); return value; }
    static void admin(User user) { if(!ADMIN.equals(user.role)) throw fail(403,"Administrator access is required."); }
    static String text(Map<String,Object> body,String key,String label,boolean required,int max) {
        String value=str(body,key).strip();
        if(required && value.isEmpty()) throw fail(400,label+" is required.");
        if(value.length()>max) throw fail(400,label+" is too long.");
        return value;
    }
    static String email(Map<String,Object> body) {
        String mail=text(body,"email","Email",true,160).toLowerCase(Locale.ROOT);
        if(!mail.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")) throw fail(400,"Enter a valid email address.");
        return mail;
    }
    static String password(Map<String,Object> body) {
        String pass=str(body,"password");
        if(pass.length()<8 || pass.length()>128 || !pass.matches("(?s).*[A-Z].*") || !pass.matches("(?s).*\\d.*") || !pass.matches("(?s).*[^a-zA-Z0-9\\s].*"))
            throw fail(400,"Use 8–128 characters with an uppercase letter, a number, and a special character.");
        return pass;
    }
    static String date(Map<String,Object> body,String key) {
        String value=str(body,key);
        try { if(value.length()!=10) throw new IllegalArgumentException(); return LocalDate.parse(value).toString(); }
        catch(Exception e) { throw fail(400,"Enter a valid "+key+" date."); }
    }
    static String type(Map<String,Object> body) {
        String type=str(body,"type");
        if(!TYPES.contains(type)) throw fail(400,"Choose a certificate or record type.");
        return type;
    }
    static String fold(Object value) { return Normalizer.normalize(Objects.toString(value,""),Normalizer.Form.NFD).replaceAll("\\p{M}+","").toLowerCase(Locale.ROOT); }
    static boolean find(Map<String,Object> row,String query,String... keys) {
        return Arrays.stream(keys).anyMatch(key->fold(row.get(key)).contains(query));
    }
    static boolean matches(Map<String,Object> row,String key,String filter) { return filter==null || filter.isBlank() || filter.equals(str(row,key)); }
    static boolean inRange(String value,String from,String to) {
        return (from==null || from.isBlank() || value.compareTo(from)>=0) && (to==null || to.isBlank() || value.compareTo(to)<=0);
    }
    void exec(String sql) throws SQLException { try(var s=db.createStatement()){s.execute(sql);} }
    PreparedStatement statement(String sql,Object... values) throws SQLException {
        var s=db.prepareStatement(sql);
        for(int i=0;i<values.length;i++) s.setObject(i+1,values[i]);
        return s;
    }
    List<Map<String,Object>> rows(String sql,Object... values) throws SQLException {
        try(var s=statement(sql,values);var data=s.executeQuery()){
            var result=new ArrayList<Map<String,Object>>();
            var meta=data.getMetaData();
            while(data.next()){
                var row=new LinkedHashMap<String,Object>();
                for(int i=1;i<=meta.getColumnCount();i++) row.put(meta.getColumnLabel(i),data.getObject(i));
                result.add(row);
            }
            return result;
        }
    }
    Map<String,Object> row(String sql,Object... values) throws SQLException {
        var result=rows(sql,values);
        return result.isEmpty()?null:result.getFirst();
    }
    int run(String sql,Object... values) throws SQLException { try(var s=statement(sql,values)){return s.executeUpdate();} }
    long insert(String sql,Object... values) throws SQLException {
        run(sql,values);
        return num(row("SELECT last_insert_rowid() AS id").get("id"));
    }
    Object atomic(Change change) throws Exception {
        db.setAutoCommit(false);
        try { var result=change.apply(); db.commit(); return result; }
        catch(Exception e){db.rollback();throw e;}
        finally{db.setAutoCommit(true);}
    }
    void audit(User user,String action,String target,long entity) throws SQLException {
        audit(user.name,action,target,entity);
    }
    void audit(String actor,String action,String target,long entity) throws SQLException {
        run("INSERT INTO audit(at,actor,action,target,entity) VALUES(?,?,?,?,?)",now(),actor,action,target,entity==0?null:entity);
    }
    Map<String,Object> record(long id) throws SQLException {
        return row("SELECT r.*,p.name,p.birth FROM records r JOIN parishioners p ON p.id=r.person WHERE r.id=?",id);
    }
    Map<String,Object> request(long id) throws SQLException {
        return row("SELECT r.*,c.number,c.issued,EXISTS(SELECT 1 FROM visitor_requests v WHERE v.request=r.id) AS from_portal FROM requests r LEFT JOIN certificates c ON c.request=r.id WHERE r.id=?",id);
    }
    Map<String,Object> receiveRequest(Map<String,Object> body,String requester,String notes,String actor) throws SQLException {
        String ref="REQ-"+hex(random(6)).toUpperCase(Locale.ROOT);
        long key=insert("INSERT INTO requests(ref,requester,subject,type,received,notes) VALUES(?,?,?,?,?,?)",ref,
            requester,text(body,"subject","Name on record",true,160),type(body),day(),notes);
        audit(actor,"Received request",ref,key);
        return object("id",key,"ref",ref);
    }
    User user(Map<String,Object> row) {
        return new User(num(row.get("id")),str(row,"name"),str(row,"email"),str(row,"role"),(int)num(row.get("must_reset")));
    }
    User session(String token) throws Exception {
        if(token==null || !token.matches("[a-f0-9]{64}")) return null;
        var row=row("SELECT u.* FROM users u JOIN sessions s ON u.id=s.user_id JOIN session_passkeys p ON p.token=s.token WHERE s.token=? AND u.active=1 AND s.seen>?",hex(sha(token)),System.currentTimeMillis()-1800000);
        if(row==null) return null;
        run("UPDATE sessions SET seen=? WHERE token=? AND seen<?",System.currentTimeMillis(),hex(sha(token)),System.currentTimeMillis()-60000);
        return user(row);
    }
    boolean identityAllowed(Map<String,Object> account) throws SQLException {
        String email=str(account,"email"), status=str(account,"verification");
        if(List.of("admin@parish.test","staff@parish.test").contains(email) && status.equals("Simulated verification passed")) return true;
        return status.equals("Approved by administrator") && row("SELECT 1 FROM staff_id_reviews WHERE user_id=?",account.get("id"))!=null;
    }
    Reply openVerifiedSession(User user) throws Exception {
        String token=hex(random(32)), digest=hex(sha(token));
        run("DELETE FROM sessions WHERE seen<?",System.currentTimeMillis()-1800000);
        run("INSERT INTO sessions VALUES(?,?,?)",digest,user.id,System.currentTimeMillis());
        run("INSERT INTO session_passkeys VALUES(?)",digest);
        audit(user,"Signed in with a device passkey","Staff sign-in",user.id);
        return new Reply(user,token,"");
    }

    void seed() throws Exception {
        if(row("SELECT id FROM users LIMIT 1")!=null) return;
        atomic(()->{
            long admin=insert("INSERT INTO users(name,email,password,role,verification) VALUES(?,?,?,?,?)","Demo Administrator","admin@parish.test",passwordHash(demoPassword),ADMIN,"Simulated verification passed");
            insert("INSERT INTO users(name,email,password,role,verification) VALUES(?,?,?,?,?)","Demo Parish Staff","staff@parish.test",passwordHash(demoPassword),STAFF,"Simulated verification passed");
            String[] names={"María Elena Dela Cruz","Gabriel Mendoza","Sofia Ramos","José Navarro","Isabel Santos","Mateo Rivera","Lucia Garcia","Ana Reyes"};
            for(int i=0;i<names.length;i++){
                var kind=TYPES.get(i%4);
                long person=insert("INSERT INTO parishioners(name,birth,address,contact) VALUES(?,?,?,?)",names[i],"1998-07-14","Alaminos City","");
                long record=insert("INSERT INTO records(person,type,date,book,page,entry,minister,detail) VALUES(?,?,?,?,?,?,?,?)",person,kind,"2025-0"+(i+1)+"-14","A",""+(i+1),"01","Demo Parish Minister","");
                if(i>=5) continue;
                String status=List.of("Pending","Processing","Ready","Pending","Pending").get(i);
                long request=insert("INSERT INTO requests(ref,requester,subject,type,status,received,record,notes) VALUES(?,?,?,?,?,?,?,?)","REQ-DEMO-00"+(i+1),names[i],names[i],kind,status,day(),i==1 || i==2?record:null,"");
                if(i==2) issue(request,record(record),admin,"CERT-DEMO-001");
            }
            return null;
        });
    }
    long count(String sql) throws SQLException { return num(row(sql).get("n")); }
    void issue(long request,Map<String,Object> record,long actor,String number) throws Exception {
        String issued=now();
        run("INSERT INTO certificates(request,number,issued,actor,snapshot) VALUES(?,?,?,?,?)",request,number,issued,actor,JSON.writeValueAsString(record));
        run("INSERT INTO record_files(record,request,name,mime,content,created_at,created_by) VALUES(?,?,?,?,?,?,?)",
            record.get("id"),request,number+".pdf","application/pdf",pdf(record,number,issued),issued,actor);
    }
    static byte[] pdf(Map<String,Object> record,String number,String issued) {
        String[] lines={"St. Joseph Cathedral Parish","Alaminos City, Pangasinan",str(record,"type")+" Certificate","DEMONSTRATION SAMPLE",
            "Name in parish register: "+str(record,"name"),"Record date: "+str(record,"date"),"Minister: "+str(record,"minister"),
            "Register: "+str(record,"book")+" / "+str(record,"page")+" / "+str(record,"entry"),
            "Certificate number: "+(number==null?"Preview":number),"Issue date: "+(issued==null?"Pending issuance":issued.substring(0,10))};
        var contents=new StringBuilder("0.64 0.48 0.21 RG 1.4 w 42 42 511 758 re S\n0.09 0.17 0.27 rg\n");
        int[] positions={750,719,647,590,516,463,418,373,318,272};
        int[] sizes={25,15,25,25,17,15,15,15,15,15};
        for(int i=0;i<lines.length;i++){
            contents.append("BT /F1 ").append(sizes[i]).append(" Tf 75 ").append(positions[i]).append(" Td <")
                .append(hex(lines[i].getBytes(StandardCharsets.ISO_8859_1))).append("> Tj ET\n");
        }
        String[] objects={"<< /Type /Catalog /Pages 2 0 R >>","<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
            "<< /Length "+contents.length()+" >>\nstream\n"+contents+"endstream"};
        var out=new StringBuilder("%PDF-1.4\n");
        var offsets=new ArrayList<Integer>();
        for(int i=0;i<objects.length;i++){offsets.add(out.length());out.append(i+1).append(" 0 obj\n").append(objects[i]).append("\nendobj\n");}
        int xref=out.length();
        out.append("xref\n0 6\n0000000000 65535 f \n");
        for(var pos:offsets) out.append(String.format(Locale.ROOT,"%010d 00000 n \n",pos));
        return out.append("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n").append(xref).append("\n%%EOF\n").toString().getBytes(StandardCharsets.US_ASCII);
    }

    Object route(String method,String path,Map<String,String> query,Map<String,Object> body,User user,String token,String ticket) throws Exception {
        if(path.equals("/health") && method.equals("GET")) return object("ready",true);
        if(path.equals("/me") && method.equals("GET")) return user;
        if(path.startsWith("/passkey/")) return passkeys.route(method,path,body,ticket);
        if(path.equals("/login") && method.equals("POST")){
            var account=row("SELECT * FROM users WHERE email=?",email(body));
            if(account==null || num(account.get("active"))!=1 || !checkPassword(str(body,"password"),str(account,"password")))
                throw fail(401,"Check your email and password.");
            var current=user(account);
            if(!identityAllowed(account)){
                audit(current,"ID review required","Staff sign-in",current.id);
                throw fail(403,"An administrator must check your staff ID before you can sign in.");
            }
            return atomic(()->{
                if(token!=null) run("DELETE FROM sessions WHERE token=?",hex(sha(token)));
                return new Reply(null,"",passkeys.start(current.id));
            });
        }
        if(user==null) throw fail(401,"Sign in to continue.");
        if(path.equals("/logout") && method.equals("POST")){
            run("DELETE FROM sessions WHERE token=?",hex(sha(token)));
            passkeys.clear(ticket);
            return new Reply(null,"","");
        }
        if(path.equals("/password") && method.equals("POST")){
            String newPassword=password(body);
            var account=row("SELECT password FROM users WHERE id=?",user.id);
            if(!checkPassword(str(body,"current"),str(account,"password"))) throw fail(403,"Enter the correct current password.");
            return atomic(()->{
                run("UPDATE users SET password=?,must_reset=0 WHERE id=?",passwordHash(newPassword),user.id);
                run("DELETE FROM sessions WHERE user_id=? AND token<>?",user.id,hex(sha(token)));
                audit(user,"Changed password","Staff account",user.id);
                return object("ok",true);
            });
        }
        if(user.mustReset==1) throw fail(403,"Change your temporary password to continue.");
        if(path.equals("/notifications") || path.equals("/notifications/count"))
            return notifications(method,path,body,"office",user.id,ADMIN.equals(user.role)?1:0,-1);
        if(path.equals("/dashboard") && method.equals("GET"))
            return object("parishioners",count("SELECT count(*) n FROM parishioners"),"records",count("SELECT count(*) n FROM records"),
                "pending",count("SELECT count(*) n FROM requests WHERE status='Pending'"),"ready",count("SELECT count(*) n FROM requests WHERE status='Ready'"),
                "requests",rows("SELECT * FROM requests WHERE status<>'Released' ORDER BY id DESC LIMIT 6"));
        String search=fold(query.get("q")), type=query.get("type"), status=query.get("status"), from=query.get("from"), to=query.get("to");
        String[] parts=path.split("/");
        String section=parts[1];
        long id=parts.length>2?num(parts[2]):0;
        String action=parts.length>3?parts[3]:"";
        if(section.equals("parishioners")){
            if(id==0 && method.equals("GET")) return rows("SELECT * FROM parishioners ORDER BY name COLLATE NOCASE").stream()
                .filter(r->find(r,search,"name","address")).toList();
            if(id==0 && method.equals("POST")) return atomic(()->{
                var values=personFields(body);
                long key=insert("INSERT INTO parishioners(name,birth,address,contact) VALUES(?,?,?,?)",values);
                audit(user,"Added parishioner",Objects.toString(values[0]),key);
                return object("id",key);
            });
            var person=require(row("SELECT * FROM parishioners WHERE id=?",id),"Parishioner not found.");
            if(method.equals("GET")){
                audit(user,"Viewed parishioner",str(person,"name"),id);
                return object("person",person,"records",rows("SELECT * FROM records WHERE person=? ORDER BY date DESC",id));
            }
            if(method.equals("PUT")) return atomic(()->{
                var values=personFields(body);
                run("UPDATE parishioners SET name=?,birth=?,address=?,contact=? WHERE id=?",withId(values,id));
                if(!values[0].equals(person.get("name")) || !values[1].equals(person.get("birth")))
                    run("DELETE FROM request_verifications WHERE record IN (SELECT id FROM records WHERE person=?) AND request IN (SELECT id FROM requests WHERE status='Processing')",id);
                audit(user,"Updated parishioner",str(person,"name"),id);
                return object("id",id);
            });
            if(method.equals("DELETE")) return atomic(()->{
                admin(user);
                if(row("SELECT id FROM records WHERE person=? LIMIT 1",id)!=null) throw fail(409,"This profile has linked records.");
                run("DELETE FROM parishioners WHERE id=?",id); audit(user,"Deleted parishioner",str(person,"name"),id);
                return object("id",id);
            });
        }
        if(section.equals("records")){
            if(id==0 && method.equals("GET")) return rows("SELECT r.*,p.name,(r.book||'/'||r.page||'/'||r.entry) reference FROM records r JOIN parishioners p ON p.id=r.person ORDER BY r.date DESC,r.id DESC")
                .stream().filter(r->matches(r,"type",type)&&inRange(str(r,"date"),from,to)&&find(r,search,"name","id","book","page","entry","reference")).toList();
            if(id==0 && method.equals("POST")) return saveRecord(body,user,0,null);
            var record=require(record(id),"Parish record not found.");
            if(action.equals("files")){
                if(method.equals("POST") && parts.length==4) return storeFile(body,user,id);
                if(method.equals("GET") && parts.length==5){
                    long fileId=num(parts[4]);
                    var file=require(row("SELECT name,mime,content FROM record_files WHERE id=? AND record=?",fileId,id),"Document not found.");
                    audit(user,"Downloaded record file","Record #"+id+" / file #"+fileId,id);
                    return new FileBytes((byte[])file.get("content"),str(file,"mime"),str(file,"name"),false);
                }
                throw fail(404,"Document not found.");
            }
            if(method.equals("GET")){
                audit(user,"Viewed record",str(record,"type")+" #"+id,id);
                return object("record",record,"files",rows("SELECT id,name,mime,created_at,request FROM record_files WHERE record=? ORDER BY id DESC",id),
                    "olderCertificates",rows("SELECT c.number,c.request,c.issued FROM certificates c JOIN requests r ON r.id=c.request WHERE r.record=? AND NOT EXISTS (SELECT 1 FROM record_files f WHERE f.request=c.request)",id),
                    "history",rows("SELECT * FROM audit WHERE entity=? AND action IN ('Added record','Updated record') ORDER BY id DESC",id));
            }
            if(method.equals("PUT")) return saveRecord(body,user,id,record);
            if(method.equals("DELETE")) return atomic(()->{
                admin(user);
                if(row("SELECT id FROM requests WHERE record=? LIMIT 1",id)!=null || row("SELECT id FROM record_files WHERE record=? LIMIT 1",id)!=null)
                    throw fail(409,"This record has a linked request or saved document.");
                run("DELETE FROM records WHERE id=?",id); audit(user,"Deleted record","Record #"+id,id);
                return object("id",id);
            });
        }
        if(section.equals("requests")){
            if(id==0 && method.equals("GET")) return rows("SELECT * FROM requests ORDER BY id DESC").stream()
                .filter(r->matches(r,"type",type)&&matches(r,"status",status)&&inRange(str(r,"received"),from,to)&&find(r,search,"ref","requester","subject")).toList();
            if(id==0 && method.equals("POST")) return atomic(()->receiveRequest(body,text(body,"requester","Requester",true,160),text(body,"notes","Notes",false,600),user.name));
            var request=require(request(id),"Request not found.");
            long linked=num(request.get("record"));
            String ref=str(request,"ref"), current=str(request,"status");
            var verification=row("SELECT v.*,u.name AS staff FROM request_verifications v JOIN users u ON u.id=v.verified_by WHERE v.request=? AND v.record=?",id,linked);
            if(action.equals("verify") && method.equals("POST")) return atomic(()->{
                if(!current.equals("Processing") || linked==0 || num(body.get("record"))!=linked) throw fail(409,"Save the source record and start processing before verification.");
                String basis=str(body,"basis");
                if(!yes(body,"identityChecked") || !yes(body,"recordChecked") || !List.of("Self","Authorized representative").contains(basis))
                    throw fail(400,"Confirm identity, authorization, and the matching parish record.");
                run("INSERT OR REPLACE INTO request_verifications VALUES(?,?,?,?,?)",id,linked,basis,now(),user.id);
                audit(user,"Verified confidential request",ref,id);
                return object("ok",true);
            });
            if(action.equals("pdf") && method.equals("GET")){
                var certificate=row("SELECT * FROM certificates WHERE request=?",id);
                if(certificate==null && verification==null) throw fail(403,"Verify the requester and linked record before previewing.");
                var saved=row("SELECT name,content FROM record_files WHERE request=?",id);
                byte[] bytes;
                String name;
                if(saved!=null){bytes=(byte[])saved.get("content"); name=str(saved,"name");}
                else if(certificate!=null){
                    var snapshot=JSON.readValue(str(certificate,"snapshot"),new TypeReference<Map<String,Object>>(){});
                    bytes=pdf(snapshot,str(certificate,"number"),str(certificate,"issued")); name=str(certificate,"number")+".pdf";
                }else{bytes=pdf(require(record(linked),"Source record not found."),null,null);name="sample-parish-certificate.pdf";}
                audit(user,certificate==null?"Previewed certificate":"Opened issued certificate",ref,id);
                return new FileBytes(bytes,"application/pdf",name,true);
            }
            if(action.isEmpty() && method.equals("GET")){
                audit(user,"Viewed request",ref,id);
                return object("request",request,"record",linked==0?null:record(linked),"verification",verification,
                    "history",rows("SELECT * FROM audit WHERE entity=? AND target=? ORDER BY id DESC LIMIT 25",id,ref));
            }
            if(action.isEmpty() && method.equals("PUT")) return atomic(()->{
                long chosen=num(body.get("record"));
                var source=chosen==0?null:require(record(chosen),"Source record not found.");
                if(source!=null && !str(source,"type").equals(str(request,"type"))) throw fail(400,"Choose a record of the requested type.");
                boolean issued=request.get("number")!=null;
                if(issued && chosen!=linked) throw fail(409,"An issued certificate must retain its source record.");
                String next=str(body,"status").isEmpty()?current:str(body,"status");
                if(!next.equals(current) && STATES.indexOf(next)!=STATES.indexOf(current)+1) throw fail(400,"Choose the next step in the request workflow.");
                if(next.equals("Ready") && !current.equals(next)){
                    if(source==null || verification==null || chosen!=linked) throw fail(403,"Verify the requester and linked record before issuing.");
                    String number="CERT-"+day().substring(0,4)+"-"+hex(random(5)).toUpperCase(Locale.ROOT);
                    issue(id,source,user.id,number);
                    audit(user,"Issued certificate "+number,ref,id);
                }
                String released=(String)request.get("released");
                if(next.equals("Released") && !current.equals(next)){
                    if(!yes(body,"releaseConfirmed")) throw fail(403,"Confirm the recipient’s ID and authorization before release.");
                    released=now();
                }
                if(chosen!=linked) run("DELETE FROM request_verifications WHERE request=?",id);
                run("UPDATE requests SET status=?,record=?,notes=?,released=? WHERE id=?",next,chosen==0?null:chosen,text(body,"notes","Notes",false,600),released,id);
                audit(user,next.equals(current)?"Updated request":"Changed status to "+next,ref,id);
                if(!next.equals(current)){
                    var owner=row("SELECT visitor FROM visitor_requests WHERE request=?",id);
                    if(owner!=null) notifyAccount(num(owner.get("visitor")),false,"documents","Document request "+ref+" is "+(next.equals("Ready")?"ready for pickup":next.toLowerCase(Locale.ROOT))+".");
                }
                return object("id",id,"status",next);
            });
        }
        if(path.equals("/reports") && method.equals("GET")){
            long days=Math.max(1,Math.min(366,num(query.getOrDefault("days","30"))));
            String start=from==null||from.isEmpty()?LocalDate.now(MANILA).minusDays(days-1).toString():from;
            String end=to==null||to.isEmpty()?day():to;
            return object("from",start,"to",end,"requests",rows("SELECT * FROM requests WHERE received BETWEEN ? AND ? ORDER BY received DESC",start,end),
                "issuance",rows("SELECT c.number,c.issued,r.ref,r.type,u.name AS staff FROM certificates c JOIN requests r ON r.id=c.request JOIN users u ON u.id=c.actor WHERE date(c.issued,'+8 hours') BETWEEN ? AND ? ORDER BY c.issued DESC",start,end),
                "counts",rows("SELECT type,count(*) AS count FROM records WHERE date BETWEEN ? AND ? GROUP BY type",start,end));
        }
        if(section.equals("users")){
            admin(user);
            if(id==0 && method.equals("GET")) return rows("SELECT u.id,u.name,u.email,u.role,u.active,u.verification,v.reviewed_at,r.name AS id_reviewer,EXISTS(SELECT 1 FROM staff_passkeys k WHERE k.user_id=u.id) AS has_passkey FROM users u LEFT JOIN staff_id_reviews v ON v.user_id=u.id LEFT JOIN users r ON r.id=v.reviewer ORDER BY u.id");
            if(id==0 && method.equals("POST")) return atomic(()->{
                if(!str(body,"role").isBlank() && !str(body,"role").equals(STAFF)) throw fail(400,"Only Parish Staff accounts can be created here.");
                var name=text(body,"name","Full name",true,160); var mail=email(body);
                String verification="Awaiting administrator review";
                long key=insert("INSERT INTO users(name,email,password,role,verification,must_reset) VALUES(?,?,?,?,?,1)",name,mail,passwordHash(password(body)),STAFF,verification);
                audit(user,"Created staff account pending ID review",mail,key);
                return object("id",key);
            });
            if(id>0 && method.equals("PUT")) return atomic(()->{
                var account=require(row("SELECT * FROM users WHERE id=?",id),"Staff account not found.");
                String op=str(body,"action");
                if(id==user.id) throw fail(400,"You cannot change your own account access here.");
                switch(op){
                    case "activate","deactivate" -> {
                        run("UPDATE users SET active=? WHERE id=?",op.equals("activate")?1:0,id);
                        if(op.equals("deactivate")) { run("DELETE FROM sessions WHERE user_id=?",id); passkeys.revoke(id); }
                    }
                    case "approve","reject" -> {
                        if(op.equals("approve")){
                            if(!yes(body,"staffIdChecked")) throw fail(400,"Confirm that you checked the staff ID in person.");
                            run("INSERT OR REPLACE INTO staff_id_reviews VALUES(?,?,?)",id,user.id,now());
                            run("UPDATE users SET verification='Approved by administrator' WHERE id=?",id);
                        }else{
                            run("DELETE FROM staff_id_reviews WHERE user_id=?",id);
                            run("UPDATE users SET verification='Rejected by administrator' WHERE id=?",id);
                            run("DELETE FROM sessions WHERE user_id=?",id);
                            passkeys.revoke(id);
                        }
                    }
                    case "reset" -> {
                        run("UPDATE users SET password=?,must_reset=1,verification='Awaiting administrator review' WHERE id=?",passwordHash(password(body)),id);
                        run("DELETE FROM sessions WHERE user_id=?",id);
                        run("DELETE FROM staff_id_reviews WHERE user_id=?",id);
                        run("DELETE FROM staff_passkeys WHERE user_id=?",id);
                        passkeys.revoke(id);
                    }
                    default -> throw fail(400,"Choose an account action.");
                }
                audit(user,"Account action "+op,str(account,"email"),id);
                return object("id",id);
            });
        }
        if(path.equals("/user-verification")){
            admin(user);
            if(method.equals("GET")) return rows(
                "SELECT id,name,email,status,created,reviewed_at FROM visitor_id_submissions WHERE created>? ORDER BY (status='Pending') DESC,created DESC LIMIT 100",
                System.currentTimeMillis()-ID_REVIEW_WINDOW);
        }
        if(section.equals("user-verification") && id>0){
            admin(user);
            if(method.equals("GET") && action.equals("photo")){
                var file=require(row("SELECT photo,mime FROM visitor_id_submissions WHERE id=? AND status='Pending' AND created>?",id,System.currentTimeMillis()-ID_REVIEW_WINDOW),
                    "This ID image is no longer available.");
                audit(user,"Viewed submitted ID image","ID review #"+id,id);
                String mime=str(file,"mime");
                return new FileBytes((byte[])file.get("photo"),mime,mime.equals("image/png")?"submitted-id.png":"submitted-id.jpg",true);
            }
            if(method.equals("POST") && action.isEmpty()) return reviewVisitorId(user,id,body);
        }
        if(section.equals("appointments")) return appointments(method,id,action,body,user);
        if(path.equals("/audit") && method.equals("GET")){
            admin(user);
            return rows("SELECT * FROM audit ORDER BY id DESC LIMIT 300").stream().filter(r->find(r,search,"actor","action","target")).toList();
        }
        if(section.equals("backups")){
            admin(user);
            if(path.equals("/backups") && method.equals("GET")) return object("exists",Files.exists(backup));
            if(path.equals("/backups") && method.equals("POST")){
                audit(user,"Created backup","Database snapshot",0);
                snapshot(backup); if(hosted!=null) save(true);
                return object("ok",true);
            }
            if(path.equals("/backups/restore") && method.equals("POST")){
                if(!str(body,"confirm").equals("RESTORE")) throw fail(400,"Type RESTORE to confirm.");
                if(!Files.exists(backup)) throw fail(404,"Create a backup first.");
                try(var attach=statement("ATTACH DATABASE ? AS saved",backup.toString())) { attach.execute(); }
                try {
                    return atomic(()->{
                        for(int i=DOMAIN.length-1;i>=0;i--) exec("DELETE FROM main."+DOMAIN[i]);
                        for(String table:DOMAIN) if(row("SELECT 1 FROM saved.sqlite_master WHERE type='table' AND name=?",table)!=null)
                            exec("INSERT INTO main."+table+" SELECT * FROM saved."+table);
                        audit(user,"Restored backup","Parish records, requests, verifications and documents",0);
                        return object("ok",true);
                    });
                } finally { exec("DETACH DATABASE saved"); }
            }
        }
        throw fail(404,"This page could not be found.");
    }
    Object[] personFields(Map<String,Object> body){
        return new Object[]{text(body,"name","Full name",true,160),date(body,"birth"),text(body,"address","Address",false,240),text(body,"contact","Contact",false,160)};
    }
    static Object[] withId(Object[] items,long id){
        var values=Arrays.copyOf(items,items.length+1); values[items.length]=id; return values;
    }
    Object saveRecord(Map<String,Object> body,User user,long id,Map<String,Object> previous) throws Exception {
        return atomic(()->{
            long person=num(body.get("person")); require(row("SELECT id FROM parishioners WHERE id=?",person),"Choose an existing parishioner.");
            String kind=type(body), date=date(body,"date");
            Object[] values={person,kind,date,text(body,"book","Book",false,160),text(body,"page","Page",false,160),
                text(body,"entry","Entry",false,160),text(body,"minister","Minister",false,160),text(body,"detail","Detail",false,320)};
            if(row("SELECT id FROM records WHERE person=? AND type=? AND date=? AND id<>?",person,kind,date,id)!=null)
                throw fail(409,"A record for this parishioner, type, and date already exists.");
            boolean changed=previous==null || num(previous.get("person"))!=person || !kind.equals(str(previous,"type")) || !date.equals(str(previous,"date"));
            if(changed && !yes(body,"similar") && row("SELECT id FROM records WHERE person=? AND type=? AND id<>? LIMIT 1",person,kind,id)!=null)
                throw fail(409,"Review the similar record and confirm this entry is distinct.");
            long key=id;
            if(id==0) key=insert("INSERT INTO records(person,type,date,book,page,entry,minister,detail) VALUES(?,?,?,?,?,?,?,?)",values);
            else{
                if(!kind.equals(str(previous,"type")) && row("SELECT id FROM requests WHERE record=? LIMIT 1",id)!=null)
                    throw fail(409,"The type of a record linked to a request cannot be changed.");
                run("UPDATE records SET person=?,type=?,date=?,book=?,page=?,entry=?,minister=?,detail=? WHERE id=?",withId(values,id));
                run("DELETE FROM request_verifications WHERE record=? AND request IN (SELECT id FROM requests WHERE status='Processing')",id);
            }
            audit(user,id==0?"Added record":"Updated record",kind+" #"+key,key);
            return object("id",key);
        });
    }
    Object storeFile(Map<String,Object> body,User user,long record) throws Exception {
        return atomic(()->{
            if(!yes(body,"confidentialityAcknowledged")) throw fail(400,"Acknowledge the confidential document warning before uploading.");
            String raw=str(body,"content");
            if(raw.length()>((FILE_LIMIT+2)/3)*4) throw fail(413,"Choose a file up to 2 MB.");
            byte[] content;
            try{content=Base64.getDecoder().decode(raw);}catch(IllegalArgumentException e){throw fail(400,"The upload is not a valid file.");}
            if(content.length==0 || content.length>FILE_LIMIT) throw fail(413,"Choose a file up to 2 MB.");
            String mime, ext;
            if(prefix(content,"255044462d")){mime="application/pdf";ext=".pdf";}
            else if(prefix(content,"89504e470d0a1a0a")){mime="image/png";ext=".png";}
            else if(prefix(content,"ffd8ff")){mime="image/jpeg";ext=".jpg";}
            else throw fail(400,"Only PDF, JPEG, and PNG documents are accepted.");
            if(count("SELECT COALESCE(SUM(length(content)),0) n FROM record_files WHERE request IS NULL")+content.length>TOTAL_LIMIT)
                throw fail(409,"The demo upload storage is full.");
            String filename=text(body,"name","Filename",true,160).replaceAll("[^\\p{L}\\p{N} ._-]","_").replaceFirst("\\.[^.]*$","").replaceAll("^[. ]+|[. ]+$","");
            if(filename.isBlank()) filename="document";
            filename=filename.substring(0,Math.min(filename.length(),100))+ext;
            long file=insert("INSERT INTO record_files(record,name,mime,content,created_at,created_by) VALUES(?,?,?,?,?,?)",record,filename,mime,content,now(),user.id);
            audit(user,"Uploaded record file","Record #"+record+" / file #"+file,record);
            return object("id",file,"name",filename);
        });
    }
    static boolean prefix(byte[] contents,String signature){
        byte[] bytes=HexFormat.of().parseHex(signature);
        return contents.length>=bytes.length && Arrays.equals(contents,0,bytes.length,bytes,0,bytes.length);
    }

    Object appointments(String method,long id,String action,Map<String,Object> body,User user) throws Exception {
        if(method.equals("GET") && id==0) return rows(
            "SELECT s.*,COALESCE(a.id,b.id) AS booking,COALESCE(a.requester,v.name) AS requester,COALESCE(a.purpose,b.purpose) AS purpose,CASE WHEN b.id IS NULL THEN 'staff' ELSE 'visitor' END AS booking_source FROM priest_slots s LEFT JOIN appointments a ON a.slot=s.id AND a.cancelled IS NULL LEFT JOIN visitor_appointments b ON b.slot=s.id AND b.cancelled IS NULL LEFT JOIN visitor_accounts v ON v.id=b.visitor WHERE s.ends>? ORDER BY s.starts,s.priest",
            LocalDateTime.now(MANILA).toString().substring(0,16));
        if(method.equals("POST") && id==0) {
            admin(user);
            return atomic(()->{
                String priest=text(body,"priest","Priest’s name",true,100), starts=slotTime(body,"starts"), ends=slotTime(body,"ends");
                if(starts.compareTo(ends)>=0 || LocalDateTime.parse(starts).isBefore(LocalDateTime.now(MANILA).withSecond(0).withNano(0)))
                    throw fail(400,"Choose a future start time and a later end time.");
                if(row("SELECT id FROM priest_slots WHERE priest=? COLLATE NOCASE AND starts<? AND ends>? LIMIT 1",priest,ends,starts)!=null)
                    throw fail(409,"This priest already has an overlapping slot.");
                long key=insert("INSERT INTO priest_slots(priest,starts,ends,created_by) VALUES(?,?,?,?)",priest,starts,ends,user.id);
                audit(user,"Added priest availability","Appointment slot #"+key,key);
                return object("id",key);
            });
        }
        var slot=require(row("SELECT * FROM priest_slots WHERE id=?",id),"Appointment slot not found.");
        if(method.equals("POST") && action.equals("book")) return atomic(()->{
            if(!LocalDateTime.parse(str(slot,"starts")).isAfter(LocalDateTime.now(MANILA))) throw fail(409,"This slot has already started.");
            if(slotBooked(id)) throw fail(409,"This slot is already booked.");
            long key=insert("INSERT INTO appointments(slot,requester,purpose,booked_at,staff) VALUES(?,?,?,?,?)",id,
                text(body,"requester","Requester",true,160),text(body,"purpose","Purpose",true,240),now(),user.id);
            audit(user,"Booked appointment","Appointment slot #"+id,id);
            return object("id",key);
        });
        if(method.equals("POST") && action.equals("cancel")) return atomic(()->{
            long booking=num(body.get("booking"));
            String table=str(body,"source").equals("visitor")?"visitor_appointments":"appointments";
            if(run("UPDATE "+table+" SET cancelled=? WHERE id=? AND slot=? AND cancelled IS NULL",now(),booking,id)==0)
                throw fail(409,"This booking is no longer active.");
            audit(user,"Cancelled appointment","Appointment slot #"+id,id);
            if(table.equals("visitor_appointments")){
                long owner=num(row("SELECT visitor FROM visitor_appointments WHERE id=?",booking).get("visitor"));
                notifyAccount(owner,false,"appointments","The parish office cancelled your appointment for "+appointmentTime(slot)+".");
            }
            return object("id",id);
        });
        throw fail(404,"Appointment action not found.");
    }
    boolean slotBooked(long id) throws SQLException {
        return row("SELECT 1 FROM appointments WHERE slot=? AND cancelled IS NULL UNION ALL SELECT 1 FROM visitor_appointments WHERE slot=? AND cancelled IS NULL LIMIT 1",id,id)!=null;
    }
    String appointmentTime(Map<String,Object> slot){
        return LocalDateTime.parse(str(slot,"starts")).format(java.time.format.DateTimeFormatter.ofPattern("MMM d, uuuu 'at' h:mm a",Locale.ENGLISH))+" (PH time)";
    }
    void notifyAccount(Long visitor,boolean adminOnly,String category,String message) throws SQLException {
        run("INSERT INTO notifications(visitor,admin_only,category,message,created_at) VALUES(?,?,?,?,?)",visitor,adminOnly?1:0,category,message,now());
    }
    Object notifications(String method,String path,Map<String,Object> body,String accountKind,long accountId,int officeAccess,long visitorId) throws Exception {
        final String audience="((visitor IS NULL AND admin_only<=?) OR visitor=?)";
        var cursor=row("SELECT seen_through FROM notification_reads WHERE account_kind=? AND account_id=?",accountKind,accountId);
        long seen=cursor==null?0:num(cursor.get("seen_through"));
        if(method.equals("GET")){
            long unread=num(row("SELECT COUNT(*) n FROM notifications WHERE "+audience+" AND id>?",officeAccess,visitorId,seen).get("n"));
            if(path.endsWith("/count")) return object("unread",unread);
            var items=rows("SELECT id,category,message,created_at,(id>?) AS unread FROM notifications WHERE "+audience+" ORDER BY id DESC LIMIT 50",seen,officeAccess,visitorId);
            return object("unread",unread,"items",items,"through",items.isEmpty()?0:items.getFirst().get("id"));
        }
        if(method.equals("POST") && !path.endsWith("/count")) return atomic(()->{
            long latest=num(row("SELECT COALESCE(MAX(id),0) n FROM notifications WHERE "+audience+" AND id<=?",officeAccess,visitorId,num(body.get("through"))).get("n"));
            if(latest>seen) run("""
                INSERT INTO notification_reads(account_kind,account_id,seen_through) VALUES(?,?,?)
                ON CONFLICT(account_kind,account_id) DO UPDATE SET seen_through=MAX(seen_through,excluded.seen_through)""",accountKind,accountId,latest);
            return object("ok",true);
        });
        throw fail(404,"Notification action not found.");
    }
    VisitorReply openVerifiedVisitorSession(long visitor) throws Exception {
        String token=hex(random(32)), digest=hex(sha(token));
        long timestamp=System.currentTimeMillis();
        run("DELETE FROM visitor_sessions WHERE seen<?",timestamp-1800000);
        run("INSERT INTO visitor_sessions VALUES(?,?,?)",digest,visitor,timestamp);
        run("INSERT INTO visitor_session_passkeys VALUES(?)",digest);
        return new VisitorReply(token,"");
    }
    static String idSetupCode(String receipt) throws Exception {
        return hex(sha("parish-id-setup:"+receipt)).substring(0,24).toUpperCase(Locale.ROOT);
    }
    Object submitVisitorId(Map<String,Object> body) throws Exception {
        if(!yes(body,"idConsent")) throw fail(400,"Confirm the confidential ID notice before submitting.");
        String mail=email(body), name=text(body,"name","Full name on ID",true,160);
        byte[] photo;
        try{photo=Base64.getDecoder().decode(str(body,"content"));}
        catch(IllegalArgumentException e){throw fail(400,"Choose a valid JPEG or PNG image.");}
        if(photo.length==0 || photo.length>FILE_LIMIT) throw fail(413,"Choose a JPEG or PNG image up to 2 MB.");
        String mime=prefix(photo,"89504e470d0a1a0a")?"image/png":prefix(photo,"ffd8ff")?"image/jpeg":"";
        if(mime.isEmpty()) throw fail(400,"Choose a valid JPEG or PNG image.");
        try(var input=new MemoryCacheImageInputStream(new ByteArrayInputStream(photo))){
            var readers=ImageIO.getImageReaders(input);
            if(!readers.hasNext()) throw fail(400,"Choose a readable JPEG or PNG image.");
            var reader=readers.next();
            try{
                reader.setInput(input,true,true);
                if((long)reader.getWidth(0)*reader.getHeight(0)>20_000_000L)
                    throw fail(400,"Choose a photo under 20 megapixels.");
                reader.read(0);
            }finally{reader.dispose();}
        }catch(IOException e){throw fail(400,"Choose a readable JPEG or PNG image.");}
        return atomic(()->{
            long now=System.currentTimeMillis();
            if(num(row("SELECT COUNT(*) n FROM visitor_id_submissions WHERE email=? AND status='Pending' AND created>?",mail,now-ID_REVIEW_WINDOW).get("n"))>=3)
                throw fail(409,"There are already pending submissions for this email. Check your existing request.");
            if(count("SELECT COALESCE(SUM(length(photo)),0) n FROM visitor_id_submissions")+photo.length>TOTAL_LIMIT
                || count("SELECT COUNT(*) n FROM visitor_id_submissions WHERE status='Pending'")>=100)
                throw fail(503,"The ID review queue is full. Try again later.");
            String receipt=hex(random(32));
            insert("INSERT INTO visitor_id_submissions(email,name,receipt_hash,setup_hash,created,mime,photo) VALUES(?,?,?,?,?,?,?)",
                mail,name,hex(sha(receipt)),hex(sha(idSetupCode(receipt))),now,mime,photo);
            notifyAccount(null,true,"verification","A user submitted an ID for review.");
            return object("receipt",receipt);
        });
    }
    Object reviewVisitorId(User user,long id,Map<String,Object> body) throws Exception {
        String decision=str(body,"decision");
        if(!Set.of("approve","decline").contains(decision)) throw fail(400,"Choose a review decision.");
        if(decision.equals("approve") && !yes(body,"idChecked")) throw fail(400,"Confirm that you reviewed the uploaded photo ID.");
        return atomic(()->{
            long now=System.currentTimeMillis();
            var submission=require(row("SELECT email,name,setup_hash FROM visitor_id_submissions WHERE id=? AND status='Pending' AND created>?",id,now-ID_REVIEW_WINDOW),
                "This request has already been reviewed or has expired.");
            String mail=str(submission,"email"), reviewed=Parish.now();
            if(decision.equals("approve")){
                if(row("SELECT 1 FROM visitor_id_checks WHERE email=? AND (claimed_at IS NOT NULL OR expires>?)",mail,now)!=null)
                    throw fail(409,"This email already has a verified account or an active setup code.");
                long expires=now+ID_SETUP_WINDOW;
                run("INSERT INTO visitor_id_checks(email,name,reviewer,reviewed_at,code_hash,expires) VALUES(?,?,?,?,?,?) ON CONFLICT(email) DO UPDATE SET name=excluded.name,reviewer=excluded.reviewer,reviewed_at=excluded.reviewed_at,code_hash=excluded.code_hash,expires=excluded.expires",
                    mail,str(submission,"name"),user.id,reviewed,str(submission,"setup_hash"),expires);
                run("UPDATE visitor_id_submissions SET status='Approved',reviewed_at=?,expires=?,mime=NULL,photo=NULL WHERE id=?",reviewed,expires,id);
                audit(user,"Approved online ID review","ID review #"+id,id);
            }else{
                run("UPDATE visitor_id_submissions SET status='Declined',reviewed_at=?,mime=NULL,photo=NULL WHERE id=?",reviewed,id);
                audit(user,"Declined online ID review","ID review #"+id,id);
            }
            return object("id",id);
        });
    }
    Object visitorIdStatus(Map<String,Object> body) throws Exception {
        String receipt=str(body,"receipt").strip().toLowerCase(Locale.ROOT);
        if(!receipt.matches("[a-f0-9]{64}")) throw fail(404,"The private tracking key is invalid or has expired.");
        long now=System.currentTimeMillis();
        var submission=require(row("""
            SELECT s.status,s.expires,s.email,v.claimed_at,
              (v.code_hash=s.setup_hash) AS active_code
            FROM visitor_id_submissions s LEFT JOIN visitor_id_checks v ON v.email=s.email
            WHERE s.receipt_hash=? AND (s.created>? OR s.expires>?)""",hex(sha(receipt)),now-ID_REVIEW_WINDOW,now),
            "The private tracking key is invalid or has expired.");
        String status=str(submission,"status");
        if(!status.equals("Approved")) return object("status",status);
        if(submission.get("claimed_at")!=null) return object("status","Completed");
        if(num(submission.get("expires"))<=now || num(submission.get("active_code"))!=1) return object("status","Expired");
        return object("status","Approved","code",idSetupCode(receipt),"email",str(submission,"email"),"expires",submission.get("expires"));
    }
    Object visitorRoute(String method,String path,Map<String,Object> body,String token,String ticket) throws Exception {
        if(path.startsWith("/visitor/passkey/")) return visitorPasskeys.route(method,path.substring("/visitor".length()),body,ticket);
        if(method.equals("POST") && path.equals("/visitor/id-submit")) return submitVisitorId(body);
        if(method.equals("POST") && path.equals("/visitor/id-status")) return visitorIdStatus(body);
        long now=System.currentTimeMillis();
        String digest=token!=null && token.matches("[a-f0-9]{64}")?hex(sha(token)):null;
        var visitor=digest==null?null:row("SELECT v.id,v.name FROM visitor_accounts v JOIN visitor_sessions s ON s.visitor=v.id JOIN visitor_session_passkeys p ON p.token=s.token WHERE s.token=? AND s.seen>?",digest,now-1800000);
        if(method.equals("POST") && path.equals("/visitor/signup")) return atomic(()->{
            String mail=email(body), pass=password(body);
            if(!pass.equals(str(body,"confirm"))) throw fail(400,"The passwords do not match.");
            String code=str(body,"setupCode").strip().toUpperCase(Locale.ROOT);
            if(!code.matches("[0-9A-F]{24}")) throw fail(403,"Enter the verified setup code from the parish office.");
            var approved=row("SELECT name FROM visitor_id_checks WHERE email=? AND code_hash=? AND expires>? AND claimed_at IS NULL",mail,hex(sha(code)),now);
            if(approved==null) throw fail(403,"The setup code is invalid, expired, or already used.");
            var existing=row("SELECT id,password FROM visitor_accounts WHERE email=?",mail);
            if(existing==null) run("INSERT INTO visitor_accounts(name,email,password,created) VALUES(?,?,?,?)",str(approved,"name"),mail,passwordHash(pass),Parish.now());
            else if(!checkPassword(pass,str(existing,"password")))
                throw fail(400,"If you already have a User Account, enter its existing password.");
            run("UPDATE visitor_id_checks SET claimed_at=?,code_hash=NULL WHERE email=?",Parish.now(),mail);
            audit("User portal","Completed verified user account setup",mail,0);
            return object("created",true);
        });
        if(method.equals("POST") && path.equals("/visitor/login")){
            var account=row("SELECT id,password FROM visitor_accounts WHERE email=?",email(body));
            if(account==null || !checkPassword(str(body,"password"),str(account,"password"))) throw fail(401,"Check your email and password.");
            if(row("SELECT 1 FROM visitor_id_checks WHERE email=? AND claimed_at IS NOT NULL",email(body))==null)
                throw fail(403,"Complete ID verification and account setup before signing in.");
            return atomic(()->{
                if(digest!=null) run("DELETE FROM visitor_sessions WHERE token=?",digest);
                return new VisitorReply("",visitorPasskeys.start(num(account.get("id"))));
            });
        }
        if(method.equals("POST") && path.equals("/visitor/logout")){
            if(digest!=null) run("DELETE FROM visitor_sessions WHERE token=?",digest);
            visitorPasskeys.clear(ticket);
            return new VisitorReply("","");
        }
        if(method.equals("GET") && path.equals("/visitor/me")) return visitor;
        if(visitor==null) throw fail(401,"Sign in as a parishioner to continue.");
        run("UPDATE visitor_sessions SET seen=? WHERE token=? AND seen<?",now,digest,now-60000);
        long visitorId=num(visitor.get("id"));
        if(path.equals("/visitor/notifications") || path.equals("/visitor/notifications/count"))
            return notifications(method,path,body,"visitor",visitorId,-1,visitorId);
        if(method.equals("GET") && path.equals("/visitor/requests"))
            return rows("SELECT r.ref,r.subject,r.type,r.received,r.status FROM visitor_requests v JOIN requests r ON r.id=v.request WHERE v.visitor=? ORDER BY r.id DESC",visitorId);
        if(method.equals("POST") && path.equals("/visitor/requests")) return atomic(()->{
            var request=receiveRequest(body,str(visitor,"name"),"","User portal");
            run("INSERT INTO visitor_requests(request,visitor) VALUES(?,?)",request.get("id"),visitorId);
            String ref=str(request,"ref");
            notifyAccount(visitorId,false,"documents","Document request "+ref+" was submitted.");
            notifyAccount(null,false,"documents","New document request "+ref+".");
            return object("ref",request.get("ref"));
        });
        if(method.equals("GET") && path.equals("/visitor/appointments")){
            String start=LocalDateTime.now(MANILA).format(java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss"));
            return object("available",rows("SELECT id,priest,starts,ends FROM priest_slots s WHERE starts>? AND NOT EXISTS (SELECT 1 FROM appointments a WHERE a.slot=s.id AND a.cancelled IS NULL) AND NOT EXISTS (SELECT 1 FROM visitor_appointments a WHERE a.slot=s.id AND a.cancelled IS NULL) ORDER BY starts,priest",start),
                "bookings",rows("SELECT a.id,a.purpose,a.cancelled,s.priest,s.starts,s.ends FROM visitor_appointments a JOIN priest_slots s ON s.id=a.slot WHERE a.visitor=? ORDER BY s.starts DESC",visitorId));
        }
        if(method.equals("POST") && path.equals("/visitor/book")) return atomic(()->{
            long slot=num(body.get("slot"));
            var schedule=require(row("SELECT starts FROM priest_slots WHERE id=?",slot),"Appointment slot not found.");
            if(!LocalDateTime.parse(str(schedule,"starts")).isAfter(LocalDateTime.now(MANILA))) throw fail(409,"That time has already passed.");
            if(slotBooked(slot)) throw fail(409,"That slot is already booked. Choose another available time.");
            long booking=insert("INSERT INTO visitor_appointments(slot,visitor,purpose,booked_at) VALUES(?,?,?,?)",slot,visitorId,
                text(body,"purpose","Appointment purpose",true,240),Parish.now());
            notifyAccount(visitorId,false,"appointments","Your appointment for "+appointmentTime(schedule)+" is booked.");
            notifyAccount(null,false,"appointments","A user booked an appointment for "+appointmentTime(schedule)+".");
            return object("id",booking);
        });
        if(method.equals("POST") && path.equals("/visitor/cancel")) return atomic(()->{
            long booking=num(body.get("booking"));
            var appointment=require(row("SELECT s.starts FROM visitor_appointments a JOIN priest_slots s ON s.id=a.slot WHERE a.id=? AND a.visitor=? AND a.cancelled IS NULL",booking,visitorId),"Active booking not found.");
            if(!LocalDateTime.parse(str(appointment,"starts")).isAfter(LocalDateTime.now(MANILA))) throw fail(409,"This appointment has already started.");
            notifyAccount(visitorId,false,"appointments","You cancelled your appointment for "+appointmentTime(appointment)+".");
            notifyAccount(null,false,"appointments","A user cancelled an appointment for "+appointmentTime(appointment)+".");
            run("UPDATE visitor_appointments SET cancelled=? WHERE id=? AND visitor=?",Parish.now(),booking,visitorId);
            return object("id",booking);
        });
        throw fail(404,"Parishioner page not found.");
    }
    static String slotTime(Map<String,Object> body,String key){
        try{
            var time=LocalDateTime.parse(str(body,key));
            return time.format(java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm"));
        }catch(Exception e){throw fail(400,"Choose a valid appointment date and time.");}
    }

    void snapshot(Path target) throws Exception {
        var staging=target.resolveSibling(target.getFileName()+".tmp");
        Files.deleteIfExists(staging);
        try(var stmt=statement("VACUUM INTO ?",staging.toString())){stmt.execute();}
        if(target.equals(backup)){
            try(var copy=DriverManager.getConnection("jdbc:sqlite:"+staging);var stmt=copy.createStatement()){
                stmt.execute("PRAGMA journal_mode=DELETE");
                stmt.execute("PRAGMA secure_delete=ON");
                stmt.executeUpdate("DELETE FROM visitor_id_submissions");
                stmt.execute("VACUUM");
            }
        }
        Files.move(staging,target,StandardCopyOption.REPLACE_EXISTING);
    }
    void save(boolean saveBackup) throws Exception {
        if(hosted==null) return;
        var current=folder.resolve("checkpoint.sqlite");
        snapshot(current);
        hosted.save(Files.readAllBytes(current),saveBackup && Files.exists(backup)?Files.readAllBytes(backup):null);
    }
    static final class Hosted {
        final String url, username, password;
        final SecretKeySpec key;
        long revision;
        Hosted(String connectionString,String secret) throws Exception{
            if(secret.length()<24) throw new IllegalStateException("A strong PARISH_SNAPSHOT_KEY is required.");
            var uri=URI.create(connectionString);
            String[] credentials=uri.getRawUserInfo().split(":",2);
            username=decode(credentials[0]); password=decode(credentials[1]);
            url="jdbc:postgresql://"+uri.getHost()+":"+(uri.getPort()==-1?5432:uri.getPort())+uri.getRawPath()+"?connectTimeout=8&socketTimeout=20";
            key=new SecretKeySpec(sha(secret),"AES");
        }
        byte[] seal(byte[] bytes) throws Exception {
            byte[] nonce=random(12);
            var cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,key,new GCMParameterSpec(128,nonce));
            byte[] result=cipher.doFinal(bytes);
            var buffer=new ByteArrayOutputStream();
            buffer.write(nonce); buffer.write(result,result.length-16,16); buffer.write(result,0,result.length-16);
            return buffer.toByteArray();
        }
        byte[] open(byte[] sealed) throws Exception {
            var cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,key,new GCMParameterSpec(128,sealed,0,12));
            var input=new ByteArrayOutputStream();
            input.write(sealed,28,sealed.length-28);input.write(sealed,12,16);
            return cipher.doFinal(input.toByteArray());
        }
        Connection connect() throws SQLException { return DriverManager.getConnection(url,username,password); }
        void load(Path database,Path backup) throws Exception {
            try(var conn=connect();var stmt=conn.createStatement()){
                stmt.execute("CREATE TABLE IF NOT EXISTS parish_checkpoint (id INTEGER PRIMARY KEY, revision INTEGER NOT NULL, current_data BYTEA NOT NULL, backup_data BYTEA)");
                try(var result=stmt.executeQuery("SELECT revision,current_data,backup_data FROM parish_checkpoint WHERE id=1")){
                    if(result.next()){revision=result.getLong(1);Files.write(database,open(result.getBytes(2)));
                        var saved=result.getBytes(3);if(saved!=null) Files.write(backup,open(saved));}
                }
            }
        }
        void save(byte[] current,byte[] backup) throws Exception {
            String sql=revision==0?"INSERT INTO parish_checkpoint(id,revision,current_data,backup_data) VALUES(1,1,?,?) ON CONFLICT DO NOTHING RETURNING revision":
                "UPDATE parish_checkpoint SET revision=revision+1,current_data=?,backup_data=COALESCE(?,backup_data) WHERE id=1 AND revision=? RETURNING revision";
            try(var conn=connect();var stmt=conn.prepareStatement(sql)){
                stmt.setBytes(1,seal(current));stmt.setBytes(2,backup==null?null:seal(backup));if(revision!=0) stmt.setLong(3,revision);
                try(var result=stmt.executeQuery()){
                    if(!result.next()) throw new IllegalStateException("A newer hosted checkpoint exists.");
                    revision=result.getLong(1);
                }
            }
        }
    }
    static String decode(String value){return URLDecoder.decode(value,StandardCharsets.UTF_8);}
    static Map<String,String> query(String raw){
        var params=new HashMap<String,String>();
        if(raw!=null) for(var pair:raw.split("&")){
            var items=pair.split("=",2);if(items.length==2) params.put(decode(items[0]),decode(items[1]));
        }
        return params;
    }
    void handle(HttpExchange exchange) throws IOException {
        try(exchange){
            try{
                String method=exchange.getRequestMethod(),path=exchange.getRequestURI().getPath();
                if(!path.startsWith("/api/") || path.equals("/api/")) throw fail(404,"Page not found.");
                path=path.substring(4);
                var authorization=exchange.getRequestHeaders().getFirst("Authorization");
                String token=authorization!=null && authorization.startsWith("Bearer ")?authorization.substring(7):null;
                String ticket=exchange.getRequestHeaders().getFirst("X-Parish-Step");
                String visitorToken=exchange.getRequestHeaders().getFirst("X-Parish-Visitor");
                String visitorTicket=exchange.getRequestHeaders().getFirst("X-Parish-Visitor-Step");
                Object result;
                synchronized(this){
                    long before=count("SELECT total_changes() n");
                    User user=path.startsWith("/visitor/")?null:session(token);
                    Map<String,Object> body=Map.of();
                    if(!method.equals("GET")){
                        boolean staffUpload=method.equals("POST") && path.matches("/records/[0-9]+/files");
                        if(staffUpload && (user==null || user.mustReset==1)) throw fail(401,"Sign in to upload a document.");
                        boolean upload=staffUpload || method.equals("POST") && path.equals("/visitor/id-submit");
                        int limit=upload?((FILE_LIMIT+2)/3)*4+8192:24000;
                        byte[] bytes=exchange.getRequestBody().readNBytes(limit+1);
                        if(bytes.length>limit) throw fail(413,"This submission is too large.");
                        if(bytes.length>0) try{body=JSON.readValue(bytes,new TypeReference<Map<String,Object>>(){});}
                        catch(Exception e){throw fail(400,"Form data could not be read.");}
                        if(body==null) throw fail(400,"Send a JSON object.");
                    }
                    Problem problem=null;
                    try{result=path.startsWith("/visitor/")?visitorRoute(method,path,body,visitorToken,visitorTicket):route(method,path,query(exchange.getRequestURI().getRawQuery()),body,user,token,ticket);}
                    catch(Problem raised){problem=raised;result=null;}
                    if(hosted!=null && before!=count("SELECT total_changes() n") && !path.equals("/backups")){
                        try{save(false);}catch(Exception error){
                            System.err.println("Hosted checkpoint failed: "+error.getClass().getSimpleName());
                            Thread.ofVirtual().start(()->{try{Thread.sleep(250);}catch(InterruptedException ignored){} System.exit(1);});
                            throw fail(503,"The database is reconnecting. Try again shortly.");
                        }
                    }
                    if(problem!=null) throw problem;
                }
                if(result instanceof Reply reply){
                    if(reply.token!=null) exchange.getResponseHeaders().set("X-Parish-Session",reply.token);
                    if(reply.ticket!=null) exchange.getResponseHeaders().set("X-Parish-Step",reply.ticket);
                    sendJson(exchange,200,reply.data);
                }else if(result instanceof VisitorReply reply){
                    if(reply.token!=null) exchange.getResponseHeaders().set("X-Parish-Visitor",reply.token);
                    if(reply.ticket!=null) exchange.getResponseHeaders().set("X-Parish-Visitor-Step",reply.ticket);
                    sendJson(exchange,200,null);
                }else if(result instanceof FileBytes file){
                    String name=URLEncoder.encode(file.name,StandardCharsets.UTF_8).replace("+","%20");
                    exchange.getResponseHeaders().set("Content-Disposition",(file.inline?"inline":"attachment")+"; filename*=UTF-8''"+name);
                    send(exchange,200,file.type,file.bytes);
                }else sendJson(exchange,200,result);
            }catch(Problem error){sendJson(exchange,error.status,object("error",error.getMessage()));}
            catch(SQLException error){
                if(error.getErrorCode()==19) sendJson(exchange,409,object("error","An entry with the same identifying information already exists."));
                else {System.err.println("Database error: "+error.getSQLState());sendJson(exchange,500,object("error","The database could not complete this action."));}
            }catch(Exception error){System.err.println("Request error: "+error.getClass().getSimpleName());sendJson(exchange,500,object("error","The parish office could not complete this action."));}
        }
    }
    static void sendJson(HttpExchange e,int status,Object data) throws IOException {send(e,status,"application/json; charset=utf-8",JSON.writeValueAsBytes(data));}
    static void send(HttpExchange e,int status,String type,byte[] bytes) throws IOException {
        e.getResponseHeaders().set("Content-Type",type);e.getResponseHeaders().set("Cache-Control","no-store");
        e.getResponseHeaders().set("X-Content-Type-Options","nosniff");
        e.sendResponseHeaders(status,bytes.length); e.getResponseBody().write(bytes);
    }
    public static void main(String[] args) throws Exception {
        var app=new Parish();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",Integer.parseInt(env("PARISH_API_PORT","4311"))),0);
        server.createContext("/api",app::handle);server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());server.start();
        var scheduler=Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleWithFixedDelay(()->{
            synchronized(app){
                try{
                    long now=System.currentTimeMillis();
                    if(app.run("DELETE FROM visitor_id_submissions WHERE created<=? AND (expires IS NULL OR expires<=?)",now-ID_REVIEW_WINDOW,now)>0)
                        app.save(false);
                }catch(Exception e){System.err.println("ID review cleanup failed: "+e.getClass().getSimpleName());}
            }
        },1,15,TimeUnit.MINUTES);
        scheduler.scheduleWithFixedDelay(()->{
            synchronized(app){
                try{app.snapshot(app.backup);app.save(true);}catch(Exception e){System.err.println("Scheduled backup failed: "+e.getClass().getSimpleName());}
            }
        },1,1,TimeUnit.DAYS);
        System.out.println("Java parish API listening on loopback port "+server.getAddress().getPort());
    }
}
