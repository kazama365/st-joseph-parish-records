import com.yubico.webauthn.*;
import com.yubico.webauthn.data.*;
import com.yubico.webauthn.exception.*;
import java.net.URI;
import java.sql.SQLException;
import java.time.Duration;
import java.util.*;

final class Passkeys implements CredentialRepository {
    static final long TICKET_LIFETIME = Duration.ofMinutes(5).toMillis();
    private final Parish app;
    private final boolean visitor;
    private final String accounts, credentials, handles;
    private final RelyingParty relyingParty;
    private final Map<String,Challenge> tickets = new LinkedHashMap<>();

    private static final class Challenge {
        final long user;
        final long expires;
        Object request;
        Challenge(long user,long expires) { this.user=user; this.expires=expires; }
    }

    Passkeys(Parish app,boolean visitor) {
        this.app=app;
        this.visitor=visitor;
        accounts=visitor?"visitor_accounts":"users";
        String prefix=visitor?"visitor":"staff";
        credentials=prefix+"_passkeys";
        handles=prefix+"_passkey_handles";
        String origin=Parish.env("PARISH_WEBAUTHN_ORIGIN",Parish.env("RENDER_EXTERNAL_URL","http://localhost:"+Parish.env("PORT","4310")));
        URI uri=URI.create(origin);
        if(uri.getHost()==null || (!"https".equals(uri.getScheme()) && !("http".equals(uri.getScheme()) && "localhost".equals(uri.getHost()))))
            throw new IllegalArgumentException("Use an HTTPS WebAuthn origin, or localhost for development.");
        String canonical=uri.getScheme()+"://"+uri.getRawAuthority();
        relyingParty=RelyingParty.builder()
            .identity(RelyingPartyIdentity.builder().id(uri.getHost()).name("St. Joseph Cathedral Parish").build())
            .credentialRepository(this)
            .origins(Set.of(canonical))
            .build();
    }

    String start(long user) {
        long now=System.currentTimeMillis();
        tickets.values().removeIf(challenge->challenge.expires<=now || challenge.user==user);
        if(tickets.size()>=512) throw Parish.fail(503,"Sign-in is temporarily busy. Try again shortly.");
        String ticket=Parish.hex(Parish.random(32));
        tickets.put(ticket,new Challenge(user,now+TICKET_LIFETIME));
        return ticket;
    }

    void clear(String ticket) { if(ticket!=null) tickets.remove(ticket); }
    void revoke(long user) { tickets.values().removeIf(challenge->challenge.user==user); }

    private Challenge challenge(String ticket) {
        var challenge=tickets.get(ticket);
        if(challenge!=null && challenge.expires<=System.currentTimeMillis()){clear(ticket);return null;}
        return challenge;
    }

    private Map<String,Object> account(Challenge challenge) throws SQLException {
        if(challenge==null) return null;
        if(visitor)
            return app.row("SELECT a.id,a.name,a.email FROM visitor_accounts a JOIN visitor_id_checks v ON v.email=a.email WHERE a.id=? AND v.claimed_at IS NOT NULL",challenge.user);
        var account=app.row("SELECT * FROM users WHERE id=? AND active=1",challenge.user);
        return account!=null && app.identityAllowed(account)?account:null;
    }

    private String stage(Map<String,Object> account) throws SQLException {
        if(Parish.num(account.get("must_reset"))==1) return "password";
        return app.row("SELECT 1 FROM "+credentials+" WHERE user_id=? LIMIT 1",account.get("id"))==null?"register":"assert";
    }

