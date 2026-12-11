package savesync;

import arc.*;
import arc.files.*;
import arc.struct.*;
import arc.util.*;
import arc.util.serialization.*;
import mindustry.*;
import mindustry.core.*;
import mindustry.game.*;
import mindustry.mod.Mods.*;

import java.io.*;
import java.nio.charset.*;
//named explicitly rather than java.util.*, which would collide with arc.struct
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/** Push and pull, both built on the idea that the repository tree is the manifest. */
public class SyncCore{
    /** Where a downloaded settings.bin waits until the next launch can apply it safely. */
    public static final String stagedSettings = "savesync-staged-settings.bin";

    /** How many pre-pull backups to keep around. */
    private static final int keepBackups = 5;

    public final Config config;
    private final GitHubApi api;

    public SyncCore(Config config){
        this.config = config;
        this.api = new GitHubApi(config);
    }

    public static class Result{
        public boolean conflict, settingsChanged, needsRestart;
        public int uploaded, downloaded, deleted;
        public String commit = "", remoteDevice = "", message = "";
        public Seq<String> missingMods = new Seq<>();

        public boolean changed(){
            return uploaded + downloaded + deleted > 0;
        }
    }

    private static class Remote{
        String commit = "", tree = "";
        final ObjectMap<String, String> files = new ObjectMap<>();
    }

    /** A read-only comparison of this device against the repository. Changes nothing. */
    public static class Status{
        public boolean reachable, empty, neverSynced, remoteMoved, switchedUser;
        public String commit = "", device = "", activeUser = "", error = "";
        public int differing, localOnly, remoteOnly;

        public boolean inSync(){
            return differing + localOnly + remoteOnly == 0;
        }
    }

    public void setTimeout(int ms){
        api.timeout = ms;
    }

    /** Works out what differs in each direction, so the player can choose which way to sync. */
    public Status status(){
        Status s = new Status();

        try{
            Remote remote = fetchRemote();
            s.reachable = true;
            s.commit = remote.commit;
            s.empty = remote.commit.isEmpty();
            s.neverSynced = config.lastCommit().isEmpty();
            s.switchedUser = config.switchedUser();
            s.activeUser = config.activeUserLabel();
            s.remoteMoved = !s.empty && !remote.commit.equals(config.lastCommit());
            if(!s.empty) s.device = remoteDevice(remote);

            ObjectMap<String, Fi> local = SyncFiles.local();
            ObjectMap<String, String> hashes = new ObjectMap<>();
            for(ObjectMap.Entry<String, Fi> e : local){
                hashes.put(e.key, SyncFiles.hash(config, e.key, e.value));
            }
            config.saveCache();

            for(ObjectMap.Entry<String, String> e : hashes){
                String remoteSha = remote.files.get(e.key);
                if(remoteSha == null){
                    s.localOnly++;
                }else if(!remoteSha.equals(e.value)){
                    s.differing++;
                }
            }

            for(ObjectMap.Entry<String, String> e : remote.files){
                if(!SyncFiles.managed(e.key)) continue;
                if(!hashes.containsKey(e.key)) s.remoteOnly++;
            }
        }catch(Throwable t){
            s.error = t.getMessage() == null ? t.toString() : t.getMessage();
        }

        return s;
    }

    /** Cheap check used at launch: has anything been pushed since this device last synced? */
    public String remoteHead() throws IOException{
        String branch = config.branch();
        if(branch.isEmpty()) return "";
        try{
            return api.get("/git/ref/heads/" + branch).get("object").getString("sha", "");
        }catch(GitHubApi.ApiException e){
            if(e.code == 404 || e.code == 409) return "";
            throw e;
        }
    }

