package com.flauschcode.broccoli.sync;

import android.app.Application;
import android.os.Build;
import android.util.Base64;

import androidx.preference.PreferenceManager;

import android.content.SharedPreferences;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flauschcode.broccoli.FileUtils;
import com.flauschcode.broccoli.BroccoliDatabase;
import com.flauschcode.broccoli.recipe.RecipeDAO;
import com.flauschcode.broccoli.category.Category;
import com.flauschcode.broccoli.category.CategoryRepository;
import com.flauschcode.broccoli.recipe.Recipe;
import com.flauschcode.broccoli.recipe.RecipeRepository;
import com.flauschcode.broccoli.recipe.images.RecipeImageService;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import javax.inject.Inject;
import javax.inject.Singleton;

@Singleton
public class BrassicaSyncService {
    public enum Action { DOWNLOAD, UPLOAD, CONFLICT }

    public interface ProgressListener {
        void onProgress(int completed, int total, String title);
    }

    public static class SyncItem {
        public String uuid;
        public String title;
        public String localHash;
        public String remoteHash;
        public List<String> categories = new ArrayList<>();
        public Action action;
        public Recipe localRecipe;
        public boolean selected, localDeleted, remoteDeleted;
        public long revision;
        String scope;
        SyncStore.Link link;
        Map<String,Object> remote;
    }

    private final SyncStore store;
    private final RecipeDAO dao;
    private final BroccoliDatabase room;
    private final RecipeRepository recipeRepository;
    private final CategoryRepository categoryRepository;
    private final RecipeImageService imageService;
    private final ObjectMapper mapper = new ObjectMapper();
    private final SharedPreferences prefs;

    @Inject
    public BrassicaSyncService(
            Application application, SyncStore store, RecipeDAO dao, BroccoliDatabase room,
            RecipeRepository recipeRepository,
            CategoryRepository categoryRepository,
            RecipeImageService imageService
    ) {
        this.store=store; this.dao=dao; this.room=room;
        this.recipeRepository = recipeRepository;
        this.categoryRepository = categoryRepository;
        this.imageService = imageService;
        this.prefs = PreferenceManager.getDefaultSharedPreferences(application);
    }

    public void saveSettings(String server, String user) {
        prefs.edit()
                .putString("sync-server", normalizeServer(server))
                .putString("sync-user", user.trim())
                .apply();
    }

    public String getServer() {
        return prefs.getString("sync-server", "");
    }

    public String getUser() {
        return prefs.getString("sync-user", "");
    }

    /**
     * Passwörter werden ab 2.0.2 nicht mehr dauerhaft gespeichert.
     * Ein eventuell aus 2.0.0/2.0.1 vorhandenes Passwort wird nur noch
     * einmalig zur Erzeugung des Geräte-Keys benutzt und danach gelöscht.
     */
    public String getPassword() {
        return "";
    }

    public boolean hasSyncKey(String server, String user) {
        return tokenFor(server, user) != null;
    }

    private Map<String,Object> request(String method,String path,String token,Map<String,Object> body) throws IOException {
        try {
            return mapper.readValue(requestJson(method,getServer()+path,"Bearer "+token,
                    body == null ? null : mapper.writeValueAsBytes(body)),new TypeReference<Map<String,Object>>(){});
        } catch (IOException e) {
            if (isUnauthorized(e)) clearToken(getServer(),getUser());
            throw e;
        }
    }

