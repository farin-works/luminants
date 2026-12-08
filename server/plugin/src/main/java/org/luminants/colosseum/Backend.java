package org.luminants.colosseum;

import com.google.gson.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;

final class Backend {
    private final URI base;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final Gson gson = new Gson();
    volatile String token;
    Backend(String url, String token) {
        base = URI.create(url);
        if (base.getUserInfo()!=null || base.getQuery()!=null || base.getFragment()!=null || !("https".equals(base.getScheme()) || ("http".equals(base.getScheme()) && ("127.0.0.1".equals(base.getHost()) || "localhost".equals(base.getHost()))))) throw new IllegalArgumentException("Backend requires HTTPS or loopback HTTP");
        this.token=token;
    }
    JsonObject post(String path, Map<String,?> body) throws Exception { return request(path,body==null?null:gson.toJson(body),false); }
    JsonObject postEvent(PendingEvents.Event event)throws Exception{return request(event.path(),event.body()==null?null:event.body().toString(),false);}
    JsonObject get(String path) throws Exception { return request(path,null,true); }
    private JsonObject request(String path, String body, boolean get) throws Exception {
        var b=HttpRequest.newBuilder(base.resolve("/internal/v1/"+path)).timeout(Duration.ofSeconds(5)).header("Authorization","Bearer "+token);
        if(get) b.GET(); else b.header("Content-Type","application/json").POST(body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body));
        var r=client.send(b.build(),HttpResponse.BodyHandlers.ofString());
        if(r.statusCode()<200 || r.statusCode()>=300) throw new Failure(r.statusCode());
        return r.body().isBlank()?new JsonObject():JsonParser.parseString(r.body()).getAsJsonObject();
    }
    static final class Failure extends Exception { final int status; Failure(int status){super("Backend HTTP "+status);this.status=status;} }
}
