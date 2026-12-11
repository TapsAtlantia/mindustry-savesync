package savesync;

import arc.util.*;
import arc.util.Http.*;
import arc.util.serialization.*;

import java.io.*;
import java.net.*;
import java.nio.charset.*;

/**
 * Minimal blocking GitHub client.
 *
 * Every call runs on the caller's thread, which is always the sync worker or the launch thread and
 * never the render loop, so blocking is the simplest correct thing to do here.
 *
 * Note the PATCH handling: Arc's HttpMethod has no PATCH (HttpURLConnection rejects it outright),
 * so ref updates go out as POST with X-HTTP-Method-Override. This was verified against the live API
 * including the important half - a non-fast-forward update is still rejected with 422 rather than
 * silently overwriting another device's push.
 */
public class GitHubApi{
    private static final String root = "https://api.github.com";

    private final Config config;
    public int timeout = 15000;

    public GitHubApi(Config config){
        this.config = config;
    }

    /** A GitHub error carrying its status code, so callers can tell 404 from 409 from 422. */
    public static class ApiException extends IOException{
        public final int code;

        public ApiException(int code, String message){
            super(message);
            this.code = code;
        }
    }

    public String repoUrl(String suffix){
        return root + "/repos/" + config.owner + "/" + config.repo + suffix;
    }

    private HttpRequest base(HttpMethod method, String url){
        return Http.request(method, url)
            .header("Authorization", "Bearer " + config.token)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "mindustry-savesync")
            .timeout(timeout);
    }

    public Jval get(String suffix) throws IOException{
        return json(send(base(HttpMethod.GET, repoUrl(suffix))));
    }

    public Jval post(String suffix, Jval body) throws IOException{
        return json(send(base(HttpMethod.POST, repoUrl(suffix))
            .header("Content-Type", "application/json")
            .content(body.toString(Jval.Jformat.plain))));
    }

    public Jval put(String suffix, Jval body) throws IOException{
        return json(send(base(HttpMethod.PUT, repoUrl(suffix))
            .header("Content-Type", "application/json")
            .content(body.toString(Jval.Jformat.plain))));
    }

    public static String encode(String value){
        try{
            return URLEncoder.encode(value, "UTF-8");
        }catch(UnsupportedEncodingException e){
            return value;
        }
    }

    /** PATCH, tunnelled through POST - see the class comment. */
    public Jval patch(String suffix, Jval body) throws IOException{
        return json(send(base(HttpMethod.POST, repoUrl(suffix))
            .header("Content-Type", "application/json")
            .header("X-HTTP-Method-Override", "PATCH")
            .content(body.toString(Jval.Jformat.plain))));
    }

    /** Downloads a blob as raw bytes, skipping the base64 round trip the JSON form would need. */
    public byte[] blob(String sha) throws IOException{
        return send(base(HttpMethod.GET, repoUrl("/git/blobs/" + sha))
            .header("Accept", "application/vnd.github.raw"));
    }

    private static Jval json(byte[] body){
        return Jval.read(new String(body, StandardCharsets.UTF_8));
    }

    private byte[] send(HttpRequest request) throws IOException{
        final byte[][] out = new byte[1][];
        final IOException[] error = new IOException[1];

        request.error(t -> error[0] = translate(t)).block(r -> out[0] = r.getResult());

        if(error[0] != null) throw error[0];
        if(out[0] == null) throw new IOException("no response from GitHub");
        return out[0];
    }

    /**
     * The response body has to be read here, inside the error handler: Arc disconnects the
     * connection as soon as the handler returns, so by the time the exception reaches the caller
     * the body is gone and every failure would look identical.
     */
    private static IOException translate(Throwable t){
        if(t instanceof HttpStatusException){
            HttpStatusException e = (HttpStatusException)t;
            String body = "";

            try{
                body = e.response.getResultAsString();
            }catch(Throwable ignored){
            }

            String message = extractMessage(body);
            return new ApiException(e.status.code, "GitHub " + e.status.code + (message.isEmpty() ? "" : ": " + message));
        }

        if(t instanceof IOException) return (IOException)t;
        return new IOException(t.getClass().getSimpleName() + ": " + t.getMessage(), t);
    }

    private static String extractMessage(String body){
        try{
            Jval j = Jval.read(body);
            if(j.isObject() && j.has("message")) return j.getString("message", "");
        }catch(Throwable ignored){
        }
        return body.length() > 200 ? body.substring(0, 200) : body;
    }
}
