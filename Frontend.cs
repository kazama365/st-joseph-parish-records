using System.Globalization;
using System.Net.Http.Headers;
using System.Text.Json;
using Microsoft.AspNetCore.Antiforgery;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.AspNetCore.Http.HttpResults;
using ParishFrontend;

var builder = WebApplication.CreateBuilder(args);
var hosted = Environment.GetEnvironmentVariable("RENDER_EXTERNAL_URL") is not null;
var port = Environment.GetEnvironmentVariable("PORT") ?? "4310";
builder.WebHost.UseUrls($"http://{(hosted ? "0.0.0.0" : "127.0.0.1")}:{port}");
builder.Services.AddRazorComponents();
builder.Services.AddDataProtection().UseEphemeralDataProtectionProvider();
builder.Services.AddAntiforgery(options => {
    options.Cookie.Name = "parish_form";
    options.Cookie.SecurePolicy = hosted ? CookieSecurePolicy.Always : CookieSecurePolicy.SameAsRequest;
    options.Cookie.SameSite = SameSiteMode.Strict;
});
builder.Services.Configure<FormOptions>(options => {
    options.MultipartBodyLengthLimit = 2 * 1024 * 1024 + 4096;
    options.MemoryBufferThreshold = 2 * 1024 * 1024 + 4096;
});
builder.WebHost.ConfigureKestrel(options => options.Limits.MaxRequestBodySize = 2 * 1024 * 1024 + 8192);
builder.Services.AddHttpClient<ParishApi>(client => {
    client.BaseAddress = new Uri(Environment.GetEnvironmentVariable("PARISH_API_URL") ?? "http://127.0.0.1:4311");
    client.Timeout = TimeSpan.FromSeconds(30);
});
var app = builder.Build();
app.Use(async (context, next) => {
    if(hosted) context.Request.Scheme = "https";
    context.Response.Headers.CacheControl = "no-cache, no-store";
    context.Response.Headers.Pragma = "no-cache";
    context.Response.Headers.XContentTypeOptions = "nosniff";
    context.Response.Headers["Referrer-Policy"] = "no-referrer";
    context.Response.Headers.ContentSecurityPolicy = "default-src 'self'; style-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";
    await next();
});
app.UseAntiforgery();
app.MapGet("/styles.css", () => Results.File(Path.Combine(AppContext.BaseDirectory,"styles.css"),"text/css"));
app.MapGet("/browser-auth.js", () => Results.File(Path.Combine(AppContext.BaseDirectory,"browser-auth.js"),"text/javascript"));
app.MapGet("/healthz", async (HttpContext ctx, ParishApi api) => {
    try { using var reply = await api.Send(ctx,"/health"); return reply.IsSuccessStatusCode ? Results.Ok() : Results.StatusCode(503); }
    catch (HttpRequestException) { return Results.StatusCode(503); }
});
app.MapGet("/notification-count/{scope}", async Task<IResult> (HttpContext ctx, ParishApi api, string scope) => {
    var path=scope switch { "visitor"=>"/visitor/notifications/count", "office"=>"/notifications/count", _=>null };
    if(path is null) return Results.NotFound();
    try{
        using var reply=await api.Send(ctx,path);
        if(!reply.IsSuccessStatusCode) return Results.StatusCode((int)reply.StatusCode);
        return Results.Text(await reply.Content.ReadAsStringAsync(),"application/json");
    }catch(HttpRequestException){return Results.StatusCode(503);}
});
app.MapGet("/", async Task<IResult> (HttpContext ctx, ParishApi api, IAntiforgery forms) =>
    await Page(ctx,api,forms,hosted,ViewSpec.FromQuery(ctx.Request.Query)));
app.MapGet("/parishioner", async Task<IResult> (HttpContext ctx, ParishApi api, IAntiforgery forms) =>
    await VisitorPage(ctx,api,forms,ctx.Request.Query["mode"]=="signup",
        ctx.Request.Query["notice"]=="slot-unavailable"?"That slot is no longer available. Choose another time.":null,
        documents:ctx.Request.Query["section"]=="documents",
        verification:ctx.Request.Query["mode"].ToString() switch { "verify"=>"submit", "verification-status"=>"status", _=>"" }));
