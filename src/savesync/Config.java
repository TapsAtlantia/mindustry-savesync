package savesync;

import arc.*;
import arc.files.*;
import arc.struct.*;
import arc.util.*;
import arc.util.serialization.*;

import java.util.*;

/**
 * Per-device configuration and local sync state.
 *
 * Deliberately kept in its own file rather than in Core.settings, because settings.bin is itself
 * part of the synced file set: anything stored there would be uploaded to the repository and
 * copied onto every other device, including the access token.
 */
public class Config{
    //pre-filled so a new device only needs the token and username pasted in; all fields stay editable
    public String token = "", owner = "TapsAtlantia", repo = "mindustry-saves", user = "", device = "";
    /** Sync key (owner/repo#user) that last wrote or verified local files on this device. */
    public String activeSyncKey = "";
    /** syncKey -> last synced commit SHA; tracked per user/repo so switching users does not mix states. */
    public final ObjectMap<String, String> lastCommits = new ObjectMap<>();

    /** path -> "size:mtime:gitsha". Lets the indexer skip re-hashing files that have not changed. */
    public final ObjectMap<String, String> cache = new ObjectMap<>();

    public static Fi dir(){
        return Core.settings.getDataDirectory();
    }

    public static Fi file(){
        return dir().child("savesync.json");
    }

    public static Fi cacheFile(){
        return dir().child("savesync-cache.txt");
    }

    public static String normalizeUser(String raw){
        if(raw == null) return "";
        return raw.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", "-");
    }

    public static boolean validUser(String raw){
        String u = normalizeUser(raw);
        if(u.isEmpty() || u.length() > 64) return false;
        if(u.startsWith(".") || u.endsWith(".") || u.endsWith(".lock") || u.contains("..")) return false;
        for(int i = 0; i < u.length(); i++){
            char c = u.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
            if(!ok) return false;
        }
        return true;
    }

    /** Allows pasting "owner/repo" into the repository field without breaking setup. */
    public void normalize(){
        token = token == null ? "" : token.trim();
        owner = owner == null ? "" : owner.trim();
        repo = repo == null ? "" : repo.trim();
        device = device == null ? "" : device.trim();
        user = normalizeUser(user);

        int slash = repo.indexOf('/');
        if(slash > 0 && slash < repo.length() - 1){
            owner = repo.substring(0, slash).trim();
            repo = repo.substring(slash + 1).trim();
        }
    }

    public boolean repoConfigured(){
        return !token.isEmpty() && !owner.isEmpty() && !repo.isEmpty();
    }

    public boolean configured(){
        return repoConfigured() && validUser(user);
    }

    public String branch(){
        String u = normalizeUser(user);
        return u.isEmpty() ? "" : "users/" + u;
    }

    public String syncKey(){
        return (owner.trim() + "/" + repo.trim() + "#" + normalizeUser(user)).toLowerCase(Locale.ROOT);
    }

    public String lastCommit(){
        return lastCommits.get(syncKey(), "");
    }

    public void setLastCommit(String sha){
        String key = syncKey();
        if(sha == null || sha.isEmpty()){
            lastCommits.remove(key);
        }else{
            lastCommits.put(key, sha);
        }
    }

    public boolean switchedUser(){
        return !activeSyncKey.isEmpty() && !activeSyncKey.equals(syncKey());
    }

    public String activeUserLabel(){
        int hash = activeSyncKey.lastIndexOf('#');
        return hash >= 0 && hash + 1 < activeSyncKey.length() ? activeSyncKey.substring(hash + 1) : activeSyncKey;
    }

    public String describe(){
        String u = normalizeUser(user);
        return owner + "/" + repo + (u.isEmpty() ? "" : " (user: " + u + ")");
    }

    public static Config load(){
        Config c = new Config();

        try{
            Fi f = file();
            if(f.exists()){
                Jval j = Jval.read(f.readString("UTF-8"));
                //fall back to the field defaults, so a config missing a key keeps the built-in value
                c.token = j.getString("token", c.token);
                c.owner = j.getString("owner", c.owner);
                c.repo = j.getString("repo", c.repo);
                c.user = j.getString("user", "");
                c.device = j.getString("device", "");
                c.activeSyncKey = j.getString("activeSyncKey", "");

                if(j.has("lastCommits") && j.get("lastCommits").isObject()){
                    for(ObjectMap.Entry<String, Jval> e : j.get("lastCommits").asObject()){
                        String val = e.value.asString();
                        if(val != null && !val.isEmpty()) c.lastCommits.put(e.key, val);
                    }
                }
            }
        }catch(Throwable t){
            Log.err("[savesync] could not read config, using defaults", t);
        }

        c.normalize();
        if(c.device.isEmpty()) c.device = defaultDevice();

        //the hash cache is a plain text file: losing or corrupting it only costs a re-hash
        try{
            Fi f = cacheFile();
            if(f.exists()){
                for(String line : f.readString("UTF-8").split("\n")){
                    int tab = line.indexOf('\t');
                    if(tab > 0) c.cache.put(line.substring(0, tab), line.substring(tab + 1).trim());
                }
            }
        }catch(Throwable t){
            Log.err("[savesync] could not read hash cache", t);
        }

        return c;
    }

    public void save(){
        normalize();
        if(device.isEmpty()) device = defaultDevice();

        try{
            Jval j = Jval.newObject();
            j.put("token", token);
            j.put("owner", owner);
            j.put("repo", repo);
            j.put("user", user);
            j.put("device", device);
            j.put("activeSyncKey", activeSyncKey);

            Jval commits = Jval.newObject();
            for(ObjectMap.Entry<String, String> e : lastCommits){
                commits.put(e.key, e.value);
            }
            j.put("lastCommits", commits);

            file().writeString(j.toString(Jval.Jformat.formatted), false, "UTF-8");
        }catch(Throwable t){
            Log.err("[savesync] could not write config", t);
        }
    }

    public void saveCache(){
        try{
            StringBuilder sb = new StringBuilder();
            for(ObjectMap.Entry<String, String> e : cache){
                sb.append(e.key).append('\t').append(e.value).append('\n');
            }
            cacheFile().writeString(sb.toString(), false, "UTF-8");
        }catch(Throwable t){
            Log.err("[savesync] could not write hash cache", t);
        }
    }

    private static String defaultDevice(){
        try{
            String type = Core.app == null ? "device" : Core.app.getType().name().toLowerCase();
            String host = System.getProperty("user.name", "");
            return host.isEmpty() ? type : type + "-" + host;
        }catch(Throwable t){
            return "device";
        }
    }
}
