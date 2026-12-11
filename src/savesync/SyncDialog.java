package savesync;

import arc.*;
import arc.graphics.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import mindustry.*;
import mindustry.ui.dialogs.*;

/**
 * The whole interface: a status line, two explicit direction buttons, and the setup fields.
 *
 * There is deliberately no "just sync it" action. Upload and Download are separate choices because
 * only the player knows which device is actually further ahead.
 */
public class SyncDialog extends BaseDialog{
    private final SaveSyncMod mod;
    private final Config config;

    private volatile boolean busy;
    private boolean showToken;
    private String status = "", lastSyncKey = "";
    private SyncCore.Status last;

    public SyncDialog(SaveSyncMod mod){
        super("SaveSync");
        this.mod = mod;
        this.config = mod.config;
        this.lastSyncKey = config.syncKey();

        addCloseButton();
        shown(() -> {
            rebuild();
            if(config.configured()) check();
        });
    }

    private void rebuild(){
        cont.clear();
        cont.pane(t -> {
            t.defaults().pad(4f);

            t.labelWrap(() -> config.configured()
                ? "Active user: " + config.user + "  |  Repo: " + config.owner + "/" + config.repo
                : "Setup required: enter repository, username, and access token below.")
                .color(Color.lightGray).width(460f).left().row();

            t.labelWrap(() -> status.isEmpty()
                ? "Press Check to compare this device with " + (config.user.isEmpty() ? "the repository" : "'" + config.user + "' saves") + "."
                : status)
                .width(460f).left().row();

            t.add("").row();

            t.button("Check what differs", this::check).width(460f).row();

            t.add("").row();
            t.add("Choose a direction - whichever device is further ahead should upload.")
                .color(Color.lightGray).width(460f).wrap().left().row();

            t.button("Upload    (this device  ->  repository)", this::upload).width(460f).row();
            t.button("Download  (repository  ->  this device)", this::download).width(460f).row();

            t.add("").row();
            t.button("Earlier syncs (go back to an older save)", this::history).width(460f).row();

            t.add("").row();
            t.add("Setup").color(Color.lightGray).left().row();

            userField(t, "Username", config.user, v -> config.user = v);
            secretField(t, "Access token", config.token, v -> config.token = v.trim());
            field(t, "Repo owner", config.owner, v -> config.owner = v.trim());
            field(t, "Repository", config.repo, v -> config.repo = v.trim());
            field(t, "Device name", config.device, v -> config.device = v.trim());

            t.button("Save setup", () -> {
                if(!validateSetup()) return;
                config.save();
                clearIfKeyChanged();
                rebuild();
                status = "Setup saved for user '" + config.user + "'.";
            }).width(460f).row();
        }).grow();
    }

    private void field(Table t, String label, String value, arc.func.Cons<String> setter){
        t.table(row -> {
            row.add(label + ": ").width(150f).left();
            row.field(value, setter).width(300f);
        }).left().row();
    }

    private void userField(Table t, String label, String value, arc.func.Cons<String> setter){
        t.table(row -> {
            row.add(label + ": ").width(150f).left();
            row.field(value, setter).width(240f);
            row.button("pick", this::browseUsers).width(56f);
        }).left().row();
    }

    /** Same, but masked - this screen gets screenshotted and the token should not be readable. */
    private void secretField(Table t, String label, String value, arc.func.Cons<String> setter){
        t.table(row -> {
            row.add(label + ": ").width(150f).left();
            row.field(value, setter).width(240f).with(f -> {
                f.setPasswordCharacter('*');
                f.setPasswordMode(!showToken);
            });
            row.button(showToken ? "hide" : "show", () -> {
                showToken = !showToken;
                rebuild();
            }).width(56f);
        }).left().row();
    }

    private void setStatus(String text){
        Core.app.post(() -> status = text);
    }

    private void clearIfKeyChanged(){
        String key = config.syncKey();
        if(!key.equals(lastSyncKey)){
            last = null;
            lastSyncKey = key;
        }
    }

