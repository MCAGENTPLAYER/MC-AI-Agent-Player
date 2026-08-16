package com.aibot.mod.inventory;

import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.HashMap;
import java.util.Map;

public class InfiniteInventory implements Container {

    private final Map<Item, Long> items = new HashMap<>();
    private static final long MAX_STACK = Long.MAX_VALUE;

    @Override
    public int getContainerSize() {
        return items.size();
    }

    @Override
    public boolean isEmpty() {
        return items.isEmpty();
    }

    @Override
    public ItemStack getItem(int slot) {
        int i = 0;
        for (Map.Entry<Item, Long> entry : items.entrySet()) {
            if (i == slot) {
                return new ItemStack(entry.getKey(), (int) Math.min(entry.getValue(), Integer.MAX_VALUE));
            }
            i++;
        }
        return ItemStack.EMPTY;
    }

    @Override
    public ItemStack removeItem(int slot, int count) {
        int i = 0;
        for (Map.Entry<Item, Long> entry : items.entrySet()) {
            if (i == slot) {
                long current = entry.getValue();
                long remove = Math.min(count, current);
                entry.setValue(current - remove);
                if (entry.getValue() <= 0) {
                    items.remove(entry.getKey());
                }
                return new ItemStack(entry.getKey(), (int) remove);
            }
            i++;
        }
        return ItemStack.EMPTY;
    }

    @Override
    public ItemStack removeItemNoUpdate(int slot) {
        return removeItem(slot, Integer.MAX_VALUE);
    }

    @Override
    public void setItem(int slot, ItemStack stack) {
        if (!stack.isEmpty()) {
            items.merge(stack.getItem(), (long) stack.getCount(), Long::sum);
        }
    }

    @Override
    public void setChanged() {}

    @Override
    public boolean stillValid(net.minecraft.world.entity.player.Player player) {
        return true;
    }

    @Override
    public void clearContent() {
        items.clear();
    }

    public void addItem(Item item, long count) {
        items.merge(item, count, Long::sum);
    }

    public void addItemStack(ItemStack stack) {
        if (!stack.isEmpty()) {
            addItem(stack.getItem(), stack.getCount());
        }
    }

    public long getItemCount(Item item) {
        return items.getOrDefault(item, 0L);
    }

    public boolean hasItem(Item item) {
        return items.containsKey(item) && items.get(item) > 0;
    }

    public long removeItem(Item item, long count) {
        long current = items.getOrDefault(item, 0L);
        long remove = Math.min(count, current);
        if (current > 0) {
            items.put(item, current - remove);
            if (items.get(item) <= 0) {
                items.remove(item);
            }
        }
        return remove;
    }

    public int getItemStack(Item item, int maxCount) {
        long current = items.getOrDefault(item, 0L);
        int take = Math.min(maxCount, (int) Math.min(current, Integer.MAX_VALUE));
        if (take > 0) {
            items.put(item, current - take);
            if (items.get(item) <= 0) {
                items.remove(item);
            }
        }
        return take;
    }

    public Map<Item, Long> getAllItems() {
        return new HashMap<>(items);
    }

    public int getUniqueItemCount() {
        return items.size();
    }

    public long getTotalItemCount() {
        return items.values().stream().mapToLong(Long::longValue).sum();
    }
}