app.MapPost("/parishioner/action", async Task<IResult> (HttpContext ctx, ParishApi api, IAntiforgery forms) => {
    try { await forms.ValidateRequestAsync(ctx); }
    catch(AntiforgeryValidationException) { return Results.BadRequest("The page expired. Refresh it and try again."); }
    IFormCollection form;
    try { form=await ctx.Request.ReadFormAsync(); }
    catch(InvalidDataException) { return Results.BadRequest("Choose a JPEG or PNG image up to 2 MB."); }
    string operation=form["operation"].ToString();
    if(operation is not ("signup" or "login" or "logout" or "book" or "cancel" or "requests" or "cancel-sign-in" or "id-submit" or "id-status" or "notifications")) return Results.BadRequest("Choose a valid action.");
    bool documents=operation=="requests" || form["section"]=="documents";
    if(operation is "id-submit" or "id-status"){
        bool upload=operation=="id-submit";
        string mode=upload?"submit":"status";
        Dictionary<string,object> payload=new();
        if(upload){
            var submittedPhotos=form.Files.Where(file=>file.Length>0 && file.Name is "cameraPhoto" or "photo").Take(2).ToArray();
            if(submittedPhotos.Length!=1)
                return await VisitorPage(ctx,api,forms,false,"Take or choose one photo of your ID.",form,documents,mode);
            var photo=submittedPhotos[0];
            if(photo.Length>2*1024*1024)
                return await VisitorPage(ctx,api,forms,false,"Choose a JPEG or PNG image up to 2 MB.",form,documents,mode);
            using var data=new MemoryStream();
            await photo.CopyToAsync(data,ctx.RequestAborted);
            payload["name"]=form["name"].ToString();
            payload["email"]=form["email"].ToString();
            payload["idConsent"]=form["idConsent"]=="true";
            payload["content"]=Convert.ToBase64String(data.ToArray());
        }else payload["receipt"]=form["receipt"].ToString().Trim().ToLowerInvariant();
        try{
            using var reply=await api.Send(ctx,"/visitor/"+operation,"POST",payload);
            if(!reply.IsSuccessStatusCode)
                return await VisitorPage(ctx,api,forms,false,await ParishApi.Error(reply),form,documents,mode);
            using var result=JsonDocument.Parse(await reply.Content.ReadAsStreamAsync());
            var receipt=upload?result.RootElement.S("receipt"):(string)payload["receipt"];
            ctx.Response.Cookies.Append("parish_id_receipt",receipt,new CookieOptions{
                HttpOnly=true,Secure=hosted||ctx.Request.IsHttps,SameSite=SameSiteMode.Strict,Path="/parishioner",MaxAge=TimeSpan.FromDays(10)
            });
            return Results.Redirect("/parishioner?mode=verification-status"+(documents?"&section=documents":""));
        }catch(HttpRequestException){
            return await VisitorPage(ctx,api,forms,false,"The parish service could not be reached.",form,documents,mode);
        }
    }
    string[] fields=["email","password","confirm","setupCode","slot","purpose","booking","type","subject","through"];
    var body=fields.Where(form.ContainsKey).ToDictionary(key=>key,key=>form[key].ToString());
    try {
        using var reply=await api.Send(ctx,operation=="cancel-sign-in"?"/visitor/passkey/cancel":"/visitor/"+operation,"POST",body);
        if(operation=="book" && reply.StatusCode==System.Net.HttpStatusCode.Conflict)
            return Results.Redirect("/parishioner?notice=slot-unavailable");
        if(!reply.IsSuccessStatusCode) return await VisitorPage(ctx,api,forms,operation=="signup",await ParishApi.Error(reply),form,documents);
        ParishApi.ApplyCookies(ctx,reply,hosted);
        var destination=documents?"/parishioner?section=documents":"/parishioner";
        return Results.Redirect(operation switch {
            "signup" => destination+(documents?"&":"?")+"created=1",
            "requests" => destination+"&submitted=1",
            "notifications" => "/parishioner?section=notifications",
            _ => destination
        });
    }catch(HttpRequestException){return await VisitorPage(ctx,api,forms,operation=="signup","The parish service could not be reached.",form,documents);}
});
app.MapGet("/documents/{kind}/{id:long}/{file:long?}", async Task<IResult> (HttpContext ctx, ParishApi api,string kind,long id,long? file) => {
    string? path = kind switch {
        "certificate" when file is null => $"/requests/{id}/pdf",
        "record" when file>0 => $"/records/{id}/files/{file}",
        "verification" when file is null => $"/user-verification/{id}/photo",
        _ => null
    };
    if (path is null) return Results.NotFound();
    using var reply = await api.Send(ctx,path);
    if (!reply.IsSuccessStatusCode) return Results.Text(await ParishApi.Error(reply),"text/plain",statusCode:(int)reply.StatusCode);
    if (reply.Content.Headers.ContentDisposition is { } disposition) ctx.Response.Headers.ContentDisposition = disposition.ToString();
    return Results.Bytes(await reply.Content.ReadAsByteArrayAsync(),reply.Content.Headers.ContentType?.MediaType);
});
app.MapPost("/passkey/{step}", (HttpContext ctx, ParishApi api, IAntiforgery forms, string step) =>
    CompletePasskey(ctx,api,forms,step,hosted,false));
