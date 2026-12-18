package com.flauschcode.broccoli.recipe;

import androidx.lifecycle.LiveData;
import androidx.room.Transaction;

import com.flauschcode.broccoli.category.Category;
import com.flauschcode.broccoli.category.CategoryRepository;
import com.flauschcode.broccoli.recipe.images.RecipeImageService;
import com.flauschcode.broccoli.seasons.SeasonalCalendar;
import com.flauschcode.broccoli.seasons.SeasonalCalendarHolder;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import javax.inject.Inject;
import javax.inject.Singleton;

@Singleton
public class RecipeRepository {
    public enum CategoryMatchMode { OR, AND }

    private final RecipeDAO recipeDAO;
    private final com.flauschcode.broccoli.BroccoliDatabase db;
    private final com.flauschcode.broccoli.category.CategoryDAO categories;
    private final RecipeImageService recipeImageService;
    private final SeasonalCalendarHolder seasonalCalendarHolder;
    private final CategoryRepository categoryRepository;

    @Inject
    RecipeRepository(com.flauschcode.broccoli.BroccoliDatabase db, com.flauschcode.broccoli.category.CategoryDAO categories, RecipeDAO recipeDAO, RecipeImageService recipeImageService, SeasonalCalendarHolder seasonalCalendarHolder, CategoryRepository categoryRepository) {
        this.recipeDAO = recipeDAO;
        this.db=db;
        this.categories=categories;
        this.recipeImageService = recipeImageService;
        this.seasonalCalendarHolder = seasonalCalendarHolder;
        this.categoryRepository = categoryRepository;
    }

    public LiveData<List<Recipe>> find(SearchCriteria criteria) {
        Category category = criteria.getCategory();
        String searchTerm = criteria.getSearchTerm();

        if (!criteria.getSeasonalTerms().isEmpty()) {
            String wildcardQuery = getSanitizedWildcardQuery(searchTerm);
            String seasonalTerm = buildQueryFor(criteria.getSeasonalTerms());
            return "".equals(searchTerm) ? recipeDAO.findSeasonal(seasonalTerm) : recipeDAO.searchForSeasonal(seasonalTerm, wildcardQuery);
        }

        if (!criteria.getCategories().isEmpty()) {
            List<Long> ids = criteria.getCategories().stream().map(Category::getCategoryId).collect(Collectors.toList());
            boolean all = criteria.getCategoryMatchMode() == CategoryMatchMode.AND;
            if ("".equals(searchTerm)) {
                return all ? recipeDAO.filterByAll(ids, ids.size()) : recipeDAO.filterByAny(ids);
            }
            String wildcardQuery = getSanitizedWildcardQuery(searchTerm);
            return all ? recipeDAO.filterByAllAndSearchFor(ids, ids.size(), wildcardQuery) : recipeDAO.filterByAnyAndSearchFor(ids, wildcardQuery);
        }

        if (category.equals(categoryRepository.getAllRecipesCategory()) || category.equals(categoryRepository.getFavoritesCategory())) {
            List<Boolean> favoriteStates = getChosenFavoriteStates(category);
            return "".equals(searchTerm) ? recipeDAO.findAll(favoriteStates) : recipeDAO.searchFor(getSanitizedWildcardQuery(searchTerm), favoriteStates);
        }
        if (category.equals(categoryRepository.getUnassignedRecipesCategory())) {
            return "".equals(searchTerm) ? recipeDAO.findUnassigned() : recipeDAO.searchForUnassigned(getSanitizedWildcardQuery(searchTerm));
        }
        if (category.equals(categoryRepository.getSeasonalRecipesCategory())) {
            String seasonalSearchTerm = getSeasonalSearchTerm();
            return "".equals(searchTerm) ? recipeDAO.findSeasonal(seasonalSearchTerm) : recipeDAO.searchForSeasonal(seasonalSearchTerm, getSanitizedWildcardQuery(searchTerm));
        }
        return "".equals(searchTerm) ? recipeDAO.filterBy(category.getCategoryId()) : recipeDAO.filterByAndSearchFor(category.getCategoryId(), getSanitizedWildcardQuery(searchTerm));
    }

