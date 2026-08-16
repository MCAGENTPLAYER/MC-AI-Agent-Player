package com.aibot.mod.task;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.Level;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.List;

/**
 * 配方查询工具 — 输入物品名，返回该物品的合成配方（材料/数量/产出）+ 子配方（材料是否可再合成）。
 * <p>
 * 只读查询，不执行任何合成。复用 CraftTask 的配方解析思路（RecipeManager → 找 RecipeType.CRAFTING 匹配产出）。
 * 供 query_recipe 工具调用，解决"大模型对 MC 合成表记忆不可靠"的问题——AI 不知道怎么造时主动查。
 */
public class RecipeQuery {

    /** 最大递归深度（材料 → 子配方） */
    private static final int MAX_DEPTH = 2;

    /**
     * 查询物品配方，返回可读文本。
     *
     * @param level  当前世界（ClientLevel/ServerLevel 均可，需要 RecipeManager）
     * @param itemId 物品名（中文/英文/注册名均可，如 "床"、"bed"、"minecraft:bed"）
     * @return 配方描述文本；无配方时说明可能的获取方式
     */
    public static String query(Level level, String itemId) {
        String resolvedId = resolveItemId(itemId);
        if (resolvedId == null) {
            return "未知物品: " + itemId + "（请用英文注册名，如 minecraft:bed）";
        }
        Item targetItem = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse(resolvedId));
        if (targetItem == null) return "未知物品: " + itemId;

        String displayName = targetItem.getName(new ItemStack(targetItem)).getString();
        Recipe<?> recipe = findRecipe(level, targetItem);
        if (recipe == null) {
            return "[" + displayName + "] 没有合成配方——它是基础材料或通过采集/烧炼/交易获得。";
        }

        StringBuilder sb = new StringBuilder();
        buildRecipeText(level, recipe, 0, sb, targetItem);
        return sb.toString().trim();
    }

    // ================================================================
    //  配方解析
    // ================================================================

    private static Recipe<?> findRecipe(Level level, Item targetItem) {
        RecipeManager rm = level.getRecipeManager();
        for (Recipe<?> r : rm.getRecipes()) {
            if (r.getType() != RecipeType.CRAFTING) continue;
            if (r.getResultItem(level.registryAccess()).getItem() == targetItem) {
                return r;
            }
        }
        return null;
    }

    /** 递归构建配方文本：目标 = 材料1 + 材料2 ...，材料本身有配方则再展开 */
    private static void buildRecipeText(Level level, Recipe<?> recipe, int depth, StringBuilder sb, Item targetItem) {
        ItemStack result = recipe.getResultItem(level.registryAccess());
        String displayName = targetItem.getName(result).getString();
        String indent = "  ".repeat(depth);
        String countPrefix = result.getCount() > 1 ? result.getCount() + "x " : "";

        sb.append(indent).append(countPrefix).append(displayName).append(" = ");
        List<String> parts = new ArrayList<>();
        List<Item> subIngredients = new ArrayList<>();

        for (Ingredient ing : recipe.getIngredients()) {
            if (ing == Ingredient.EMPTY) continue;
            ItemStack[] variants = ing.getItems();
            if (variants.length == 0) continue;
            ItemStack v = variants[0];
            String name = v.getItem().getName(v).getString();
            parts.add(name + (v.getCount() > 1 ? " x" + v.getCount() : ""));
            subIngredients.add(v.getItem());
        }

        if (parts.isEmpty()) {
            sb.append("（无材料）");
        } else {
            sb.append(String.join(" + ", parts));
        }
        sb.append("\n");

        // 递归展开子配方（材料本身可再合成时）
        if (depth < MAX_DEPTH) {
            for (Item sub : subIngredients) {
                Recipe<?> subRecipe = findRecipe(level, sub);
                if (subRecipe != null) {
                    buildRecipeText(level, subRecipe, depth + 1, sb, sub);
                }
            }
        }
    }

    /** 解析物品名：注册名 / minecraft:前缀 / 英文路径 / 中文（经 TranslationDictionary） */
    private static String resolveItemId(String input) {
        if (input == null || input.isEmpty()) return null;
        String trimmed = input.trim();
        if (trimmed.contains(":")) {
            return ForgeRegistries.ITEMS.containsKey(ResourceLocation.tryParse(trimmed)) ? trimmed : null;
        }
        String prefixed = "minecraft:" + trimmed;
        if (ForgeRegistries.ITEMS.containsKey(ResourceLocation.tryParse(prefixed))) return prefixed;
        for (var entry : ForgeRegistries.ITEMS.getEntries()) {
            if (entry.getKey().location().getPath().equals(trimmed))
                return entry.getKey().location().toString();
        }
        // 中文名兜底
        String cnId = com.aibot.mod.TranslationDictionary.translateItem(trimmed);
        if (cnId != null) {
            if (ForgeRegistries.ITEMS.containsKey(ResourceLocation.tryParse(cnId))) return cnId;
            if (ForgeRegistries.ITEMS.containsKey(ResourceLocation.tryParse("minecraft:" + cnId)))
                return "minecraft:" + cnId;
        }
        return null;
    }
}