app.MapPost("/parishioner/passkey/{step}", (HttpContext ctx, ParishApi api, IAntiforgery forms, string step) =>
    CompletePasskey(ctx,api,forms,step,hosted,true));
async Task<IResult> CompletePasskey(HttpContext ctx,ParishApi api,IAntiforgery forms,string step,bool secure,bool visitor) {
    if(step is not ("options" or "complete")) return Results.NotFound();
    if(ctx.Request.ContentLength > 24_000) return Results.StatusCode(413);
    try {
        await forms.ValidateRequestAsync(ctx);
        using var body = await JsonDocument.ParseAsync(ctx.Request.Body, cancellationToken:ctx.RequestAborted);
        if(body.RootElement.ValueKind!=JsonValueKind.Object) return Results.BadRequest(new {error="Invalid passkey data."});
        using var reply = await api.Send(ctx,(visitor?"/visitor":"")+"/passkey/"+step,"POST",body.RootElement);
        ParishApi.ApplyCookies(ctx,reply,secure);
        return Results.Text(await reply.Content.ReadAsStringAsync(),"application/json",statusCode:(int)reply.StatusCode);
    } catch(AntiforgeryValidationException) {
        return Results.BadRequest(new {error="Refresh the page and try again."});
    } catch(JsonException) {
        return Results.BadRequest(new {error="Invalid passkey data."});
    } catch(HttpRequestException) {
        return Results.Json(new {error="The parish service could not be reached."},statusCode:503);
    }
}
app.MapPost("/action", async Task<IResult> (HttpContext ctx, ParishApi api, IAntiforgery forms) => {
    try { await forms.ValidateRequestAsync(ctx); }
    catch (AntiforgeryValidationException) { return Results.BadRequest("The page expired. Refresh it and try again."); }
    IFormCollection form;
    try { form = await ctx.Request.ReadFormAsync(); }
    catch (InvalidDataException) { return Results.BadRequest("Choose a file up to 2 MB."); }
    string Get(string key) => form[key].ToString();
    long.TryParse(Get("id"),out var id);
    var action = Get("op");
    if(action.Length==0 && Get("page")=="requests" && Get("status").Length>0) action="request-advance";
    var spec = ViewSpec.FromForm(form);
    var details = form.Where(pair=>!pair.Key.StartsWith("__",StringComparison.Ordinal))
        .ToDictionary(pair=>pair.Key,pair=>(object?)pair.Value.ToString());
    foreach(var name in new[]{"similar","identityChecked","recordChecked","releaseConfirmed","staffIdChecked","confidentialityAcknowledged","idChecked"}) details[name] = Get(name) == "true";
    (string path,string method,ViewSpec destination) = action switch {
        "login" or "demo-staff" or "demo-admin" => ("/login","POST",new ViewSpec("dashboard")),
        "logout" => ("/logout","POST",new ViewSpec("dashboard")),
        "password" => ("/passkey/password","POST",new ViewSpec("dashboard")),
        "cancel-sign-in" => ("/passkey/cancel","POST",new ViewSpec("dashboard")),
        "person-new" => ("/parishioners","POST",new ViewSpec("parishioners")),
        "person-edit" => ($"/parishioners/{id}","PUT",new ViewSpec("parishioners",id)),
        "person-delete" => ($"/parishioners/{id}","DELETE",new ViewSpec("parishioners")),
        "record-new" => ("/records","POST",new ViewSpec("records")),
        "record-edit" => ($"/records/{id}","PUT",new ViewSpec("records",id)),
        "record-delete" => ($"/records/{id}","DELETE",new ViewSpec("records")),
        "upload" => ($"/records/{id}/files","POST",new ViewSpec("records",id)),
        "request-new" => ("/requests","POST",new ViewSpec("requests")),
        "request-save" or "request-advance" => ($"/requests/{id}","PUT",new ViewSpec("requests",id)),
        "verify" => ($"/requests/{id}/verify","POST",new ViewSpec("requests",id)),
        "staff-new" => ("/users","POST",new ViewSpec("users")),
        "staff-manage" => ($"/users/{id}","PUT",new ViewSpec("users",id)),
        "user-id-verify" => ($"/user-verification/{id}","POST",new ViewSpec("user-verification")),
        "notifications-read" => ("/notifications","POST",new ViewSpec("notifications")),
        "snapshot" => ("/backups","POST",new ViewSpec("backups")),
        "restore" => ("/backups/restore","POST",new ViewSpec("backups")),
        "appointment-slot" => ("/appointments","POST",new ViewSpec("appointments")),
        "appointment-book" => ($"/appointments/{id}/book","POST",new ViewSpec("appointments")),
        "appointment-cancel" => ($"/appointments/{id}/cancel","POST",new ViewSpec("appointments")),
        _ => ("","",new ViewSpec("dashboard"))
    };
    if(path.Length==0) return Results.BadRequest("Choose a valid action.");
    if(action is "demo-staff" or "demo-admin"){
        if(hosted) return Results.NotFound();
        details["email"]=action=="demo-staff"?"staff@parish.test":"admin@parish.test";
        details["password"]=Environment.GetEnvironmentVariable("PARISH_DEMO_PASSWORD")??"ParishDemo!26";
    }
    if(action is "record-new" or "record-edit") details["page"]=Get("pageNumber");
    if(action=="upload"){
        var file=form.Files.GetFile("document");
        if(file is null || file.Length<=0 || file.Length>2*1024*1024)
            return await Page(ctx,api,forms,hosted,spec,"Choose a PDF, JPEG, or PNG up to 2 MB.",form);
        using var data=new MemoryStream();
        await file.CopyToAsync(data,ctx.RequestAborted);
        details["name"]=file.FileName;
        details["content"]=Convert.ToBase64String(data.ToArray());
    }
    try{
        using var reply=await api.Send(ctx,path,method,details);
        if(!reply.IsSuccessStatusCode) return await Page(ctx,api,forms,hosted,spec,await ParishApi.Error(reply),form);
        ParishApi.ApplyCookies(ctx,reply,hosted);
        if(action is "person-new" or "record-new" or "request-new" or "staff-new"){
            using var result=JsonDocument.Parse(await reply.Content.ReadAsStreamAsync());
            destination=destination with {Id=result.RootElement.Int("id")};
        }
        return Results.Redirect(destination.Url());
    }catch(HttpRequestException){return await Page(ctx,api,forms,hosted,spec,"The parish service could not be reached.",form);}
});
app.Run();