    private static String getSanitizedWildcardQuery(String term) {
        String trailingDashesRemoved = term.replaceFirst("^-+", "");
        String quotesEscaped = trailingDashesRemoved.replace("\"", "");
        return String.format("%s*", quotesEscaped);
    }

    private String getSeasonalSearchTerm() {
        Optional<SeasonalCalendar> seasonalCalendarOptional = seasonalCalendarHolder.get();
        if (seasonalCalendarOptional.isPresent()) return buildQueryFor(seasonalCalendarOptional.get().getSearchTermsForCurrentMonth());
        return "";
    }

    private String buildQueryFor(Collection<String> seasonalTerms) {
        return seasonalTerms.stream().map(term -> "\"" + term + "\"").collect(Collectors.joining(" OR "));
    }

    private List<Boolean> getChosenFavoriteStates(Category category) {
        List<Boolean> states = new ArrayList<>(); states.add(Boolean.TRUE);
        if (!category.equals(categoryRepository.getFavoritesCategory())) states.add(Boolean.FALSE);
        return states;
    }

    public CompletableFuture<Long> insertOrUpdate(Recipe recipe) {
        return CompletableFuture.supplyAsync(() -> db.runInTransaction(() -> saveNow(recipe)));
    }

    /** Must be called inside a Room transaction together with the sync metadata. */
    public long saveImported(Recipe recipe) {
        List<Category> resolved=new ArrayList<>();
        for (Category category : recipe.getCategories()) {
            String name=category.getName();
            if (name==null || name.trim().isEmpty()) continue;
            Category found=categories.searchByName(name);
            if (found==null) {
                categories.insert(new Category(name));
                found=categories.searchByName(name);
            }
            if (!resolved.contains(found)) resolved.add(found);
        }
        recipe.setCategories(resolved);
        return saveNow(recipe);
    }

    private long saveNow(Recipe recipe) {
        long id=recipe.getRecipeId();
        if (id==0) id=recipeDAO.insert(recipe.getCoreRecipe());
        else {
            if (recipeDAO.byId(id)==null) throw new IllegalStateException("Rezept wurde bereits gelöscht.");
            recipeDAO.update(recipe.getCoreRecipe());
            recipeDAO.getCategoriesFor(id).forEach(recipeDAO::delete);
        }
        for (Category c:recipe.getCategories()) recipeDAO.insert(new RecipeCategoryAssociation(id,c.getCategoryId()));
        return id;
    }

    public CompletableFuture<Void> delete(Recipe recipe) {
        return CompletableFuture.runAsync(() -> recipeDAO.delete(recipe.getCoreRecipe()))
                .thenCompose(v -> recipe.getImageName().isEmpty() ? CompletableFuture.completedFuture(false)
                        : recipeImageService.deleteImage(recipe.getImageName())).thenApply(ignored -> null);
    }

    public CompletableFuture<List<Recipe>> findAll() { return CompletableFuture.supplyAsync(recipeDAO::findAll); }

    public static class SearchCriteria {
        private Category category;
        private String searchTerm;
        private List<String> seasonalTerms;
        private List<Category> categories = new ArrayList<>();
        private CategoryMatchMode categoryMatchMode = CategoryMatchMode.OR;

        public SearchCriteria(Category category, String searchTerm, List<String> seasonalTerms) {
            this.category=category; this.searchTerm=searchTerm; this.seasonalTerms=seasonalTerms;
        }
        public Category getCategory(){return category;} public void setCategory(Category c){category=c;}
        public String getSearchTerm(){return searchTerm;} public void setSearchTerm(String s){searchTerm=s;}
        public List<String> getSeasonalTerms(){return seasonalTerms;} public void setSeasonalTerms(List<String> s){seasonalTerms=s;}
        public List<Category> getCategories(){return categories;} public void setCategories(List<Category> c){categories=new ArrayList<>(c);}
        public CategoryMatchMode getCategoryMatchMode(){return categoryMatchMode;} public void setCategoryMatchMode(CategoryMatchMode m){categoryMatchMode=m;}
    }
}
