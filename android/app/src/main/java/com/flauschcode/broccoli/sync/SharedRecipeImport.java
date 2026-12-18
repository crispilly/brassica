package com.flauschcode.broccoli.sync;

import android.app.Activity;
import androidx.appcompat.app.AlertDialog;
import com.flauschcode.broccoli.BroccoliDatabase;
import com.flauschcode.broccoli.recipe.Recipe;
import com.flauschcode.broccoli.recipe.RecipeDAO;
import com.flauschcode.broccoli.recipe.RecipeRepository;
import com.flauschcode.broccoli.recipe.images.RecipeImageService;
import com.flauschcode.broccoli.recipe.sharing.RecipeZipReader;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.zip.ZipInputStream;
import javax.inject.Inject;

public final class SharedRecipeImport {
    @Inject SyncStore store;
    @Inject BrassicaSyncService sync;
    @Inject RecipeZipReader reader;
    @Inject RecipeImageService images;
    @Inject RecipeRepository recipes;
    @Inject RecipeDAO dao;
    @Inject BroccoliDatabase db;
    @Inject public SharedRecipeImport() {}

    public int load(Activity activity, String url) throws Exception {
        HttpURLConnection conn=(HttpURLConnection)new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setRequestProperty("X-Brassica-Original","1");
        conn.setUseCaches(false);
        try {
            if (conn.getResponseCode()!=200) throw new IOException("HTTP "+conn.getResponseCode());
            String origin=conn.getHeaderField("X-Brassica-Origin");
            long version=conn.getHeaderFieldLong("X-Brassica-Version",0);
            long source=conn.getHeaderFieldLong("X-Brassica-Id",0);
            if (origin!=null && (!origin.matches("[a-fA-F0-9]{32}:[a-fA-F0-9-]{32,36}") || version<1 || source<1))
                throw new IOException("Ungültige Quellversion");
            List<SyncStore.Link> copies=origin==null ? new ArrayList<>() : store.copies(origin);
            for (SyncStore.Link l:copies) if (l.sourceVersion>=version) return -1;
            Recipe recipe;
            try (ZipInputStream zip=new ZipInputStream(conn.getInputStream())) {
                recipe=reader.read().unfavored().from(zip).orElseThrow(IOException::new);
            }
            String image=recipe.getImageName();
            try {
                long target=copies.isEmpty() ? 0 : choose(activity,recipe.getTitle(),source,version,copies);
                if (target<0) return 0;
                recipe.setRecipeId(target);
                String hash=sync.syncHash(recipe);
                if (!image.isEmpty()) images.moveImage(image).get();
                try {
                    return db.runInTransaction(() -> {
                        if (origin!=null) {
                            for (SyncStore.Link current:store.copies(origin))
                                if (current.sourceVersion>=version) return -1;
                            if (target!=0 && !origin.equals(store.link(target).origin)) throw new IOException("Kopie geändert");
                        }
                        long id=recipes.saveImported(recipe);
                        store.origin(id,origin,source,version,hash);
                        return 1;
                    });
                } catch (Exception e) {
                    if (!image.isEmpty()) images.deleteImage(image);
                    throw e;
                }
            } finally {
                if (!image.isEmpty()) images.deleteTemporaryImage(image);
            }
        } finally { conn.disconnect(); }
    }

    private long choose(Activity activity,String title,long source,long version,List<SyncStore.Link> copies) throws Exception {
        List<String> options=new ArrayList<>();
        for (SyncStore.Link copy:copies) {
            Recipe current=dao.byId(copy.id);
            boolean edited=current==null || !sync.syncHash(current).equals(copy.imported);
            options.add(copy.label()+"\nÜberschreiben"+(edited?" · eigene Änderungen gehen verloren":""));
        }
        options.add("Als zusätzliche Version speichern");
        options.add("Abbrechen");
        CompletableFuture<Long> selection=new CompletableFuture<>();
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) { selection.complete(-1L); return; }
            new AlertDialog.Builder(activity)
                .setTitle("Ältere Version dieses Rezepts gefunden\n"+title+" · Original #"+source+" · Version "+version)
                .setItems(options.toArray(new String[0]),(d,n)->selection.complete(
                        n<copies.size()?copies.get(n).id:n==copies.size()?0L:-1L))
                .setOnDismissListener(d->selection.complete(-1L)).show();
        });
        return selection.get();
    }
}