    private boolean validateSetup(){
        config.normalize();
        if(!config.repoConfigured()){
            status = "Enter the repo owner, repository, and access token first, then Save setup.";
            return false;
        }
        if(config.user.isEmpty()){
            status = "Enter a username first (e.g. taps or saul), then Save setup.";
            return false;
        }
        if(!Config.validUser(config.user)){
            status = "Invalid username. Use letters, numbers, -, _ or . (no '..' or '.lock').";
            return false;
        }
        return true;
    }

    private boolean guard(){
        if(!validateSetup()) return false;

        if(busy){
            status = "Still working...";
            return false;
        }

        clearIfKeyChanged();
        config.save();
        return true;
    }

    private void browseUsers(){
        config.normalize();
        if(!config.repoConfigured()){
            status = "Enter the repo owner, repository, and access token first.";
            return;
        }
        if(busy){
            status = "Still working...";
            return;
        }

        busy = true;
        status = "Loading users in repository...";
        config.save();

        Threads.daemon(() -> {
            try{
                Seq<String> users = mod.core().listUsers();
                busy = false;
                setStatus("");
                Core.app.post(() -> showUsers(users));
            }catch(Throwable t){
                busy = false;
                setStatus("Could not list users: " + t.getMessage());
            }
        });
    }

    private void showUsers(Seq<String> users){
        BaseDialog list = new BaseDialog("Users in repository");
        list.addCloseButton();

        list.cont.pane(t -> {
            t.defaults().pad(5f);

            t.add("Pick a user save bank, or close and type any new username in Setup.")
                .color(Color.lightGray).width(440f).wrap().left().row();

            if(users.isEmpty()){
                t.add("No users saved in this repository yet.\nType a username and Upload to create one.")
                    .width(440f).wrap().left().row();
                return;
            }

            for(String u : users){
                String label = u.equals(config.user) ? u + "  (selected)" : u;
                t.button(label, () -> {
                    config.user = u;
                    config.save();
                    clearIfKeyChanged();
                    list.hide();
                    rebuild();
                    check();
                }).width(440f).row();
            }
        }).grow();

        list.show();
    }

    private void check(){
        if(!guard()) return;
        busy = true;
        status = "Checking...";

        Threads.daemon(() -> {
            SyncCore.Status s = mod.core().status();
            last = s;
            lastSyncKey = config.syncKey();
            busy = false;

            if(!s.reachable){
                setStatus("Could not reach GitHub: " + s.error);
                return;
            }

            if(s.empty){
                setStatus("No saved data for user '" + config.user + "' yet. Upload from whichever device is furthest ahead.");
                return;
            }

            StringBuilder sb = new StringBuilder();
            sb.append("User '").append(config.user).append("' last synced by ")
                .append(s.device.isEmpty() ? "another device" : s.device).append(".\n");

            if(s.inSync()){
                sb.append("This device matches it exactly - nothing to do.");
            }else{
                if(s.differing > 0) sb.append(s.differing).append(" file(s) differ. ");
                if(s.localOnly > 0) sb.append(s.localOnly).append(" file(s) only here. ");
                if(s.remoteOnly > 0) sb.append(s.remoteOnly).append(" file(s) only in the repository. ");
                sb.append("\n\nUpload keeps this device's version; Download keeps '").append(config.user).append("'s.");
            }

            if(s.switchedUser){
                sb.append("\n\nNote: this device's local saves were last synced as '").append(s.activeUser).append("'.");
            }else if(s.neverSynced){
                sb.append("\n\nThis device has never synced as '").append(config.user).append("' before.");
            }

            setStatus(sb.toString());
        });
    }

    private void upload(){
        if(!guard()) return;
        busy = true;
        status = "Checking before upload...";

        Threads.daemon(() -> {
            SyncCore.Status s = mod.core().status();
            last = s;
            lastSyncKey = config.syncKey();
            busy = false;

            if(!s.reachable){
                setStatus("Could not reach GitHub: " + s.error);
                return;
            }

            //if the repository holds saves this device never had, deleting them is almost never intended
            if(s.remoteOnly > 0){
                Core.app.post(() -> askAboutExtras(s));
            }else{
                doUpload(false, true);
            }
        });
    }