    /** Lists all user save banks currently stored in the repository. */
    public Seq<String> listUsers() throws IOException{
        Seq<String> users = new Seq<>();
        Jval refs;
        try{
            refs = api.get("/git/matching-refs/heads/users/");
        }catch(GitHubApi.ApiException e){
            if(e.code == 404 || e.code == 409) return users;
            throw e;
        }

        if(!refs.isArray()) return users;
        String prefix = "refs/heads/users/";
        for(Jval entry : refs.asArray()){
            String ref = entry.getString("ref", "");
            if(ref.startsWith(prefix)){
                String name = ref.substring(prefix.length());
                if(!name.isEmpty()) users.add(name);
            }
        }
        users.sort();
        return users;
    }

    /** One earlier sync, as shown in the history list. */
    public static class Commit{
        public String sha = "", summary = "", when = "";
    }

    /** The most recent syncs, newest first, so an earlier state can be restored. */
    public Seq<Commit> history(int limit) throws IOException{
        Seq<Commit> out = new Seq<>();
        String branch = config.branch();
        if(branch.isEmpty()) return out;

        Jval list;
        try{
            list = api.get("/commits?sha=" + GitHubApi.encode(branch) + "&per_page=" + limit);
        }catch(GitHubApi.ApiException e){
            if(e.code == 404 || e.code == 409) return out;
            throw e;
        }

        for(Jval entry : list.asArray()){
            Commit commit = new Commit();
            commit.sha = entry.getString("sha", "");

            Jval inner = entry.get("commit");
            String message = inner.get("message").asString();
            int newline = message.indexOf('\n');
            commit.summary = newline < 0 ? message : message.substring(0, newline);
            commit.when = describeTime(inner.get("committer").getString("date", ""));

            out.add(commit);
        }

        return out;
    }

    /** ISO timestamp -> local "yyyy-MM-dd HH:mm (3h ago)". Avoids java.time, which needs API 26. */
    private static String describeTime(String iso){
        try{
            SimpleDateFormat parser = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
            parser.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date date = parser.parse(iso);

            String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(date);
            long ago = (System.currentTimeMillis() - date.getTime()) / 1000L;

            String relative;
            if(ago < 90) relative = "just now";
            else if(ago < 5400) relative = (ago / 60) + " min ago";
            else if(ago < 172800) relative = (ago / 3600) + "h ago";
            else relative = (ago / 86400) + " days ago";

            return stamp + "  (" + relative + ")";
        }catch(Throwable t){
            return iso;
        }
    }

    private Remote fetchRemote() throws IOException{
        return fetchRemote("");
    }

    /** @param commit a specific commit to read, or empty for whatever the branch currently points at. */
    private Remote fetchRemote(String commit) throws IOException{
        Remote remote = new Remote();
        remote.commit = commit.isEmpty() ? remoteHead() : commit;
        if(remote.commit.isEmpty()) return remote;

        remote.tree = api.get("/git/commits/" + remote.commit).get("tree").getString("sha", "");
        Jval tree = api.get("/git/trees/" + remote.tree + "?recursive=1");

        if(tree.getBool("truncated", false)){
            throw new IOException("repository tree is too large to read in one request");
        }

        for(Jval entry : tree.get("tree").asArray()){
            if(!"blob".equals(entry.getString("type", ""))) continue;
            remote.files.put(entry.getString("path", ""), entry.getString("sha", ""));
        }

        return remote;
    }

    // ---------------------------------------------------------------- push

    public Result push(boolean force) throws IOException{
        return push(force, true);
    }

