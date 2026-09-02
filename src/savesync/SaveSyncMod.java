package savesync;

import arc.*;
import arc.util.*;
import mindustry.*;
import mindustry.game.EventType.*;
import mindustry.mod.*;

/**
 * Keeps Mindustry saves, research and schematics in step across devices through a private GitHub
 * repository.
 *
 * The interesting part is the constructor. Mindustry loads settings.bin before it loads mods, but
 * only caches the derived research state afterwards, so a mod constructor is the last moment at
 * which a freshly pulled settings.bin can still be picked up by the running game. Doing the launch
 * pull here is what makes switching devices free of restarts - which matters, because a heavily
 * modded install takes over a minute to start.
 *
 * Everything in the constructor is wrapped: a sync failure must never stop the game from starting.
 */
public class SaveSyncMod extends Mod{
    /** Kept short so a slow or missing network barely delays startup. */
    private static final int launchTimeout = 5000;
    /** Longer, because a push happens in the background where nobody is waiting. */
    private static final int backgroundTimeout = 20000;
    /** The game is closing, so wait a little but not forever. */
    private static final int exitTimeout = 8000;
    /** How often the worker wakes to consider pushing. */
    private static final long tick = 30000L;

    public final Config config;

    private SyncCore.Result launchResult;
    private Throwable launchError;

    private volatile boolean dirty, busy;
    private volatile long dirtySince;

    private SyncDialog dialog;

    public SaveSyncMod(){
        Config loaded;

        try{
            loaded = Config.load();
        }catch(Throwable t){
            loaded = new Config();
            Log.err("[savesync] could not load config", t);
        }

        config = loaded;

        try{
            if(config.configured() && config.pullOnLaunch){
                SyncCore core = new SyncCore(config);
                core.setTimeout(launchTimeout);

                String head = core.remoteHead();

                //only pay for a full pull when something actually moved
                if(!head.isEmpty() && !head.equals(config.lastCommit)){
                    Log.info("[savesync] remote moved, pulling before the game finishes loading");
                    launchResult = core.pull(true);
                }
            }
        }catch(Throwable t){
            launchError = t;
            Log.err("[savesync] launch sync failed, continuing without it", t);
        }
    }

    @Override
    public void init(){
        dialog = new SyncDialog(this);

        try{
            Vars.ui.settings.addCategory("SaveSync", t -> {
                t.button("Open SaveSync settings", () -> dialog.show()).width(400f).pad(8f).row();
                t.labelWrap(() -> "Repository: " + (config.configured() ? config.describe() : "not configured yet"))
                    .width(400f).pad(4f).row();
            });
        }catch(Throwable t){
            Log.err("[savesync] could not add the settings category", t);
        }

        //the only game-thread work this mod does: flip a flag
        Events.on(SaveWriteEvent.class, e -> {
            dirty = true;
            dirtySince = System.currentTimeMillis();
        });

        Events.on(ClientLoadEvent.class, e -> reportLaunch());

        Events.on(DisposeEvent.class, e -> pushOnExit());

        Threads.daemon("savesync-worker", this::work);
    }

    public SyncCore core(int timeout){
        SyncCore core = new SyncCore(config);
        core.setTimeout(timeout);
        return core;
    }

    public boolean busy(){
        return busy;
    }

    public void markDirty(){
        dirty = true;
        dirtySince = System.currentTimeMillis();
    }

    /** Tells the player what happened during the launch pull, once the UI actually exists. */
    private void reportLaunch(){
        try{
            if(launchError != null){
                Vars.ui.showInfoToast("SaveSync: could not reach GitHub at launch, working offline", 5f);
                launchError = null;
                return;
            }

            if(launchResult == null) return;

            SyncCore.Result r = launchResult;
            launchResult = null;

            if(!r.changed()) return;

            StringBuilder sb = new StringBuilder();
            sb.append("Pulled ").append(r.downloaded).append(" file(s)");
            if(r.deleted > 0) sb.append(", removed ").append(r.deleted);
            if(!r.remoteDevice.isEmpty()) sb.append(" from ").append(r.remoteDevice);
            sb.append(".");

            if(r.settingsChanged) sb.append("\nResearch and campaign progress were updated.");

            if(!r.missingMods.isEmpty()){
                sb.append("\n\nThese saves were made with mods that are not installed here:\n");
                sb.append(r.missingMods.toString(", "));
                sb.append("\n\nSaves that use them may not load until you install them.");
                Vars.ui.showInfo(sb.toString());
            }else{
                Vars.ui.showInfoToast(sb.toString(), 6f);
            }
        }catch(Throwable t){
            Log.err("[savesync] could not report the launch sync", t);
        }
    }

    /** Background loop. All hashing and network work happens here, never on the render thread. */
    private void work(){
        while(true){
            try{
                Threads.sleep(tick);

                if(busy || !dirty || !config.configured()) continue;
                if(Config.pushManual.equals(config.pushMode) || Config.pushQuit.equals(config.pushMode)) continue;

                long waited = System.currentTimeMillis() - dirtySince;
                if(waited < config.debounceMinutes * 60_000L) continue;

                dirty = false;
                runPush(backgroundTimeout, false);
            }catch(Throwable t){
                Log.err("[savesync] background sync failed", t);
            }
        }
    }

    private void pushOnExit(){
        try{
            if(!dirty || !config.configured()) return;
            if(Config.pushManual.equals(config.pushMode)) return;

            dirty = false;
            runPush(exitTimeout, false);
        }catch(Throwable t){
            Log.err("[savesync] push on exit failed", t);
        }
    }

    /** Returns the result, or null if it failed or was already running. */
    public SyncCore.Result runPush(int timeout, boolean force){
        if(busy) return null;
        busy = true;

        try{
            SyncCore.Result r = core(timeout).push(force);

            if(r.conflict){
                Log.warn("[savesync] push refused: " + r.message);
                dirty = true;
                Core.app.post(() -> {
                    try{
                        Vars.ui.showInfoToast("SaveSync: push refused - " + r.message + ". Open SaveSync settings to resolve.", 8f);
                    }catch(Throwable ignored){
                    }
                });
            }else if(r.changed()){
                Log.info("[savesync] pushed " + r.uploaded + " changed, " + r.deleted + " removed");
            }

            return r;
        }catch(Throwable t){
            Log.err("[savesync] push failed", t);
            dirty = true;
            return null;
        }finally{
            busy = false;
        }
    }

    public SyncCore.Result runPull(int timeout, boolean live){
        if(busy) return null;
        busy = true;

        try{
            return core(timeout).pull(live);
        }catch(Throwable t){
            Log.err("[savesync] pull failed", t);
            return null;
        }finally{
            busy = false;
        }
    }
}
