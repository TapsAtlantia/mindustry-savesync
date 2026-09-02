package savesync;

import arc.util.*;
import mindustry.*;
import mindustry.gen.*;
import mindustry.mod.*;

/**
 * Keeps Mindustry saves, research and schematics in step across devices through a private GitHub
 * repository.
 *
 * Nothing syncs on its own. Every transfer is started from the Sync button on the main menu, and
 * the direction is always chosen explicitly. That is deliberate: devices can be at very different
 * points in a campaign, and any automatic rule would eventually guess wrong and overwrite the one
 * that was further ahead.
 */
public class SaveSyncMod extends Mod{
    /** Generous, since the player is watching a dialog and nothing else is blocked. */
    public static final int timeout = 30000;

    public final Config config;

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
    }

    @Override
    public void init(){
        dialog = new SyncDialog(this);

        try{
            Vars.ui.menufrag.addButton("Sync", Icon.refresh, () -> dialog.show());
        }catch(Throwable t){
            Log.err("[savesync] could not add the menu button", t);
        }

        //a second way in, in case the menu button is ever hidden by another mod's layout
        try{
            Vars.ui.settings.addCategory("SaveSync", t -> {
                t.button("Open SaveSync", () -> dialog.show()).width(400f).pad(8f).row();
                t.labelWrap(() -> "Repository: " + (config.configured() ? config.describe() : "not configured yet"))
                    .width(400f).pad(4f).row();
            });
        }catch(Throwable t){
            Log.err("[savesync] could not add the settings category", t);
        }
    }

    public SyncCore core(){
        SyncCore core = new SyncCore(config);
        core.setTimeout(timeout);
        return core;
    }
}