    private Object verified(Parish.User user) throws Exception {
        return visitor?app.openVerifiedVisitorSession(user.id()):app.openVerifiedSession(user);
    }
    private void audit(Parish.User user,String action) throws SQLException {
        app.audit(user,action,visitor?"User sign-in":"Staff sign-in",user.id());
    }
    Object route(String method,String path,Map<String,Object> body,String ticket) throws Exception {
        var pending=challenge(ticket);
        var account=account(pending);
        if(path.equals("/passkey/stage") && method.equals("GET"))
            return account==null?null:Parish.object("stage",stage(account));
        if(path.equals("/passkey/cancel") && method.equals("POST")){
            clear(ticket);
            return visitor?new Parish.VisitorReply(null,""):new Parish.Reply(null,null,"");
        }
        if(account==null) throw Parish.fail(401,"The sign-in step expired. Enter your password again.");
        var user=app.user(account);
        String stage=stage(account);
        if(path.equals("/passkey/password") && method.equals("POST")){
            if(!stage.equals("password")) throw Parish.fail(409,"A password change is not pending.");
            String password=Parish.password(body);
            if(Parish.checkPassword(password,Parish.str(account,"password")))
                throw Parish.fail(400,"Choose a different password from your temporary password.");
            return app.atomic(()->{
                app.run("UPDATE users SET password=?,must_reset=0 WHERE id=?",Parish.passwordHash(password),user.id());
                app.run("DELETE FROM sessions WHERE user_id=?",user.id());
                app.audit(user,"Changed temporary password","Staff sign-in",user.id());
                return new Parish.Reply(null,null,start(user.id()));
            });
        }
        if(stage.equals("password")) throw Parish.fail(403,"Change your temporary password first.");
        if(path.equals("/passkey/options") && method.equals("POST")){
            if(stage.equals("register")){
                app.run("INSERT OR IGNORE INTO "+handles+"(user_id,handle) VALUES(?,?)",user.id(),new ByteArray(Parish.random(32)).getBase64Url());
                var handle=getUserHandleForUsername(user.email()).orElseThrow();
                var registration=relyingParty.startRegistration(StartRegistrationOptions.builder()
                    .user(UserIdentity.builder().name(user.email()).displayName(user.name()).id(handle).build())
                    .authenticatorSelection(AuthenticatorSelectionCriteria.builder()
                        .authenticatorAttachment(AuthenticatorAttachment.PLATFORM)
                        .residentKey(ResidentKeyRequirement.PREFERRED)
                        .userVerification(UserVerificationRequirement.REQUIRED)
                        .build())
                    .build());
                pending.request=registration;
                return Parish.JSON.readTree(registration.toCredentialsCreateJson());
            }
            var assertion=relyingParty.startAssertion(StartAssertionOptions.builder().username(user.email())
                .userVerification(UserVerificationRequirement.REQUIRED).build());
            pending.request=assertion;
            return Parish.JSON.readTree(assertion.toCredentialsGetJson());
        }
        if(path.equals("/passkey/complete") && method.equals("POST")){
            Object started=pending.request;
            pending.request=null;
            String json=Parish.JSON.writeValueAsString(body);
            if(started==null) throw Parish.fail(409,"Start a new passkey check and try again.");
            try{
                if(stage.equals("register") && started instanceof PublicKeyCredentialCreationOptions registration){
                    var response=PublicKeyCredential.parseRegistrationResponseJson(json);
                    var result=relyingParty.finishRegistration(FinishRegistrationOptions.builder().request(registration).response(response).build());
                    return app.atomic(()->{
                        app.run("INSERT INTO "+credentials+" VALUES(?,?,?,?,?)",result.getKeyId().getId().getBase64Url(),user.id(),
                            result.getPublicKeyCose().getBase64Url(),result.getSignatureCount(),Parish.now());
                        audit(user,"Enrolled a device passkey");
                        clear(ticket);
                        return verified(user);
                    });
                }
                if(stage.equals("assert") && started instanceof AssertionRequest assertion){
                    var response=PublicKeyCredential.parseAssertionResponseJson(json);
                    var result=relyingParty.finishAssertion(FinishAssertionOptions.builder().request(assertion).response(response).build());
                    if(!result.isSuccess() || !user.email().equals(result.getUsername())) throw Parish.fail(403,"The device passkey did not verify this account.");
                    return app.atomic(()->{
                        app.run("UPDATE "+credentials+" SET sign_count=? WHERE user_id=? AND credential=?",result.getSignatureCount(),user.id(),response.getId().getBase64Url());
                        clear(ticket);
                        return verified(user);
                    });
                }
            }catch(RegistrationFailedException | AssertionFailedException | java.io.IOException | IllegalArgumentException error){
                audit(user,"Device passkey check failed");
                throw Parish.fail(403,"The device could not verify this passkey. Start a new check and try again.");
            }
            throw Parish.fail(409,"Restart the passkey check.");
        }
        throw Parish.fail(404,"Passkey action not found.");
    }

    private List<Map<String,Object>> lookupRows(String sql,Object... args){
        try{return app.rows(sql,args);}
        catch(SQLException e){throw new IllegalStateException("Could not load registered passkeys.",e);}
    }
    private static ByteArray bytes(Map<String,Object> row,String key){
        try{return ByteArray.fromBase64Url(Parish.str(row,key));}
        catch(com.yubico.webauthn.data.exception.Base64UrlException e){throw new IllegalStateException("Invalid stored passkey encoding.",e);}
    }
    @Override public Set<PublicKeyCredentialDescriptor> getCredentialIdsForUsername(String username){
        var credentials=new HashSet<PublicKeyCredentialDescriptor>();
        for(var row:lookupRows("SELECT k.credential FROM "+this.credentials+" k JOIN "+accounts+" u ON u.id=k.user_id WHERE u.email=?",username))
            credentials.add(PublicKeyCredentialDescriptor.builder().id(bytes(row,"credential")).build());
        return credentials;
    }
    @Override public Optional<ByteArray> getUserHandleForUsername(String username){
        return lookupRows("SELECT h.handle FROM "+handles+" h JOIN "+accounts+" u ON u.id=h.user_id WHERE u.email=?",username)
            .stream().findFirst().map(row->bytes(row,"handle"));
    }
    @Override public Optional<String> getUsernameForUserHandle(ByteArray handle){
        return lookupRows("SELECT u.email FROM "+handles+" h JOIN "+accounts+" u ON u.id=h.user_id WHERE h.handle=?",handle.getBase64Url())
            .stream().findFirst().map(row->Parish.str(row,"email"));
    }
    @Override public Optional<RegisteredCredential> lookup(ByteArray credentialId,ByteArray userHandle){
        return lookupAll(credentialId).stream().filter(key->key.getUserHandle().equals(userHandle)).findFirst();
    }
    @Override public Set<RegisteredCredential> lookupAll(ByteArray credentialId){
        var result=new HashSet<RegisteredCredential>();
        for(var row:lookupRows("SELECT k.*,h.handle FROM "+credentials+" k JOIN "+handles+" h ON h.user_id=k.user_id WHERE k.credential=?",credentialId.getBase64Url()))
            result.add(RegisteredCredential.builder().credentialId(credentialId).userHandle(bytes(row,"handle")).publicKeyCose(bytes(row,"public_key"))
                .signatureCount(Parish.num(row.get("sign_count"))).build());
        return result;
    }
}
