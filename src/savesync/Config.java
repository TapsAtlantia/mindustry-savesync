package savesync;

import arc.*;
import arc.files.*;
import arc.struct.*;
import arc.util.*;
import arc.util.serialization.*;

/**
 * Per-device configuration and local sync state.
 *
 * Deliberately kept in its own file rather than in Core.settings, because settings.bin is itself
 * part of the synced file set: anything stored there would be uploaded to the repository and
 * copied onto every other device, including the access token.
 */
public class Config{
    /** Push automatically after every autosave. */
    public static final String pushAutosave = "autosave";
    /** Push only when quitting the game. */
    public static final String pushQuit = "quit";
    /** Never push automatically. */
    public static final String pushManual = "manual";

    //pre-filled so a new device only needs the token pasted in; both stay editable
    public String token = "", owner = "TapsAtlantia", repo = "mindustry-saves", branch = "main", device = "";
    public boolean pullOnLaunch = true;
    public String pushMode = pushAutosave;
    public int debounceMinutes = 5;
    /** Commit this device last synced to; used to tell "behind" from "ahead". */
    public String lastCommit = "";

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

    public boolean configured(){
        return !token.isEmpty() && !owner.isEmpty() && !repo.isEmpty();
    }

    public String describe(){
        return owner + "/" + repo + " (" + branch + ")";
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
                c.branch = j.getString("branch", c.branch);
                c.device = j.getString("device", "");
                c.pullOnLaunch = j.getBool("pullOnLaunch", true);
                c.pushMode = j.getString("pushMode", pushAutosave);
                c.debounceMinutes = j.getInt("debounceMinutes", 5);
                c.lastCommit = j.getString("lastCommit", "");
            }
        }catch(Throwable t){
            Log.err("[savesync] could not read config, using defaults", t);
        }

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
        try{
            Jval j = Jval.newObject();
            j.put("token", token);
            j.put("owner", owner);
            j.put("repo", repo);
            j.put("branch", branch);
            j.put("device", device);
            j.put("pullOnLaunch", pullOnLaunch);
            j.put("pushMode", pushMode);
            j.put("debounceMinutes", debounceMinutes);
            j.put("lastCommit", lastCommit);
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