    public CompletableFuture<String> shareWebLink(Recipe recipe) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                String token = tokenFor(getServer(),getUser());
                if (token==null) throw new IOException("Bitte zuerst synchronisieren.");
                SyncStore.Link link = store.ensure(recipe.getRecipeId());
                String hash = syncHash(recipe);
                Map<String,Object> check = new LinkedHashMap<>();
                check.put("uuid",link.uuid);
                check.put("baseHash",link.base);
                check.put("localHash",hash);
                check.put("sourceVersion",link.sourceVersion);
                check.put("baseRevision",link.revision);
                String path="/api/v1/share/recipe";
                Map<String,Object> answer=request("POST",path,token,check);
                if (Boolean.TRUE.equals(answer.get("upload"))) {
                    if (SyncStore.number(answer.get("revision"))!=link.revision) throw changed();
                    Map<String,Object> body=new LinkedHashMap<>();
                    body.put("recipe",uploadPayload(recipe,link,hash,link.base,link.revision,answer,false));
                    answer=request("POST",path,token,body);
                }
                if (!hash.equals(answer.get("syncHash")) || answer.get("url")==null) throw changed();
                store.remember(recipe.getRecipeId(),answer);
                return getServer()+answer.get("url");
            } catch (Exception e) { throw new CompletionException(e); }
        });
    }

    private static IOException changed() {
        return new IOException("Der Rezeptstand hat sich geändert. Bitte die Sync-Vorschau neu laden.");
    }

    public static void sort(List<SyncItem> items) {
        items.sort(Comparator.comparingInt((SyncItem i) -> i.action.ordinal())
                .thenComparing(i -> i.title == null ? "" : i.title,String.CASE_INSENSITIVE_ORDER));
    }

    @SuppressWarnings("unchecked")
    public CompletableFuture<List<SyncItem>> preview(String server,String user,String password) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                saveSettings(server,user);
                String token=ensureToken(server,user,password);
                Map<String,Object> response=request("GET","/api/v1/sync/manifest",token,null);
                if (SyncStore.number(response.get("version"))!=4)
                    throw new IOException("Bitte zuerst die passende Brassica-Webversion installieren.");
                Map<String,Map<String,Object>> remote=new LinkedHashMap<>();
                for (Map<String,Object> data : (List<Map<String,Object>>)response.get("items"))
                    remote.put((String)data.get("uuid"),data);
                List<SyncItem> result=new ArrayList<>();
                List<Recipe> recipes=recipeRepository.findAll().get();
                for (Recipe recipe:recipes) {
                    long id=recipe.getRecipeId();
                    SyncStore.Link link=store.link(id);
                    String hash=syncHash(recipe);
                    // A concurrent import may already have reached the same account on another device.
                    if (link.base==null && link.origin!=null) {
                        for (Map<String,Object> other:remote.values()) {
                            if (!Boolean.TRUE.equals(other.get("deleted")) && link.origin.equals(other.get("origin")) &&
                                    link.sourceVersion==SyncStore.number(other.get("sourceVersion"))) {
                                link.uuid=(String)other.get("uuid");
                                break;
                            }
                        }
                    }
                    if (link.uuid==null) link=store.ensure(id);
                    SyncItem i=item(link,recipe,remote.remove(link.uuid));
                    i.localHash=hash;
                    if (i.remoteDeleted) {
                        i.action=hash.equals(link.base) && link.sourceVersion==link.baseSource ? Action.DOWNLOAD : Action.CONFLICT;
                    } else if (i.remote==null) {
                        if (link.base!=null) throw new IOException("Serverstand fehlt. Bitte Server und Konto prüfen.");
                        i.action=Action.UPLOAD;
                    } else if (hash.equals(i.remoteHash) && link.sourceVersion==SyncStore.number(i.remote.get("sourceVersion"))) {
                        store.remember(id,i.remote);
                        continue;
                    } else if (hash.equals(link.base) && link.sourceVersion==link.baseSource) {
                        i.action=Action.DOWNLOAD;
                    } else if (i.remoteHash.equals(link.base) && link.revision==i.revision) {
                        i.action=Action.UPLOAD;
                    } else i.action=Action.CONFLICT;
                    result.add(i);
                }
                for (SyncStore.Link link:store.deleted()) {
                    SyncItem i=item(link,null,remote.remove(link.uuid));
                    if (i.remoteDeleted) { store.forget(link.uuid); continue; }
                    if (i.remote==null) continue;
                    i.action=i.remoteHash.equals(link.base) && link.revision==i.revision ? Action.UPLOAD : Action.CONFLICT;
                    result.add(i);
                }
                for (Map<String,Object> other:remote.values()) {
                    if (Boolean.TRUE.equals(other.get("deleted"))) continue;
                    SyncItem i=item(null,null,other);
                    i.action=Action.DOWNLOAD;
                    result.add(i);
                }
                for (SyncItem i:result) i.selected=i.action!=Action.CONFLICT;
                sort(result);
                return result;
            } catch (Exception e) { throw new CompletionException(e); }
        });
    }

    @SuppressWarnings("unchecked")
    private SyncItem item(SyncStore.Link link,Recipe local,Map<String,Object> remote) {
        SyncItem i=new SyncItem();
        i.scope=store.scope();
        i.link=link;
        i.localRecipe=local;
        i.remote=remote;
        i.localDeleted=link!=null && link.deleted;
        i.uuid=link==null ? (String)remote.get("uuid") : link.uuid;
        i.title=local!=null ? local.getTitle() : link==null ? "" : link.title;
        if (local!=null) i.categories=categoryNames(local);
        if (remote!=null) {
            i.remoteDeleted=Boolean.TRUE.equals(remote.get("deleted"));
            i.remoteHash=(String)remote.get("syncHash");
            i.revision=SyncStore.number(remote.get("revision"));
            if (local==null && !i.remoteDeleted) i.title=(String)remote.get("title");
            if (!i.remoteDeleted) i.categories=merge(i.categories,(List<String>)remote.get("categories"));
        }
        return i;
    }

    @SuppressWarnings("unchecked")
    public CompletableFuture<Integer> sync(String server,String user,String password,List<SyncItem> items,ProgressListener progress) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                if (!getServer().equals(normalizeServer(server)) || !getUser().equals(user.trim())) throw changed();
                String token=ensureToken(server,user,password);
                List<SyncItem> selected=new ArrayList<>();
                for (SyncItem i:items) if (i.selected && i.action!=Action.CONFLICT) selected.add(i);
                int done=0;
                for (SyncItem i:selected) {
                    if (!store.scope().equals(i.scope)) throw changed();
                    if (i.localRecipe!=null) {
                        Recipe current=dao.byId(i.link.id);
                        if (current==null || !syncHash(current).equals(i.localHash)) throw changed();
                    }
                    if (i.action==Action.UPLOAD) {
                        Map<String,Object> payload;
                        if (i.localDeleted) {
                            if (!store.link(i.link.id).deleted) throw changed();
                            payload=new LinkedHashMap<>();
                            payload.put("uuid",i.uuid);
                            payload.put("delete",true);
                            payload.put("baseHash",i.remoteHash);
                            payload.put("baseRevision",i.revision);
                        } else payload=uploadPayload(i.localRecipe,i.link,i.localHash,i.remoteHash,i.revision,i.remote,i.remoteDeleted);
                        Map<String,Object> body=new LinkedHashMap<>();
                        body.put("recipes",java.util.Collections.singletonList(payload));
                        Map<String,Object> result=request("POST","/api/v1/sync/apply",token,body);
                        Map<String,Object> saved=((List<Map<String,Object>>)result.get("results")).get(0);
                        if (!i.uuid.equals(saved.get("uuid"))) throw changed();
                        if (i.localDeleted && Boolean.TRUE.equals(saved.get("deleted"))) store.forget(i.uuid);
                        else if (i.localHash!=null && i.localHash.equals(saved.get("syncHash"))) store.remember(i.link.id,saved);
                        else throw changed();
                    } else download(token,i);
                    done++;
                    if (progress!=null) progress.onProgress(done,selected.size(),i.title);
                }
                return done;
            } catch(Exception e) { throw new CompletionException(e); }
        });
    }

    private Map<String,Object> uploadPayload(Recipe recipe,SyncStore.Link l,String hash,String base,long revision,
                                             Map<String,Object> remote,boolean restore) throws Exception {
        Map<String,Object> item=new LinkedHashMap<>();
        item.put("uuid",l.uuid);
        item.put("baseHash",base);
        item.put("baseRevision",revision);
        item.put("localHash",hash);
        item.put("data",dataFor(recipe));
        l.addOrigin(item);
        if (restore) item.put("restore",true);
        String image=imageHash(recipe);
        if (image==null) item.put("removeImage",true);
        else if (remote==null || !image.equals(remote.get("imageHash"))) {
            File f=imageService.findImage(recipe.getImageName());
            item.put("imageName",recipe.getImageName());
            item.put("imageBase64",Base64.encodeToString(java.nio.file.Files.readAllBytes(f.toPath()),Base64.NO_WRAP));
        }
        return item;
    }

    @SuppressWarnings("unchecked")
    private void download(String token,SyncItem i) throws Exception {
        String existing=i.localRecipe==null ? null : imageHash(i.localRecipe);
        String path="/api/v1/sync/recipes/"+URLEncoder.encode(i.uuid,"UTF-8");
        Map<String,Object> payload=request("GET",path+(existing==null?"":"?imageHash="+existing),token,null);
        if (!i.remoteHash.equals(payload.get("syncHash")) || i.revision!=SyncStore.number(payload.get("revision"))) throw changed();
        if (i.remoteDeleted) {
            if (!Boolean.TRUE.equals(payload.get("deleted"))) throw changed();
            room.runInTransaction(() -> {
                store.forget(i.uuid);
                dao.delete(i.localRecipe.getCoreRecipe());
            });
            if (existing!=null) imageService.deleteImage(i.localRecipe.getImageName());
            return;
        }
        Map<String,Object> data=(Map<String,Object>)payload.get("data");
        String image=(String)payload.get("imageHash");
        if (!combinedHash(contentHashFromData(data),image).equals(i.remoteHash)) throw changed();
        Recipe recipe=mapper.convertValue(data,Recipe.class);
        recipe.setRecipeId(i.localRecipe==null ? 0 : i.link.id);
        recipe.setImageName("");
        if (image!=null && image.equals(existing)) recipe.setImageName(i.localRecipe.getImageName());
        else if (image!=null) {
            byte[] raw=Base64.decode((String)payload.get("imageBase64"),Base64.DEFAULT);
            if (!sha256(raw).equals(image)) throw changed();
            File f=imageService.createTemporaryImageFileInCache((String)payload.get("imageName"));
            java.nio.file.Files.write(f.toPath(),raw);
            recipe.setImageName(f.getName());
            imageService.moveImage(f.getName()).get();
        }
        room.runInTransaction(() -> {
            long id=recipeRepository.saveImported(recipe);
            store.remember(id,payload);
        });
        if (existing!=null && !existing.equals(image)) imageService.deleteImage(i.localRecipe.getImageName());
    }

    private String ensureToken(String server, String user, String password) throws Exception {
        String existing = tokenFor(server, user);
        if (existing != null) {
            return existing;
        }

        String pairingPassword = password == null ? "" : password;
        if (pairingPassword.isEmpty()) {
            pairingPassword = prefs.getString("sync-password", "");
        }

        if (user == null || user.trim().isEmpty() || pairingPassword.isEmpty()) {
            throw new IOException("Für die erste Verbindung bitte Benutzername und Passwort eingeben. Danach verwendet Brassica nur noch den Geräte-Key.");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("deviceId", deviceId());
        body.put("deviceName", deviceName());

        String basic = Base64.encodeToString(
                (user.trim() + ":" + pairingPassword).getBytes(StandardCharsets.UTF_8),
                Base64.NO_WRAP
        );

        byte[] response = requestJson(
                "POST",
                normalizeServer(server) + "/api/v1/sync/token",
                "Basic " + basic,
                mapper.writeValueAsBytes(body)
        );

        Map<String, Object> root = mapper.readValue(
                response,
                new TypeReference<Map<String, Object>>() {}
        );

        String token = nullableString(root.get("token"));
        if (token == null || token.isEmpty()) {
            throw new IOException("Server hat keinen Sync-Key geliefert.");
        }

        prefs.edit()
                .putString("sync-token", token)
                .putString("sync-token-server", normalizeServer(server))
                .putString("sync-token-user", user.trim())
                .remove("sync-password")
                .apply();

        return token;
    }

    private String tokenFor(String server, String user) {
        String token = prefs.getString("sync-token", null);
        String tokenServer = prefs.getString("sync-token-server", "");
        String tokenUser = prefs.getString("sync-token-user", "");

        if (token == null || token.isEmpty()) {
            return null;
        }

        if (!normalizeServer(server).equals(tokenServer) || !safe(user).trim().equals(tokenUser)) {
            return null;
        }

        return token;
    }

    private void clearToken(String server, String user) {
        if (tokenFor(server, user) == null) {
            return;
        }

        prefs.edit()
                .remove("sync-token")
                .remove("sync-token-server")
                .remove("sync-token-user")
                .apply();
    }

    private String deviceId() {
        String id = prefs.getString("sync-device-id", null);
        if (id == null || id.isEmpty()) {
            id = UUID.randomUUID().toString();
            prefs.edit().putString("sync-device-id", id).apply();
        }
        return id;
    }

    private String deviceName() {
        String manufacturer = safe(Build.MANUFACTURER).trim();
        String model = safe(Build.MODEL).trim();
        String value = (manufacturer + " " + model).trim();
        return value.isEmpty() ? "Brassica Android" : value;
    }

    private byte[] requestJson(
            String method,
            String url,
            String authorization,
            byte[] body
    ) throws IOException {
        HttpURLConnection connection = (HttpURLConnection)new URL(url).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);
        connection.setRequestProperty("Accept", "application/json");

        if (authorization != null && !authorization.isEmpty()) {
            connection.setRequestProperty("Authorization", authorization);
        }

        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body);
            }
        }

        int code = connection.getResponseCode();
        InputStream in = code >= 200 && code < 300
                ? connection.getInputStream()
                : connection.getErrorStream();
        byte[] bytes = readAll(in);

        if (code < 200 || code >= 300) {
            throw new IOException("HTTP " + code + ": " + new String(bytes, StandardCharsets.UTF_8));
        }

        return bytes;
    }

    private byte[] readAll(InputStream in) throws IOException {
        if (in == null) {
            return new byte[0];
        }

        try (in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            FileUtils.copy(in, out);
            return out.toByteArray();
        }
    }

    private String normalizeServer(String value) {
        String server = value == null ? "" : value.trim();
        while (server.endsWith("/")) {
            server = server.substring(0, server.length() - 1);
        }
        return server;
    }

    private List<String> categoryNames(Recipe recipe) {
        Set<String> unique = new LinkedHashSet<>();
        if (recipe.getCategories() != null) {
            for (Category category : recipe.getCategories()) {
                if (category != null && category.getName() != null && !category.getName().trim().isEmpty()) {
                    unique.add(category.getName());
                }
            }
        }

        List<String> out = new ArrayList<>(unique);
        out.sort(String::compareTo);
        return out;
    }

    private List<String> merge(List<String> first, List<String> second) {
        Set<String> set = new LinkedHashSet<>(first);
        set.addAll(second);
        return new ArrayList<>(set);
    }

    private Map<String, Object> dataFor(Recipe recipe) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("title", safe(recipe.getTitle()));
        data.put("description", safe(recipe.getDescription()));
        data.put("directions", safe(recipe.getDirections()));
        data.put("ingredients", safe(recipe.getIngredients()));
        data.put("notes", safe(recipe.getNotes()));
        data.put("nutritionalValues", safe(recipe.getNutritionalValues()));
        data.put("preparationTime", safe(recipe.getPreparationTime()));
        data.put("servings", safe(recipe.getServings()));
        data.put("source", safe(recipe.getSource()));
        data.put("favorite", recipe.isFavorite());

        List<Map<String, String>> cats = new ArrayList<>();
        for (String name : categoryNames(recipe)) {
            Map<String, String> cat = new LinkedHashMap<>();
            cat.put("name", name);
            cats.add(cat);
        }
        data.put("categories", cats);

        return data;
    }

    public String syncHash(Recipe recipe) throws Exception {
        return combinedHash(contentHash(recipe),imageHash(recipe));
    }

    private String contentHash(Recipe recipe) throws Exception {
        return contentHashFromData(dataFor(recipe));
    }

    private String contentHashFromData(Map<String, Object> data) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeUtf8(out, "brassica-sync-v3");
        out.write(0);

        for (String field : java.util.Arrays.asList(
                "title",
                "description",
                "directions",
                "ingredients",
                "notes",
                "nutritionalValues",
                "preparationTime",
                "servings",
                "source"
        )) {
            writeField(out, field, valueAsString(data.get(field)));
        }

        writeUtf8(out, "favorite");
        out.write(0);
        writeUtf8(out, Boolean.TRUE.equals(data.get("favorite")) ? "1" : "0");
        out.write(0);

        List<String> categories = new ArrayList<>();
        Object categoriesObject = data.get("categories");
        if (categoriesObject instanceof List<?> list) {
            for (Object entry : list) {
                if (entry instanceof Map<?, ?> map) {
                    String name = valueAsString(map.get("name"));
                    if (!name.isEmpty() && !categories.contains(name)) {
                        categories.add(name);
                    }
                } else {
                    String name = valueAsString(entry);
                    if (!name.isEmpty() && !categories.contains(name)) {
                        categories.add(name);
                    }
                }
            }
        }
        categories.sort(String::compareTo);

        writeUtf8(out, "categories");
        out.write(0);
        writeUtf8(out, Integer.toString(categories.size()));
        out.write(0);

        for (String category : categories) {
            byte[] bytes = category.getBytes(StandardCharsets.UTF_8);
            writeUtf8(out, Integer.toString(bytes.length));
            out.write(0);
            out.write(bytes);
            out.write(0);
        }

        return sha256(out.toByteArray());
    }

    private void writeField(ByteArrayOutputStream out, String field, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeUtf8(out, field);
        out.write(0);
        writeUtf8(out, Integer.toString(bytes.length));
        out.write(0);
        out.write(bytes);
        out.write(0);
    }

    private void writeUtf8(ByteArrayOutputStream out, String value) throws IOException {
        out.write(value.getBytes(StandardCharsets.UTF_8));
    }

    private String valueAsString(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private String imageHash(Recipe recipe) throws Exception {
        if (recipe == null || recipe.getImageName() == null || recipe.getImageName().isEmpty()) {
            return null;
        }

        File file = imageService.findImage(recipe.getImageName());
        if (!file.isFile() || !file.canRead()) {
            throw new IOException("Bild fehlt oder ist nicht lesbar: " + recipe.getTitle());
        }

        return sha256(java.nio.file.Files.readAllBytes(file.toPath()));
    }

    private String combinedHash(String contentHash, String imageHash) {
        return sha256Unchecked(contentHash + ":" + safe(imageHash));
    }

    private String sha256(byte[] value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(value);
        return hex(hash);
    }

    private String sha256Unchecked(String value) {
        try {
            return sha256(value.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte value : bytes) {
            out.append(String.format("%02x", value));
        }
        return out.toString();
    }

    private boolean isUnauthorized(IOException e) {
        String message = e.getMessage();
        return message != null && message.startsWith("HTTP 401");
    }

    private String safe(String value) {
        return value == null ? "" : value;
    }

    private String safeTitle(String value) {
        String title = safe(value).trim();
        return title.isEmpty() ? "Rezept" : title;
    }

    private String nullableString(Object value) {
        if (value == null) {
            return null;
        }
        String string = String.valueOf(value);
        return "null".equals(string) ? null : string;
    }

}