    /**
     * @param deleteMissing whether files in the repository that this device does not have should be
     *                      removed. False merges instead: another device's saves are left alone,
     *                      which is what you want when two devices have simply diverged rather than
     *                      one being behind.
     */
    public Result push(boolean force, boolean deleteMissing) throws IOException{
        Result result = new Result();
        Remote remote = fetchRemote();

        //refuse to discard another device's or another user's work unless explicitly told to
        if(!force && !remote.commit.isEmpty()){
            if(config.switchedUser()){
                result.conflict = true;
                result.commit = remote.commit;
                result.remoteDevice = remoteDevice(remote);
                result.message = "local saves on this device were last synced as '" + config.activeUserLabel()
                    + "', so pushing as '" + config.user + "' would overwrite '" + config.user + "'s saved data";
                return result;
            }

            if(!remote.commit.equals(config.lastCommit())){
                result.conflict = true;
                result.commit = remote.commit;
                result.remoteDevice = remoteDevice(remote);
                result.message = config.lastCommit().isEmpty()
                    ? "this device has never synced as '" + config.user + "', so pushing would discard what is already stored"
                    : "another device pushed since this one last synced";
                return result;
            }
        }

        ObjectMap<String, Fi> local = SyncFiles.local();
        ObjectMap<String, String> hashes = new ObjectMap<>();
        for(ObjectMap.Entry<String, Fi> e : local){
            hashes.put(e.key, SyncFiles.hash(config, e.key, e.value));
        }
        config.saveCache();

        Seq<Jval> entries = new Seq<>();

        for(ObjectMap.Entry<String, String> e : hashes){
            String remoteSha = remote.files.get(e.key);
            if(remoteSha != null && remoteSha.equals(e.value)) continue;
            entries.add(treeEntry(e.key, createBlob(local.get(e.key).readBytes())));
            result.uploaded++;
        }

        if(deleteMissing){
            for(ObjectMap.Entry<String, String> e : remote.files){
                if(!SyncFiles.managed(e.key) || hashes.containsKey(e.key)) continue;
                entries.add(treeEntry(e.key, null));
                result.deleted++;
            }
        }

        //meta.json carries the mod list other devices warn against, so it has to exist even when no
        //save data changed - otherwise a first push that happens to be a no-op would never write it
        boolean metaMissing = !remote.files.containsKey("meta.json");

        if(entries.isEmpty() && !metaMissing){
            result.commit = remote.commit;
            if(!remote.commit.isEmpty()){
                config.setLastCommit(remote.commit);
                config.activeSyncKey = config.syncKey();
                config.save();
            }
            return result;
        }

        entries.add(treeEntry("meta.json", createBlob(meta().getBytes(StandardCharsets.UTF_8))));

        Jval treeBody = Jval.newObject();
        if(!remote.tree.isEmpty()) treeBody.put("base_tree", remote.tree);
        Jval array = Jval.newArray();
        for(Jval entry : entries) array.add(entry);
        treeBody.put("tree", array);
        String newTree = api.post("/git/trees", treeBody).getString("sha", "");

        Jval commitBody = Jval.newObject();
        commitBody.put("message", config.device + " (" + config.user + "): " + result.uploaded + " changed, " + result.deleted + " removed");
        commitBody.put("tree", newTree);
        Jval parents = Jval.newArray();
        if(!remote.commit.isEmpty()) parents.add(Jval.valueOf(remote.commit));
        commitBody.put("parents", parents);
        String newCommit = api.post("/git/commits", commitBody).getString("sha", "");

        String branch = config.branch();
        if(remote.commit.isEmpty()){
            Jval body = Jval.newObject();
            body.put("ref", "refs/heads/" + branch);
            body.put("sha", newCommit);
            api.post("/git/refs", body);
        }else{
            Jval body = Jval.newObject();
            body.put("sha", newCommit);
            body.put("force", force);

            try{
                api.patch("/git/refs/heads/" + branch, body);
            }catch(GitHubApi.ApiException e){
                //422 is the fast-forward guard firing: someone pushed between our read and our write
                if(e.code == 422){
                    result.conflict = true;
                    result.message = "another device pushed while this sync was in progress";
                    return result;
                }
                throw e;
            }
        }

        config.setLastCommit(newCommit);
        config.activeSyncKey = config.syncKey();
        config.save();
        result.commit = newCommit;
        return result;
    }

    // ---------------------------------------------------------------- pull

    /**
     * @param live whether a freshly pulled settings.bin can be applied to the running game.
     *             True only during launch, before the game has read its settings; at any other time
     *             the in-memory copy would just overwrite the new file again on exit.
     */
    public Result pull(boolean live) throws IOException{
        return pull("", live);
    }