static async Task<IResult> VisitorPage(HttpContext ctx,ParishApi api,IAntiforgery forms,bool signup,string? error=null,IFormCollection? values=null,bool documents=false,string verification=""){
    var state=new VisitorView(forms.GetAndStoreTokens(ctx).RequestToken??"",signup,ctx.Request.Query["created"]=="1",documents,ctx.Request.Query["submitted"]=="1",values){
        Error=error,Verification=verification,Notifications=ctx.Request.Query["section"]=="notifications" || values?["operation"].ToString()=="notifications"
    };
    try{
        state.Account=await api.Get(ctx,"/visitor/me");
        if(state.Account.ValueKind==JsonValueKind.Object){
            state.Alerts=await api.Get(ctx,state.Notifications?"/visitor/notifications":"/visitor/notifications/count");
            if(!state.Notifications) state.Data=await api.Get(ctx,documents?"/visitor/requests":"/visitor/appointments");
        }
        else if(ctx.Request.Cookies.ContainsKey("parish_visitor_step"))
            state.SignInStage=(await api.Get(ctx,"/visitor/passkey/stage")).S("stage");
        else if(verification=="status" && error is null && ctx.Request.Cookies.TryGetValue("parish_id_receipt",out var receipt)){
            using var reply=await api.Send(ctx,"/visitor/id-status","POST",new {receipt});
            if(!reply.IsSuccessStatusCode) state.Error=await ParishApi.Error(reply);
            else{
                using var result=JsonDocument.Parse(await reply.Content.ReadAsStreamAsync());
                state.IdReview=result.RootElement.Clone();
                state.Receipt=receipt;
            }
        }
    }catch(ParishApiException e){state.Error??=e.Message;}
    catch(HttpRequestException){state.Error??="The parish service could not be reached.";}
    return new RazorComponentResult<VisitorPortal>(new {State=state});
}

