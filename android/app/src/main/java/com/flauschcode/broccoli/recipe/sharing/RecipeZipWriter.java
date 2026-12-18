package com.flauschcode.broccoli.recipe.sharing;


import com.fasterxml.jackson.databind.ObjectMapper;
import com.flauschcode.broccoli.FileUtils;

import com.flauschcode.broccoli.recipe.Recipe;
import com.flauschcode.broccoli.recipe.images.RecipeImageService;

import java.io.File;
import java.io.IOException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.inject.Inject;

public class RecipeZipWriter {

    private final RecipeImageService recipeImageService;

    @Inject
    public RecipeZipWriter(RecipeImageService recipeImageService) {
        this.recipeImageService = recipeImageService;
    }

    public RecipeZipWriterBuilder write(Recipe recipe) {
        return new RecipeZipWriterBuilder(recipe);
    }

    public class RecipeZipWriterBuilder {

        private final Recipe recipe;

        public RecipeZipWriterBuilder(Recipe recipe) {
            this.recipe = recipe;
        }

        public void to(ZipOutputStream zos) throws IOException {
            String imageName=recipe.getImageName();
            File image=imageName==null || imageName.isEmpty() ? null : recipeImageService.findImage(imageName);
            if (image!=null && !image.isFile()) throw new IOException("Bild fehlt: "+imageName);
            String entry=image==null ? "" : "image.jpg";
            String title=recipe.getTitle().replaceAll("[^a-zA-Z0-9.\\-]", "_");
            zos.putNextEntry(new ZipEntry(title+".json"));
            ObjectMapper mapper=new ObjectMapper();
            com.fasterxml.jackson.databind.node.ObjectNode data=mapper.valueToTree(recipe);
            data.retain("title","description","directions","ingredients","notes","nutritionalValues",
                    "preparationTime","servings","source","favorite","categories");
            data.put("imageName",entry);
            zos.write(mapper.writeValueAsBytes(data));
            zos.closeEntry();
            if (image==null) return;
            zos.putNextEntry(new ZipEntry(entry));
            boolean jpeg;
            try (java.io.InputStream in=new java.io.FileInputStream(image)) {
                jpeg=in.read()==255 && in.read()==216;
            }
            if (jpeg) FileUtils.copy(image,zos);
            else {
                android.graphics.Bitmap bitmap=android.graphics.BitmapFactory.decodeFile(image.getAbsolutePath());
                if (bitmap==null) throw new IOException("Bild konnte nicht geladen werden.");
                try {
                    if (!bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,95,zos))
                        throw new IOException("JPEG-Export fehlgeschlagen.");
                } finally { bitmap.recycle(); }
            }
            zos.closeEntry();
        }
    }
}
