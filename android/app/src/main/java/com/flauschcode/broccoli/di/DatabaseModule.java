package com.flauschcode.broccoli.di;

import android.app.Application;

import androidx.room.Room;

import com.flauschcode.broccoli.BroccoliDatabase;
import com.flauschcode.broccoli.category.CategoryDAO;
import com.flauschcode.broccoli.recipe.RecipeDAO;

import javax.inject.Singleton;

import dagger.Module;
import dagger.Provides;

@Module
public class DatabaseModule {

    private final BroccoliDatabase database;

    private static final String DB_NAME = "broccoli";

    public DatabaseModule(Application application) {
        database = build(application,DB_NAME).build();
    }

    public static androidx.room.RoomDatabase.Builder<BroccoliDatabase> build(Application app, String name) {
        return Room.databaseBuilder(app, BroccoliDatabase.class, name)
                .addCallback(new androidx.room.RoomDatabase.Callback() {
                    @Override public void onOpen(androidx.sqlite.db.SupportSQLiteDatabase db) {
                        com.flauschcode.broccoli.sync.SyncStore.install(db);
                    }
                });
    }

    @Provides
    @Singleton
    BroccoliDatabase database () {
        return database;
    }

    @Provides
    @Singleton
    RecipeDAO recipeDAO(BroccoliDatabase database) {
        return database.recipeDAO();
    }

    @Provides
    @Singleton
    CategoryDAO categoryDAO(BroccoliDatabase database) {
        return database.categoryDAO();
    }

}