static async Task<IResult> Page(HttpContext ctx,ParishApi api,IAntiforgery forms,bool hosted,ViewSpec spec,string? error=null,IFormCollection? values=null){
    var state=new ParishView(spec,forms.GetAndStoreTokens(ctx).RequestToken??"",hosted,values,ctx.Request.Query){Error=error};
    try{
        state.User=await api.Get(ctx,"/me");
        if(state.User.ValueKind!=JsonValueKind.Object && ctx.Request.Cookies.ContainsKey("parish_step"))
            state.SignInStage=(await api.Get(ctx,"/passkey/stage")).S("stage");
        if(state.User.ValueKind==JsonValueKind.Object && state.User.Int("mustReset")==0){
            state.Alerts=await api.Get(ctx,spec.Name=="notifications"?"/notifications":"/notifications/count");
            if(spec.Name is "dashboard" or "reports" or "audit" or "backups" or "appointments" or "user-verification") state.Data=await api.Get(ctx,"/"+spec.Name+ctx.Request.QueryStringForApi());
            else if(spec.Name is "parishioners" or "records" or "requests" or "users"){
                if(spec.Id>0 && spec.Name!="users") state.Detail=await api.Get(ctx,$"/{spec.Name}/{spec.Id}");
                else state.Data=await api.Get(ctx,"/"+spec.Name+ctx.Request.QueryStringForApi());
                if(spec.Name=="records" && spec.Edit) state.Options=await api.Get(ctx,"/parishioners");
                if(spec.Name=="requests" && spec.Id>0 && state.Detail.Child("request").S("number").Length==0){
                    string kind=state.Detail.Child("request").S("type");
                    if(kind.Length>0) state.Options=await api.Get(ctx,"/records?type="+Uri.EscapeDataString(kind)+"&q="+Uri.EscapeDataString(ctx.Request.Query["source"].ToString()));
                }
            }
        }
    }catch(ParishApiException e){state.Error??=e.Message;}
    catch(HttpRequestException){state.Error??="The parish service could not be reached.";}
    return new RazorComponentResult<ParishPage>(new {State=state});
}

