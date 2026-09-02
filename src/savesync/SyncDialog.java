package savesync;

import arc.*;
import arc.scene.ui.layout.*;
import arc.util.*;
import mindustry.*;
import mindustry.ui.dialogs.*;

/** Settings and manual controls for the sync. */
public class SyncDialog extends BaseDialog{
    private static final int uiTimeout = 30000;

    private final SaveSyncMod mod;
    private final Config config;
    private String status = "";

    public SyncDialog(SaveSyncMod mod){
        super("SaveSync");
        this.mod = mod;
        this.config = mod.config;

        addCloseButton();
        shown(this::rebuild);
    }

    private void rebuild(){
        cont.clear();
        cont.pane(t -> {
            t.defaults().pad(4f);

            t.add("Where saves are stored").color(arc.graphics.Color.lightGray).left().row();
            field(t, "GitHub user", config.owner, v -> config.owner = v.trim());
            field(t, "Repository", config.repo, v -> config.repo = v.trim());
            field(t, "Branch", config.branch, v -> config.branch = v.trim().isEmpty() ? "main" : v.trim());
            field(t, "Access token", config.token, v -> config.token = v.trim());

            t.add("").row();
            t.add("This device").color(arc.graphics.Color.lightGray).left().row();
            field(t, "Device name", config.device, v -> config.device = v.trim());

            t.add("").row();
            t.check("Sync on launch", config.pullOnLaunch, v -> config.pullOnLaunch = v).left().row();

            t.table(b -> {
                b.add("Push automatically: ").left();
                b.button(pushModeLabel(), () -> {
                    config.pushMode = nextPushMode();
                    config.save();
                    rebuild();
                }).width(220f);
            }).left().row();

            t.table(b -> {
                b.add("Wait between pushes: ").left();
                b.button(config.debounceMinutes + " min", () -> {
                    config.debounceMinutes = config.debounceMinutes >= 15 ? 1 : config.debounceMinutes + (config.debounceMinutes >= 5 ? 5 : 2);
                    config.save();
                    rebuild();
                }).width(220f);
            }).left().row();

            t.add("").row();
            t.table(b -> {
                b.defaults().width(190f).pad(4f);
                b.button("Save", () -> {
                    config.save();
                    setStatus("Settings saved.");
                });
                b.button("Test connection", this::test);
            }).row();

            t.table(b -> {
                b.defaults().width(190f).pad(4f);
                b.button("Push now", () -> push(false));
                b.button("Pull now", this::pull);
            }).row();

            t.add("").row();
            t.labelWrap(() -> status.isEmpty() ? defaultStatus() : status).width(460f).left().row();

            t.add("").row();
            t.button("Force push (overwrite what is stored)", () -> {
                Vars.ui.showConfirm("Overwrite stored saves?",
                    "This replaces everything in the repository with what is on this device.\n\n"
                    + "Any progress another device pushed and this one has not pulled will be lost.",
                    () -> push(true));
            }).width(400f).row();
        }).grow();
    }

    private void field(Table t, String label, String value, arc.func.Cons<String> setter){
        t.table(row -> {
            row.add(label + ": ").width(160f).left();
            row.field(value, setter).width(300f);
        }).left().row();
    }

    private String defaultStatus(){
        if(!config.configured()) return "Not configured yet. Fill in the fields above, then Save.";
        if(config.lastCommit.isEmpty()) return "Configured, but this device has not synced yet.";
        return "Last synced commit: " + config.lastCommit.substring(0, Math.min(8, config.lastCommit.length()));
    }

    private void setStatus(String text){
        Core.app.post(() -> status = text);
    }

    private String pushModeLabel(){
        if(Config.pushQuit.equals(config.pushMode)) return "when quitting";
        if(Config.pushManual.equals(config.pushMode)) return "never (manual)";
        return "after autosaves";
    }

    private String nextPushMode(){
        if(Config.pushAutosave.equals(config.pushMode)) return Config.pushQuit;
        if(Config.pushQuit.equals(config.pushMode)) return Config.pushManual;
        return Config.pushAutosave;
    }

    private boolean guard(){
        if(!config.configured()){
            setStatus("Fill in the user, repository and token first.");
            return false;
        }

        if(mod.busy()){
            setStatus("A sync is already running.");
            return false;
        }

        config.save();
        return true;
    }

    private void test(){
        if(!guard()) return;
        setStatus("Contacting GitHub...");

        Threads.daemon(() -> {
            try{
                String head = mod.core(uiTimeout).remoteHead();
                setStatus(head.isEmpty()
                    ? "Connected. The repository is empty, so the first push will fill it."
                    : "Connected. Stored commit: " + head.substring(0, Math.min(8, head.length())));
            }catch(Throwable t){
                setStatus("Failed: " + Strings.getSimpleMessage(t));
            }
        });
    }

    private void push(boolean force){
        if(!guard()) return;
        setStatus(force ? "Force pushing..." : "Pushing...");

        Threads.daemon(() -> {
            SyncCore.Result r = mod.runPush(uiTimeout, force);

            if(r == null){
                setStatus("Push failed. See the log for details.");
            }else if(r.conflict){
                setStatus("Push refused: " + r.message
                    + (r.remoteDevice.isEmpty() ? "" : " (last push from " + r.remoteDevice + ")")
                    + ". Pull first, or use Force push.");
            }else if(!r.changed()){
                setStatus("Already up to date; nothing to push.");
            }else{
                setStatus("Pushed " + r.uploaded + " file(s)"
                    + (r.deleted > 0 ? ", removed " + r.deleted : "") + ".");
            }
        });
    }

    private void pull(){
        if(!guard()) return;

        if(Vars.state != null && !Vars.state.isMenu()){
            Vars.ui.showInfo("Leave the current game before pulling, so a live save is not replaced underneath you.");
            return;
        }

        setStatus("Pulling...");

        Threads.daemon(() -> {
            //not live: the game has already read its settings, so a new settings.bin needs a restart
            SyncCore.Result r = mod.runPull(uiTimeout, false);

            if(r == null){
                setStatus("Pull failed. See the log for details.");
                return;
            }

            if(!r.changed()){
                setStatus("Already up to date; nothing to pull.");
                return;
            }

            StringBuilder sb = new StringBuilder("Pulled " + r.downloaded + " file(s)");
            if(r.deleted > 0) sb.append(", removed ").append(r.deleted);
            if(!r.remoteDevice.isEmpty()) sb.append(" from ").append(r.remoteDevice);
            sb.append(".");

            if(!r.missingMods.isEmpty()){
                sb.append(" Missing mods: ").append(r.missingMods.toString(", "));
            }

            setStatus(sb.toString());

            if(r.needsRestart){
                Core.app.post(() -> Vars.ui.showConfirm("Restart needed",
                    "Research and campaign progress were updated. Mindustry needs to restart to use them.\n\n"
                    + "Restart now?",
                    () -> Core.app.exit()));
            }
        });
    }
}
