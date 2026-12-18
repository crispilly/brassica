package com.flauschcode.broccoli.sync;

import android.app.Application;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.widget.TextView;
import androidx.databinding.BindingAdapter;
import androidx.preference.PreferenceManager;
import androidx.sqlite.db.SupportSQLiteDatabase;
import com.flauschcode.broccoli.BroccoliApplication;
import com.flauschcode.broccoli.BroccoliDatabase;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import javax.inject.Inject;
import javax.inject.Singleton;

/** Sync state is private to Brassica. Deletion is recorded in the same transaction as the recipe. */
@Singleton
public final class SyncStore {
    private final BroccoliDatabase room;
    private final SharedPreferences prefs;

    @Inject public SyncStore(Application app, BroccoliDatabase room) {
        this.room = room;
        prefs = PreferenceManager.getDefaultSharedPreferences(app);
    }

    public static void install(SupportSQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS sync_links (scope TEXT NOT NULL, local_id INTEGER NOT NULL," +
                " uuid TEXT NOT NULL, base TEXT, remote_id INTEGER NOT NULL DEFAULT 0, rev INTEGER NOT NULL DEFAULT 0," +
                " deleted INTEGER NOT NULL DEFAULT 0, title TEXT, base_source INTEGER DEFAULT 0," +
                " PRIMARY KEY(scope,local_id), UNIQUE(scope,uuid))");
        db.execSQL("CREATE TABLE IF NOT EXISTS sync_origins (local_id INTEGER PRIMARY KEY, origin TEXT NOT NULL," +
                " source_id INTEGER NOT NULL, version INTEGER NOT NULL, imported TEXT, UNIQUE(origin,version))");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS sync_removed AFTER DELETE ON recipes BEGIN " +
                "DELETE FROM sync_origins WHERE local_id=OLD.recipeId; " +
                "DELETE FROM sync_links WHERE local_id=OLD.recipeId AND base IS NULL; " +
                "UPDATE sync_links SET deleted=1,title=OLD.title WHERE local_id=OLD.recipeId; END");
    }

    private SupportSQLiteDatabase db() { return room.getOpenHelper().getWritableDatabase(); }

    public String scope() {
        return prefs.getString("sync-server","") + "\n" + prefs.getString("sync-user","");
    }

    public static final class Link {
        public long id, remoteId, revision, sourceId, sourceVersion, baseSource;
        public String uuid, base, title, origin, imported;
        public boolean deleted;

        public void addOrigin(Map<String,Object> fields) {
            if (origin != null) {
                fields.put("origin", origin);
                fields.put("sourceId", sourceId);
                fields.put("sourceVersion", sourceVersion);
                fields.put("importedHash", imported);
            }
        }

        public String label() {
            String own = remoteId == 0 ? "Lokal #" + id : "#" + remoteId + " · Version " + revision;
            return origin == null ? own : own + " · Original #" + sourceId + " · Version " + sourceVersion;
        }
    }

    public Link link(long id) {
        Link l = new Link();
        l.id = id;
        try (Cursor c = db().query("SELECT uuid,base,remote_id,rev,deleted,title,base_source FROM sync_links WHERE scope=? AND local_id=?",
                new Object[]{scope(),id})) {
            if (c.moveToFirst()) {
                l.uuid=c.getString(0); l.base=c.getString(1); l.remoteId=c.getLong(2); l.revision=c.getLong(3);
                l.deleted=c.getInt(4)!=0; l.title=c.getString(5); l.baseSource=c.getLong(6);
            }
        }
        try (Cursor c=db().query("SELECT origin,source_id,version,imported FROM sync_origins WHERE local_id=?",new Object[]{id})) {
            if (c.moveToFirst()) {
                l.origin=c.getString(0); l.sourceId=c.getLong(1); l.sourceVersion=c.getLong(2); l.imported=c.getString(3);
            }
        }
        return l;
    }

    public Link ensure(long id) {
        db().execSQL("INSERT OR IGNORE INTO sync_links(scope,local_id,uuid) SELECT ?,recipeId,? FROM recipes WHERE recipeId=?",
                new Object[]{scope(),UUID.randomUUID().toString(),id});
        Link l=link(id);
        if (l.uuid==null || l.deleted) throw new IllegalStateException("Rezept wurde gelöscht.");
        return l;
    }

    public List<Link> deleted() { return links("SELECT local_id FROM sync_links WHERE scope=? AND deleted=1",scope()); }
    public List<Link> copies(String origin) { return links("SELECT local_id FROM sync_origins WHERE origin=? ORDER BY local_id",origin); }
    private List<Link> links(String sql,String key) {
        List<Link> list=new ArrayList<>();
        try (Cursor c=db().query(sql,new Object[]{key})) {
            while(c.moveToNext()) list.add(link(c.getLong(0)));
        }
        return list;
    }

    public void forget(String uuid) {
        db().execSQL("DELETE FROM sync_links WHERE scope=? AND uuid=?", new Object[]{scope(),uuid});
    }

    public void origin(long id,String origin,long sourceId,long version,String hash) {
        if (origin==null || origin.isEmpty()) return;
        db().execSQL("DELETE FROM sync_origins WHERE local_id=?", new Object[]{id});
        db().execSQL("INSERT INTO sync_origins VALUES(?,?,?,?,?)",new Object[]{id,origin,sourceId,version,hash});
    }

    public static long number(Object o) { return o instanceof Number ? ((Number)o).longValue() : 0; }

    public void remember(long id,Map<String,Object> data) {
        room.runInTransaction(() -> {
            String uuid=(String)data.get("uuid");
            long version=number(data.get("sourceVersion"));
            origin(id,(String)data.get("origin"),number(data.get("sourceId")),version,(String)data.get("importedHash"));
            forget(uuid);
            db().execSQL("INSERT OR REPLACE INTO sync_links(scope,local_id,uuid,base,remote_id,rev,base_source) VALUES(?,?,?,?,?,?,?)",
                    new Object[]{scope(),id,uuid,data.get("syncHash"),number(data.get("recipeId")),number(data.get("revision")),version});
        });
    }

    @BindingAdapter("recipeIdentity")
    public static void bind(TextView text,long id) {
        text.setTag(com.flauschcode.broccoli.R.id.details_title,id);
        text.setText(id==0 ? "" : "Lokal #"+id);
        if (id==0 || text.isInEditMode()) return;
        SyncStore store=((BroccoliApplication)text.getContext().getApplicationContext()).syncStore;
        CompletableFuture.supplyAsync(() -> store.link(id).label()).thenAccept(label -> text.post(() -> {
            if (Long.valueOf(id).equals(text.getTag(com.flauschcode.broccoli.R.id.details_title))) text.setText(label);
        }));
    }
}