namespace ParishFrontend {
    public sealed class ParishApi(HttpClient client){
        public async Task<HttpResponseMessage> Send(HttpContext ctx,string path,string method="GET",object? body=null){
            using var request=new HttpRequestMessage(new HttpMethod(method),"/api"+path);
            if(ctx.Request.Cookies.TryGetValue("parish_session",out var token)&&token.Length==64)
                request.Headers.Authorization=new AuthenticationHeaderValue("Bearer",token);
            if(ctx.Request.Cookies.TryGetValue("parish_step",out var ticket)&&ticket.Length==64)
                request.Headers.TryAddWithoutValidation("X-Parish-Step",ticket);
            if(path.StartsWith("/visitor/",StringComparison.Ordinal) && ctx.Request.Cookies.TryGetValue("parish_visitor",out var visitor)&&visitor.Length==64)
                request.Headers.TryAddWithoutValidation("X-Parish-Visitor",visitor);
            if(path.StartsWith("/visitor/",StringComparison.Ordinal) && ctx.Request.Cookies.TryGetValue("parish_visitor_step",out var visitorStep)&&visitorStep.Length==64)
                request.Headers.TryAddWithoutValidation("X-Parish-Visitor-Step",visitorStep);
            if(body is not null) request.Content=JsonContent.Create(body);
            return await client.SendAsync(request,ctx.RequestAborted);
        }
        public async Task<JsonElement> Get(HttpContext ctx,string path){
            using var reply=await Send(ctx,path);
            if(!reply.IsSuccessStatusCode) throw new ParishApiException(await Error(reply));
            using var doc=JsonDocument.Parse(await reply.Content.ReadAsStreamAsync());
            return doc.RootElement.Clone();
        }
        public static async Task<string> Error(HttpResponseMessage response){
            try{using var doc=JsonDocument.Parse(await response.Content.ReadAsStreamAsync());return doc.RootElement.S("error");}
            catch(JsonException){return "The parish office could not complete this action.";}
        }
        public static void ApplyCookies(HttpContext ctx,HttpResponseMessage reply,bool hosted){
            Write("X-Parish-Session","parish_session",null);
            Write("X-Parish-Step","parish_step",TimeSpan.FromMinutes(5));
            Write("X-Parish-Visitor","parish_visitor",null);
            Write("X-Parish-Visitor-Step","parish_visitor_step",TimeSpan.FromMinutes(5));
            void Write(string header,string cookie,TimeSpan? maxAge){
                if(!reply.Headers.TryGetValues(header,out var values)) return;
                var value=values.SingleOrDefault()??"";
                var options=new CookieOptions{HttpOnly=true,Secure=hosted||ctx.Request.IsHttps,SameSite=SameSiteMode.Strict,
                    Path="/",IsEssential=true,MaxAge=maxAge};
                if(value.Length==0) ctx.Response.Cookies.Delete(cookie,options);
                else ctx.Response.Cookies.Append(cookie,value,options);
            }
        }
    }
    public sealed class ParishApiException(string message):Exception(message);
    public sealed class VisitorView(string csrf,bool signup,bool created,bool documents,bool submitted,IFormCollection? values){
        public string Csrf=>csrf;
        public bool Signup=>signup;
        public bool Created=>created;
        public bool Documents=>documents;
        public bool Submitted=>submitted;
        public JsonElement Account,Data,IdReview,Alerts;
        public bool Notifications;
        public string SignInStage="";
        public string Verification="",Receipt="";
        public string? Error;
        public string V(string key)=>values?[key].ToString()??"";
    }
    public record ViewSpec(string Name,long Id=0,bool Edit=false){
        static readonly string[] Valid=["dashboard","parishioners","records","requests","appointments","reports","users","user-verification","audit","backups","notifications"];
        public static ViewSpec FromQuery(IQueryCollection query)=> Parse(query["p"],query["id"],query["edit"]);
        public static ViewSpec FromForm(IFormCollection form)=> Parse(form["page"],form["id"],form["edit"]);
        static ViewSpec Parse(string? name,string? id,string? edit)=>new(Valid.Contains(name)?name!:"dashboard",long.TryParse(id,out var value)&&value>0?value:0,edit=="1");
        public string Url()=>"/?p="+Name+(Id>0?"&id="+Id:"")+(Edit?"&edit=1":"");
    }
    public sealed class ParishView(ViewSpec spec,string csrf,bool hosted,IFormCollection? values,IQueryCollection query){
        public ViewSpec Spec=>spec;
        public string Csrf=>csrf;
        public bool Hosted=>hosted;
        public JsonElement User,Data,Detail,Options,Alerts;
        public string SignInStage = "";
        public string? Error;
        public string Q(string key)=>query[key].ToString();
        public bool IsAdmin=>User.S("role")=="Administrator";
        public string V(string key,string fallback="")=>values is not null && values.TryGetValue(key,out var value)?value.ToString():fallback;
    }
    public static class ViewHelpers {
        public static JsonElement Child(this JsonElement element,string key)=>element.ValueKind==JsonValueKind.Object && element.TryGetProperty(key,out var value)?value:default;
        public static string S(this JsonElement element,string key){
            var next=element.Child(key);
            return next.ValueKind is JsonValueKind.Null or JsonValueKind.Undefined?"":next.ToString();
        }
        public static long Int(this JsonElement element,string key)=>long.TryParse(element.S(key),out var result)?result:0;
        public static IEnumerable<JsonElement> Items(this JsonElement element)=>element.ValueKind==JsonValueKind.Array?element.EnumerateArray().ToArray():[];
        public static string Date(string value)=>DateOnly.TryParseExact(value,"yyyy-MM-dd",out var date)?date.ToString("MMM d, yyyy",CultureInfo.InvariantCulture):value;
        public static string When(string value){
            if(!DateTimeOffset.TryParse(value,out var moment))return value;
            return moment.ToOffset(TimeSpan.FromHours(8)).ToString("MMM d, yyyy h:mm tt",CultureInfo.InvariantCulture);
        }
        public static string Slot(string value)=>DateTime.TryParseExact(value,"yyyy-MM-dd'T'HH:mm",CultureInfo.InvariantCulture,DateTimeStyles.None,out var time)
            ?time.ToString("MMM d, yyyy h:mm tt",CultureInfo.InvariantCulture):value;
        public static string QueryStringForApi(this HttpRequest request){
            string[] names=["q","type","status","from","to","days"];
            return QueryString.Create(names.Where(request.Query.ContainsKey).Select(name=>new KeyValuePair<string,string?>(name,request.Query[name]))).ToString();
        }
    }
}
