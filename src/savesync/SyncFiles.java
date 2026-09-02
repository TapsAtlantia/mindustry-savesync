package savesync;

import arc.files.*;
import arc.struct.*;

import java.nio.charset.*;
import java.security.*;

/**
 * Decides which files are synced, and hashes them the way git does.
 *
 * Using the git blob hash rather than a hash of our own means the repository tree *is* the remote
 * manifest: comparing local hashes against the tree returned by the API is enough to work out what
 * changed, in either direction, with no separate index file to drift out of date.
 */
public class SyncFiles{
    /** Directories that are synced, and the extension each one contributes. */
    private static final String[][] dirs = {
        {"saves", ".msav"},
        {"schematics", ".msch"},
        {"maps", ".msav"}
    };

    /** Everything the mod is allowed to read, write or delete. Anything else in the repo is left alone. */
    public static boolean managed(String path){
        if(path.equals("settings.bin")) return true;
        for(String[] d : dirs){
            if(path.startsWith(d[0] + "/") && path.endsWith(d[1]) && path.indexOf('/', d[0].length() + 1) < 0){
                return !path.endsWith("-backup.msav");
            }
        }
        return false;
    }

    /** Relative path -> file, for every file this device would sync. */
    public static ObjectMap<String, Fi> local(){
        ObjectMap<String, Fi> out = new ObjectMap<>();
        Fi root = Config.dir();

        Fi settings = root.child("settings.bin");
        if(settings.exists()) out.put("settings.bin", settings);

        for(String[] d : dirs){
            Fi dir = root.child(d[0]);
            if(!dir.exists() || !dir.isDirectory()) continue;

            for(Fi f : dir.list()){
                if(f.isDirectory()) continue;
                String path = d[0] + "/" + f.name();
                if(managed(path)) out.put(path, f);
            }
        }

        return out;
    }

    /**
     * Git blob hash of a file, reusing the cached value when size and mtime are unchanged.
     * This is what keeps a push from re-reading several megabytes of saves on every autosave.
     */
    public static String hash(Config config, String path, Fi file){
        String stat = file.length() + ":" + file.lastModified();
        String cached = config.cache.get(path);

        if(cached != null && cached.startsWith(stat + ":")){
            return cached.substring(stat.length() + 1);
        }

        String sha = blobSha(file.readBytes());
        config.cache.put(path, stat + ":" + sha);
        return sha;
    }

    /** The hash git would give this content: sha1("blob <length>\0" + content). */
    public static String blobSha(byte[] data){
        try{
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update(("blob " + data.length + "\u0000").getBytes(StandardCharsets.UTF_8));
            md.update(data);
            return hex(md.digest());
        }catch(NoSuchAlgorithmException e){
            throw new RuntimeException("SHA-1 unavailable", e);
        }
    }

    private static String hex(byte[] bytes){
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for(byte b : bytes){
            int v = b & 0xff;
            if(v < 0x10) sb.append('0');
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }
}