    private void askAboutExtras(SyncCore.Status s){
        BaseDialog ask = new BaseDialog("Keep the other device's saves?");

        ask.cont.pane(t -> t.labelWrap(
            "The repository has " + s.remoteOnly + " save file(s) that are not on this device, "
            + "almost certainly from another one.\n\n"
            + "REPLACE ALL makes every device match this one. Those " + s.remoteOnly
            + " file(s) are removed, and this device's state becomes the current one everywhere. "
            + "They stay in the history if you ever want them back.\n\n"
            + "KEEP BOTH uploads this device's " + (s.differing + s.localOnly)
            + " file(s) but leaves the others in place.")
            .width(470f)).grow();

        ask.buttons.button("Cancel", ask::hide).width(120f);
        ask.buttons.button("Keep both", () -> {
            ask.hide();
            doUpload(false, false);
        }).width(150f);
        ask.buttons.button("Replace all", () -> {
            ask.hide();
            doUpload(false, true);
        }).width(150f);

        ask.show();
    }

    private void doUpload(boolean force, boolean deleteMissing){
        busy = true;
        status = force ? "Overwriting..." : "Uploading...";

        Threads.daemon(() -> {
            SyncCore.Result r;

            try{
                r = mod.core().push(force, deleteMissing);
            }catch(Throwable t){
                busy = false;
                setStatus("Upload failed: " + t.getMessage());
                return;
            }

            busy = false;

            if(r.conflict){
                //the repository moved since this device last synced (or local files belong to another user) - never overwrite without asking
                String who = r.remoteDevice.isEmpty() ? "another device" : r.remoteDevice;
                setStatus("Upload stopped: " + r.message + ".");

                String detail = config.switchedUser()
                    ? "This device's local saves were last synced as '" + config.activeUserLabel()
                      + "', while user '" + config.user + "' already has saves from " + who + ".\n\n"
                    : "User '" + config.user + "' holds changes from " + who + " that this device has never downloaded.\n\n";

                Core.app.post(() -> Vars.ui.showConfirm("Overwrite '" + config.user + "' saves?",
                    detail + "Continue? The previous state stays in the repository's history either way.",
                    () -> doUpload(true, deleteMissing)));
                return;
            }

            last = null;
            report(r, "Uploaded");
        });
    }

    private void download(){
        if(!guard()) return;

        if(Vars.state != null && !Vars.state.isMenu()){
            Vars.ui.showInfo("Leave the current game first, so a save in progress is not replaced underneath you.");
            return;
        }

        SyncCore.Status s = last;

        if(s != null && (s.localOnly > 0 || s.differing > 0)){
            Vars.ui.showConfirm("Replace this device's saves?",
                "This device has " + (s.localOnly + s.differing) + " file(s) that differ from user '" + config.user + "'.\n\n"
                + "Downloading replaces them. A copy is kept in savesync-backup first.\n\n"
                + "Continue?",
                this::doDownload);
            return;
        }

        if(config.switchedUser()){
            Vars.ui.showConfirm("Switch local saves to '" + config.user + "'?",
                "Local saves on this device were last synced as '" + config.activeUserLabel() + "'.\n\n"
                + "Downloading replaces them with '" + config.user + "' saves. A copy is kept in savesync-backup first.\n\n"
                + "Continue?",
                this::doDownload);
            return;
        }

        doDownload();
    }

    private void doDownload(){
        busy = true;
        status = "Downloading...";

        Threads.daemon(() -> {
            try{
                //never live: the game has already read its settings, so new research needs a restart
                SyncCore.Result r = mod.core().pull(false);
                busy = false;
                last = null;
                report(r, "Downloaded");

                if(r.needsRestart){
                    Core.app.post(() -> Vars.ui.showConfirm("Restart to finish",
                        "Captured sectors, core resources and research have downloaded but are NOT applied yet.\n\n"
                        + "Mindustry has to restart to load them. The running game holds its own campaign\n"
                        + "state in memory and would write that back over them otherwise.\n\n"
                        + "Restart now?",
                        () -> Core.app.exit()));
                }
            }catch(Throwable t){
                busy = false;
                setStatus("Download failed: " + t.getMessage());
            }
        });
    }