    /** @param commit an earlier sync to restore, or empty for the latest state. */
    public Result pull(String commit, boolean live) throws IOException{
        Result result = new Result();
        Remote remote = fetchRemote(commit);

        if(remote.commit.isEmpty()){
            result.message = "no saved data for user '" + config.user + "' yet";
            return result;
        }

        result.commit = remote.commit;
        result.remoteDevice = remoteDevice(remote);

        ObjectMap<String, Fi> local = SyncFiles.local();
        ObjectMap<String, String> hashes = new ObjectMap<>();
        for(ObjectMap.Entry<String, Fi> e : local){
            hashes.put(e.key, SyncFiles.hash(config, e.key, e.value));
        }

        Seq<String> write = new Seq<>(), remove = new Seq<>();

        for(ObjectMap.Entry<String, String> e : remote.files){
            if(!SyncFiles.managed(e.key)) continue;
            String current = hashes.get(e.key);
            if(current == null || !current.equals(e.value)) write.add(e.key);
        }

        for(ObjectMap.Entry<String, String> e : hashes){
            if(!remote.files.containsKey(e.key)) remove.add(e.key);
        }

        if(write.isEmpty() && remove.isEmpty()){
            config.setLastCommit(remote.commit);
            config.activeSyncKey = config.syncKey();
            config.save();
            return result;
        }

        result.settingsChanged = write.contains("settings.bin");

        backup();

        for(String path : write){
            byte[] data = api.blob(remote.files.get(path));
            result.downloaded++;

            if(path.equals("settings.bin")){
                //staged, not applied. The running game keeps campaign state - captured sectors, core
                //resources, campaign time - in memory, and writes it back to settings.bin as it runs.
                //Replacing the file now would just be overwritten by that stale state. It is applied
                //at the next launch instead, before the game has read any of it.
                Config.dir().child(stagedSettings).writeBytes(data, false);
                continue;
            }

            Fi target = Config.dir().child(path);
            target.parent().mkdirs();
            target.writeBytes(data, false);
            config.cache.put(path, target.length() + ":" + target.lastModified() + ":" + SyncFiles.blobSha(data));
        }

        for(String path : remove){
            Config.dir().child(path).delete();
            config.cache.remove(path);
            result.deleted++;
        }

        //campaign state is staged, so it only takes effect once the game restarts
        result.needsRestart = result.settingsChanged;

        //refreshing the slot list makes pulled saves appear without a restart
        try{
            if(Vars.control != null && Vars.control.saves != null) Vars.control.saves.load();
        }catch(Throwable t){
            Log.err("[savesync] could not refresh the save list", t);
        }

        result.missingMods = missingMods(remote);

        config.setLastCommit(remote.commit);
        config.activeSyncKey = config.syncKey();
        config.save();
        config.saveCache();
        return result;
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Applies a settings file left by an earlier download. Called from the mod constructor, which is
     * the last moment before the game reads any of this: Planet loads each sector's capture state and
     * stored resources during content init, which happens after mods are constructed.
     *
     * The clear() matters. Arc's loadValues merges into the existing map rather than replacing it, so
     * without clearing first this device would keep stale keys the uploading device no longer has,
     * and the result would be a blend of two devices instead of a copy of one.
     *
     * Universe is rebuilt because it reads campaign time and turn in Vars.init(), before mods load,
     * so its copy is from the old settings by the time we get here.
     */
    public static void applyStagedSettings(){
        Fi staged = Config.dir().child(stagedSettings);
        if(!staged.exists()) return;

        try{
            Fi target = Config.dir().child("settings.bin");
            target.writeBytes(staged.readBytes(), false);

            Core.settings.clear();
            Core.settings.loadValues(target);

            Vars.universe = new Universe();

            Log.info("[savesync] applied campaign progress from the last download");
        }catch(Throwable t){
            Log.err("[savesync] could not apply the staged settings", t);
        }finally{
            staged.delete();
        }
    }

    private String createBlob(byte[] data) throws IOException{
        Jval body = Jval.newObject();
        body.put("content", new String(Base64Coder.encode(data)));
        body.put("encoding", "base64");
        try{
            return api.post("/git/blobs", body).getString("sha", "");
        }catch(GitHubApi.ApiException e){
            //brand-new empty GitHub repos (0 commits) reject Git Data API calls with 409 until
            //one initial commit exists via the Contents API
            if(e.code == 409){
                bootstrapEmptyRepo();
                return api.post("/git/blobs", body).getString("sha", "");
            }
            throw e;
        }
    }

    private void bootstrapEmptyRepo() throws IOException{
        Jval body = Jval.newObject();
        body.put("message", "Initialize SaveSync repository");
        body.put("content", new String(Base64Coder.encode("SaveSync repository\n".getBytes(StandardCharsets.UTF_8))));
        api.put("/contents/README.md", body);
    }

    /** A null sha marks the path for deletion in the new tree. */
    private static Jval treeEntry(String path, String sha){
        Jval entry = Jval.newObject();
        entry.put("path", path);
        entry.put("mode", "100644");
        entry.put("type", "blob");
        entry.put("sha", sha);
        return entry;
    }

    private Jval remoteMeta(Remote remote){
        String sha = remote.files.get("meta.json");
        if(sha == null) return null;

        try{
            return Jval.read(new String(api.blob(sha), StandardCharsets.UTF_8));
        }catch(Throwable t){
            return null;
        }
    }

    private String remoteDevice(Remote remote){
        Jval meta = remoteMeta(remote);
        return meta == null ? "" : meta.getString("device", "");
    }

    /**
     * Mods the incoming saves were made with that are not installed here. A warning only - mods are
     * deliberately not synced, so this is how you find out which ones to install by hand.
     */
    private Seq<String> missingMods(Remote remote){
        Seq<String> missing = new Seq<>();

        try{
            Jval meta = remoteMeta(remote);
            if(meta == null || !meta.has("mods") || Vars.mods == null) return missing;

            Seq<String> installed = new Seq<>();
            for(LoadedMod mod : Vars.mods.list()) installed.add(mod.name);

            for(Jval mod : meta.get("mods").asArray()){
                String name = mod.asString();
                if(!installed.contains(name)) missing.add(name);
            }
        }catch(Throwable t){
            Log.err("[savesync] could not compare mod lists", t);
        }

        return missing;
    }

    private String meta(){
        Jval m = Jval.newObject();
        m.put("user", config.user);
        m.put("device", config.device);
        m.put("time", System.currentTimeMillis());
        m.put("build", Version.build + "." + Version.revision);

        Jval mods = Jval.newArray();
        try{
            if(Vars.mods != null){
                for(LoadedMod mod : Vars.mods.list()){
                    if(!"savesync".equals(mod.name)) mods.add(Jval.valueOf(mod.name));
                }
            }
        }catch(Throwable ignored){
        }
        m.put("mods", mods);

        return m.toString(Jval.Jformat.formatted);
    }

    /** Copies the current save set aside before a pull overwrites it. Three megabytes well spent. */
    private void backup(){
        try{
            Fi root = Config.dir().child("savesync-backup");
            Fi dir = root.child(String.valueOf(System.currentTimeMillis()));

            for(ObjectMap.Entry<String, Fi> e : SyncFiles.local()){
                Fi target = dir.child(e.key);
                target.parent().mkdirs();
                target.writeBytes(e.value.readBytes(), false);
            }

            Fi[] all = root.list();
            if(all.length > keepBackups){
                Seq<Fi> sorted = Seq.with(all).sort(f -> (float)Strings.parseLong(f.name(), 0L));
                for(int i = 0; i < sorted.size - keepBackups; i++) sorted.get(i).deleteDirectory();
            }
        }catch(Throwable t){
            Log.err("[savesync] backup before pull failed", t);
        }
    }
}
