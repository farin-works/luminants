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
    JsonObject post(String path, Map<String,?> body) throws Exception { return request(path,body,false); }
    JsonObject postRetry(String path,Map<String,?> body)throws Exception{
        for(int attempt=0;;attempt++){
            try{return post(path,body);}
            catch(Failure e){if(attempt>=2||(e.status!=429&&e.status<500))throw e;}
            catch(java.io.IOException e){if(attempt>=2)throw e;}
            Thread.sleep(200L*(attempt+1));
        }
    }
    JsonObject get(String path) throws Exception { return request(path,null,true); }
    private JsonObject request(String path, Map<String,?> body, boolean get) throws Exception {
        var b=HttpRequest.newBuilder(base.resolve("/internal/v1/"+path)).timeout(Duration.ofSeconds(5)).header("Authorization","Bearer "+token);
        if(get) b.GET(); else b.header("Content-Type","application/json").POST(body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(gson.toJson(body)));
        var r=client.send(b.build(),HttpResponse.BodyHandlers.ofString());
        if(r.statusCode()<200 || r.statusCode()>=300) throw new Failure(r.statusCode());
        return r.body().isBlank()?new JsonObject():JsonParser.parseString(r.body()).getAsJsonObject();
    }
    static final class Failure extends Exception { final int status; Failure(int status){super("Backend HTTP "+status);this.status=status;} }
}