    // ---------------------------------------------------------------- history

    private void history(){
        if(!guard()) return;
        busy = true;
        status = "Loading earlier syncs...";

        Threads.daemon(() -> {
            try{
                Seq<SyncCore.Commit> commits = mod.core().history(10);
                busy = false;
                setStatus("");
                Core.app.post(() -> showHistory(commits));
            }catch(Throwable t){
                busy = false;
                setStatus("Could not load history: " + t.getMessage());
            }
        });
    }

    private void showHistory(Seq<SyncCore.Commit> commits){
        BaseDialog list = new BaseDialog("Earlier syncs (" + config.user + ")");
        list.addCloseButton();

        list.cont.pane(t -> {
            t.defaults().pad(6f);

            if(commits.isEmpty()){
                t.add("Nothing has been synced for '" + config.user + "' yet.").row();
                return;
            }

            t.add("Newest first. Restoring only changes this device.")
                .color(Color.lightGray).width(500f).wrap().left().row();

            for(SyncCore.Commit commit : commits){
                boolean current = !config.switchedUser() && commit.sha.equals(config.lastCommit());

                t.table(row -> {
                    row.left();
                    row.labelWrap(commit.when + "\n" + commit.summary).width(370f).left();

                    if(current){
                        row.add("on this\ndevice").color(Color.lightGray).width(120f);
                    }else{
                        row.button("Restore", () -> {
                            list.hide();
                            confirmRestore(commit);
                        }).width(120f);
                    }
                }).width(510f).left().row();
            }
        }).grow();

        list.show();
    }

    private void confirmRestore(SyncCore.Commit commit){
        if(Vars.state != null && !Vars.state.isMenu()){
            Vars.ui.showInfo("Leave the current game first, so a save in progress is not replaced underneath you.");
            return;
        }

        Vars.ui.showConfirm("Go back to this sync?",
            commit.when + "\n" + commit.summary + "\n\n"
            + "This device is rolled back to that point - saves and research both. The current files\n"
            + "are copied to savesync-backup first.\n\n"
            + "Nothing in the repository changes - it keeps the newer state, and uploading afterwards\n"
            + "will ask before replacing it.",
            () -> restore(commit));
    }

    private void restore(SyncCore.Commit commit){
        busy = true;
        status = "Restoring...";

        Threads.daemon(() -> {
            try{
                SyncCore.Result r = mod.core().pull(commit.sha, false);
                busy = false;
                last = null;

                if(!r.changed()){
                    setStatus("This device already matches that sync.");
                    return;
                }

                report(r, "Restored");

                if(r.needsRestart){
                    Core.app.post(() -> Vars.ui.showConfirm("Restart to finish",
                        "The earlier campaign state has downloaded but is NOT applied yet.\n\n"
                        + "Mindustry has to restart to load it. The running game holds its own campaign\n"
                        + "state in memory and would write that back over it otherwise.\n\n"
                        + "Restart now?",
                        () -> Core.app.exit()));
                }
            }catch(Throwable t){
                busy = false;
                setStatus("Restore failed: " + t.getMessage());
            }
        });
    }

    private void report(SyncCore.Result r, String verb){
        if(!r.changed()){
            setStatus("Already in sync - nothing needed to move.");
            return;
        }

        StringBuilder sb = new StringBuilder(verb + " ");
        sb.append(verb.equals("Uploaded") ? r.uploaded : r.downloaded).append(" file(s)");
        if(r.deleted > 0) sb.append(", removed ").append(r.deleted);
        sb.append(".");

        if(!r.missingMods.isEmpty()){
            sb.append("\n\nThese saves were made with mods that are not installed here:\n");
            sb.append(r.missingMods.toString(", "));
            sb.append("\n\nSaves using them may not load until you install them.");
        }

        setStatus(sb.toString());
    }
}
