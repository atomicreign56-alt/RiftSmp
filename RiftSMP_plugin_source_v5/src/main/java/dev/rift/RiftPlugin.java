package dev.rift;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.util.*;

public class RiftPlugin extends JavaPlugin implements Listener {
    private static final List<String> IDS = List.of("chrono", "hunter", "berserk", "mirage", "magnet", "leech");

    private static final class Menu implements InventoryHolder {
        Inventory inv;
        @Override public Inventory getInventory() { return inv; }
    }

    private static final int[] GRID = {3, 4, 5, 12, 13, 14, 21, 22, 23};
    private static final int SAVE = 16, REMOVE = 10;

    private static final class Editor implements InventoryHolder {
        Inventory inv;
        String weapon;
        @Override public Inventory getInventory() { return inv; }
    }

    private NamespacedKey key;
    private NamespacedKey legendKey;
    private final Map<UUID, Long> riposte = new HashMap<>(); // parry window end time
    private File dataFile;
    private YamlConfiguration data;
    private final Map<String, Long> cooldowns = new HashMap<>();
    private final Map<UUID, Deque<Location>> history = new HashMap<>(); // last 5 seconds, for Rewind

    @Override
    public void onEnable() {
        saveDefaultConfig();
        key = new NamespacedKey(this, "rift");
        legendKey = new NamespacedKey(this, "legend");
        dataFile = new File(getDataFolder(), "data.yml");
        data = YamlConfiguration.loadConfiguration(dataFile);
        Bukkit.getPluginManager().registerEvents(this, this);
        register("mirrorfang");
        register("headsman");
        Bukkit.getScheduler().runTaskTimer(this, () -> Bukkit.getOnlinePlayers().forEach(this::tick), 20L, 10L);
    }

    private void save() {
        try { data.save(dataFile); } catch (IOException e) { getLogger().warning("Could not save data: " + e.getMessage()); }
    }

    // ---- data helpers ----
    private String active(Player p) { return data.getString("players." + p.getUniqueId() + ".active"); }
    private int kills(Player p) { return data.getInt("players." + p.getUniqueId() + ".kills"); }
    private void set(Player p, String path, Object v) { data.set("players." + p.getUniqueId() + "." + path, v); save(); }
    private String cfg(String id, String path) { return getConfig().getString("rifts." + id + "." + path, ""); }
    private double num(String id, String path) { return getConfig().getDouble("rifts." + id + "." + path); }

    private Component text(String s, String color) {
        NamedTextColor c = NamedTextColor.NAMES.value(color);
        return Component.text(s, c == null ? NamedTextColor.WHITE : c).decoration(TextDecoration.ITALIC, false);
    }

    private void msg(CommandSender s, String m, String color) { s.sendMessage(text(m, color)); }

    // ---- items ----
    private ItemStack shard(String id) {
        ItemStack item = new ItemStack(Material.PAPER);
        ItemMeta m = item.getItemMeta();
        m.displayName(text("Bottled " + cfg(id, "name"), cfg(id, "color")));
        m.lore(List.of(
                text("Passive: " + cfg(id, "passive"), "green"),
                text("/ability1: " + cfg(id, "skill1.name") + " (" + (int) num(id, "skill1.damage") + " dmg)", "aqua"),
                text("/ability2: " + cfg(id, "skill2.name") + " (" + (int) num(id, "skill2.damage") + " dmg, needs a kill)", "light_purple"),
                text("Task: " + taskText(id), "gray"),
                text("Right-click to equip", "yellow")));
        m.setItemModel(new NamespacedKey("rift", id));
        m.setMaxStackSize(1);
        m.getPersistentDataContainer().set(key, PersistentDataType.STRING, id);
        item.setItemMeta(m);
        return item;
    }

    private String idOf(ItemStack i) {
        if (i == null || !i.hasItemMeta()) return null;
        String id = i.getItemMeta().getPersistentDataContainer().get(key, PersistentDataType.STRING);
        return id != null && IDS.contains(id) ? id : null;
    }

    private void give(Player p, ItemStack item) {
        p.getInventory().addItem(item).values().forEach(left -> p.getWorld().dropItem(p.getLocation(), left));
    }

    private String taskText(String id) {
        String type = cfg(id, "task.type"), target = cfg(id, "task.target").toLowerCase().replace('_', ' ');
        int n = (int) num(id, "task.amount");
        return switch (type) {
            case "KILL" -> "kill " + n + " " + target;
            case "MINE" -> "mine " + n + " " + target;
            case "FISH" -> "catch " + n + " fish";
            default -> "breed animals " + n + " times";
        };
    }

    // ---- commands ----
    @Override
    public boolean onCommand(CommandSender s, Command command, String label, String[] args) {
        String name = command.getName().toLowerCase();
        if (name.equals("complete")) {
            Player target = args.length == 2 ? Bukkit.getPlayerExact(args[0]) : null;
            String id = args.length == 2 ? args[1].toLowerCase() : "";
            if (target == null || !IDS.contains(id)) msg(s, "Usage: /complete <online player> <rift>", "red");
            else msg(s, award(target, id) ? "Task completed." : "Already completed, or no slots left.", "yellow");
            return true;
        }
        if (!(s instanceof Player p)) return true;
        if (name.equals("riftrecipe")) {
            String weapon = args.length == 1 ? args[0].toLowerCase() : "";
            if (weapon.equals("mirrorfang") || weapon.equals("headsman")) openEditor(p, weapon);
            else msg(p, "Usage: /riftrecipe <mirrorfang|headsman>", "red");
            return true;
        }
        switch (name) {
            case "rift" -> openMenu(p);
            case "ability1" -> cast(p, 1);
            case "ability2" -> cast(p, 2);
            case "withdraw" -> {
                String id = active(p);
                if (id == null) msg(p, "You have no Rift equipped.", "red");
                else { set(p, "active", null); clearPassive(p); give(p, shard(id)); }
            }
            case "cooldown" -> {
                cooldowns.keySet().removeIf(k -> k.startsWith(p.getUniqueId().toString()));
                msg(p, "Cooldowns reset.", "green");
            }
            case "tasks" -> {
                for (String id : IDS) {
                    boolean done = data.getBoolean("players." + p.getUniqueId() + ".done." + id);
                    int have = data.getInt("players." + p.getUniqueId() + ".progress." + id);
                    msg(p, cfg(id, "name") + ": " + taskText(id) + " - "
                            + (done ? "DONE" : have + "/" + (int) num(id, "task.amount")), cfg(id, "color"));
                }
            }
            default -> { }
        }
        return true;
    }

    private void openMenu(Player p) {
        Menu menu = new Menu();
        menu.inv = Bukkit.createInventory(menu, 9, Component.text("Rift Bottles"));
        for (int i = 0; i < IDS.size(); i++) menu.inv.setItem(i + 1, shard(IDS.get(i)));
        menu.inv.setItem(0, legend("mirrorfang"));
        menu.inv.setItem(8, legend("headsman"));
        p.openInventory(menu.inv);
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getInventory().getHolder() instanceof Menu)) return;
        e.setCancelled(true);
        if (e.getClickedInventory() != e.getInventory() || !(e.getWhoClicked() instanceof Player p)) return;
        String weapon = legendOf(e.getCurrentItem());
        if (weapon != null) {
            if (p.hasPermission("rift.admin")) give(p, legend(weapon));
            else msg(p, "Legendary weapons are given out by admins.", "yellow");
            return;
        }
        String id = idOf(e.getCurrentItem());
        if (id == null) return;
        if (p.hasPermission("rift.admin")) give(p, shard(id));
        else msg(p, "Earn it: " + taskText(id), "yellow");
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    @EventHandler
    public void onCraft(PrepareItemCraftEvent e) {
        for (ItemStack i : e.getInventory().getMatrix()) if (idOf(i) != null || legendOf(i) != null) e.getInventory().setResult(null);
    }

    @EventHandler
    public void onUse(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        String weapon = legendOf(e.getItem());
        if (weapon != null) {
            // With a shield in the off hand, right-click belongs to the shield (the ability is on F).
            if (e.getHand() == org.bukkit.inventory.EquipmentSlot.HAND && !hasShield(e.getPlayer()))
                useLegend(e.getPlayer(), weapon);
            return;
        }
        String id = idOf(e.getItem());
        if (id == null) return;
        e.setCancelled(true);
        Player p = e.getPlayer();
        if (active(p) != null) { msg(p, "Use /withdraw first.", "red"); return; }
        e.getItem().setAmount(e.getItem().getAmount() - 1);
        set(p, "kills", 0);
        set(p, "active", id);
        msg(p, cfg(id, "name") + " Rift equipped.", cfg(id, "color"));
    }

    // ---- legendary weapons ----
    private ItemStack legend(String id) {
        boolean sword = id.equals("mirrorfang");
        ItemStack item = new ItemStack(sword ? Material.NETHERITE_SWORD : Material.NETHERITE_AXE);
        ItemMeta m = item.getItemMeta();
        m.displayName(text(sword ? "Mirrorfang" : "The Headsman", sword ? "aqua" : "red"));
        m.lore(sword
                ? List.of(text("Riposte [Right-click, or F with a shield]", "aqua"),
                        text("Block the next melee hit and strike back", "gray"),
                        text((int) legendNum(id, "damage") + " damage, " + (int) legendNum(id, "cooldown") + "s cooldown", "gray"))
                : List.of(text("Final Verdict [Right-click, or F with a shield]", "red"),
                        text("Leap at your target and disable their shield", "gray"),
                        text((int) legendNum(id, "damage") + " damage, " + (int) legendNum(id, "low-health-damage") + " on weak targets", "gray"),
                        text((int) legendNum(id, "cooldown") + "s cooldown", "gray")));
        m.setItemModel(new NamespacedKey("rift", id));
        m.getPersistentDataContainer().set(legendKey, PersistentDataType.STRING, id);
        item.setItemMeta(m);
        return item;
    }

    private String legendOf(ItemStack i) {
        if (i == null || !i.hasItemMeta()) return null;
        return i.getItemMeta().getPersistentDataContainer().get(legendKey, PersistentDataType.STRING);
    }

    private double legendNum(String id, String path) { return getConfig().getDouble("legendaries." + id + "." + path); }

    private void useLegend(Player p, String id) {
        if (p.getGameMode() == GameMode.SPECTATOR) return;
        String slot = p.getUniqueId() + ":legend_" + id;
        long wait = cooldowns.getOrDefault(slot, 0L) - System.currentTimeMillis();
        if (wait > 0) { msg(p, "Cooldown: " + (wait / 1000 + 1) + "s", "red"); return; }
        if (id.equals("mirrorfang")) {
            riposte.put(p.getUniqueId(), System.currentTimeMillis() + (long) (legendNum(id, "window") * 1000));
            fx(p.getLocation(), Particle.END_ROD, 1);
            msg(p, "Riposte ready!", "aqua");
        } else {
            if (!(p.getTargetEntity(15) instanceof LivingEntity target) || !near(p, target.getLocation(), 1).contains(target)) {
                msg(p, "Look at a target within 15 blocks.", "red");
                return;
            }
            Vector leap = target.getLocation().toVector().subtract(p.getLocation().toVector());
            p.setVelocity(leap.multiply(0.18).setY(0.6));
            Bukkit.getScheduler().runTaskLater(this, () -> verdict(p, target), 12L);
        }
        cooldowns.put(slot, System.currentTimeMillis() + (long) (legendNum(id, "cooldown") * 1000));
    }

    private boolean hasShield(Player p) {
        return p.getInventory().getItemInOffHand().getType() == Material.SHIELD;
    }

    @EventHandler(ignoreCancelled = true)
    public void onSwap(org.bukkit.event.player.PlayerSwapHandItemsEvent e) {
        Player p = e.getPlayer();
        String weapon = legendOf(p.getInventory().getItemInMainHand());
        if (weapon == null || !hasShield(p)) return;
        e.setCancelled(true); // keep the weapon and shield where they are
        useLegend(p, weapon);
    }

    private void verdict(Player p, LivingEntity target) {
        if (!p.isOnline() || p.isDead() || target.isDead() || !target.getWorld().equals(p.getWorld())
                || target.getLocation().distanceSquared(p.getLocation()) > 36) return; // they got away
        if (target instanceof Player victim) {
            victim.setCooldown(Material.SHIELD, 100);
            victim.clearActiveItem();
        }
        var max = target.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
        boolean weak = max != null && target.getHealth() < max.getValue() * 0.3;
        fx(target.getLocation(), Particle.SWEEP_ATTACK, 2);
        target.damage(legendNum("headsman", weak ? "low-health-damage" : "damage"), p);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onParry(EntityDamageByEntityEvent e) {
        if (!(e.getEntity() instanceof Player p) || !(e.getDamager() instanceof LivingEntity attacker)
                || e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK) return;
        if (p.isBlocking()) return; // a raised shield handles the hit; keep the riposte ready
        Long until = riposte.get(p.getUniqueId());
        if (until == null || until < System.currentTimeMillis()
                || !"mirrorfang".equals(legendOf(p.getInventory().getItemInMainHand()))) return;
        riposte.remove(p.getUniqueId()); // one hit only
        e.setCancelled(true);
        p.getWorld().playSound(p.getLocation(), Sound.ITEM_SHIELD_BLOCK, 1f, 1.4f);
        attacker.damage(legendNum("mirrorfang", "damage"), p);
    }

    // ---- recipes made in game ----
    private void register(String weapon) {
        NamespacedKey k = new NamespacedKey(this, "recipe_" + weapon);
        Bukkit.removeRecipe(k);
        List<String> grid = data.getStringList("recipes." + weapon);
        if (grid.size() != 9 || grid.stream().allMatch(String::isEmpty)) return;
        // Letters with no ingredient have to be blanks in the shape.
        String[] rows = new String[3];
        for (int r = 0; r < 3; r++) {
            StringBuilder row = new StringBuilder();
            for (int c = 0; c < 3; c++) row.append(grid.get(r * 3 + c).isEmpty() ? ' ' : (char) ('a' + r * 3 + c));
            rows[r] = row.toString();
        }
        org.bukkit.inventory.ShapedRecipe shaped = new org.bukkit.inventory.ShapedRecipe(k, legend(weapon));
        shaped.shape(rows);
        for (int i = 0; i < 9; i++) {
            Material m = Material.matchMaterial(grid.get(i));
            if (m != null) shaped.setIngredient((char) ('a' + i), m);
        }
        Bukkit.addRecipe(shaped);
        Bukkit.getOnlinePlayers().forEach(p -> p.discoverRecipe(k));
    }

    private ItemStack button(Material type, String label, String color) {
        ItemStack item = new ItemStack(type);
        ItemMeta m = item.getItemMeta();
        m.displayName(text(label, color));
        item.setItemMeta(m);
        return item;
    }

    private void openEditor(Player p, String weapon) {
        Editor ed = new Editor();
        ed.weapon = weapon;
        ed.inv = Bukkit.createInventory(ed, 27, Component.text("Recipe: " + weapon));
        for (int i = 0; i < 27; i++) ed.inv.setItem(i, button(Material.GRAY_STAINED_GLASS_PANE, " ", "gray"));
        for (int slot : GRID) ed.inv.setItem(slot, null);
        ed.inv.setItem(SAVE, button(Material.LIME_CONCRETE, "Save recipe", "green"));
        ed.inv.setItem(REMOVE, button(Material.BARRIER, "Remove recipe", "red"));
        p.openInventory(ed.inv);
    }

    private static boolean inGrid(int slot) {
        for (int g : GRID) if (g == slot) return true;
        return false;
    }

    @EventHandler
    public void onEditorClick(InventoryClickEvent e) {
        if (!(e.getInventory().getHolder() instanceof Editor ed) || !(e.getWhoClicked() instanceof Player p)) return;
        // Block shift-clicks and double-clicks, which could move the buttons.
        if (e.isShiftClick() || e.getClick() == org.bukkit.event.inventory.ClickType.DOUBLE_CLICK) { e.setCancelled(true); return; }
        int slot = e.getRawSlot();
        if (slot < 0 || slot >= 27 || inGrid(slot)) return;
        e.setCancelled(true);
        if (!p.hasPermission("rift.admin")) return;
        if (slot == SAVE) {
            List<String> grid = new ArrayList<>();
            for (int g : GRID) {
                ItemStack i = ed.inv.getItem(g);
                if (idOf(i) != null || legendOf(i) != null) { msg(p, "Rift items can't be ingredients.", "red"); return; }
                grid.add(i == null ? "" : i.getType().name());
            }
            if (grid.stream().allMatch(String::isEmpty)) { msg(p, "Put some items in the grid first.", "red"); return; }
            data.set("recipes." + ed.weapon, grid);
            save();
            register(ed.weapon);
            msg(p, "Recipe saved for " + ed.weapon + ".", "green");
        } else if (slot == REMOVE) {
            data.set("recipes." + ed.weapon, null);
            save();
            register(ed.weapon);
            msg(p, "Recipe removed.", "yellow");
        } else return;
        Bukkit.getScheduler().runTask(this, () -> p.closeInventory());
    }

    @EventHandler
    public void onEditorDrag(InventoryDragEvent e) {
        if (!(e.getInventory().getHolder() instanceof Editor)) return;
        if (e.getRawSlots().stream().anyMatch(slot -> slot < 27 && !inGrid(slot))) e.setCancelled(true);
    }

    @EventHandler
    public void onEditorClose(org.bukkit.event.inventory.InventoryCloseEvent e) {
        if (!(e.getInventory().getHolder() instanceof Editor ed) || !(e.getPlayer() instanceof Player p)) return;
        for (int g : GRID) {
            ItemStack i = ed.inv.getItem(g);
            if (i != null) give(p, i); // the items are only a template, so hand them back
            ed.inv.setItem(g, null);
        }
    }

    @EventHandler
    public void onJoin(org.bukkit.event.player.PlayerJoinEvent e) {
        for (String w : List.of("mirrorfang", "headsman")) e.getPlayer().discoverRecipe(new NamespacedKey(this, "recipe_" + w));
    }

    // ---- tasks ----
    private boolean award(Player p, String id) {
        String done = "players." + p.getUniqueId() + ".done." + id;
        int used = data.getInt("claimed." + id);
        if (data.getBoolean(done) || used >= (int) num(id, "slots")) return false;
        data.set(done, true);
        data.set("claimed." + id, used + 1);
        save();
        give(p, shard(id));
        Bukkit.broadcast(text(p.getName() + " earned the " + cfg(id, "name") + " Rift!", cfg(id, "color")));
        return true;
    }

    private void progress(Player p, String type, String target) {
        for (String id : IDS) {
            if (!cfg(id, "task.type").equals(type)) continue;
            String want = cfg(id, "task.target");
            if (!want.equals("ANY") && !want.equals(target)) continue;
            if (data.getBoolean("players." + p.getUniqueId() + ".done." + id)) continue;
            int have = data.getInt("players." + p.getUniqueId() + ".progress." + id) + 1;
            set(p, "progress." + id, have);
            if (have >= num(id, "task.amount")) award(p, id);
        }
    }

    @EventHandler
    public void onKill(EntityDeathEvent e) {
        Player killer = e.getEntity().getKiller();
        if (killer == null || killer.equals(e.getEntity())) return;
        progress(killer, "KILL", e.getEntityType().name());
        boolean counts = e.getEntity() instanceof Player || !getConfig().getBoolean("skill2-needs-player-kill");
        if (counts && active(killer) != null) set(killer, "kills", kills(killer) + 1);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMine(BlockBreakEvent e) { progress(e.getPlayer(), "MINE", e.getBlock().getType().name()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFish(PlayerFishEvent e) {
        if (e.getState() == PlayerFishEvent.State.CAUGHT_FISH) progress(e.getPlayer(), "FISH", "ANY");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreed(EntityBreedEvent e) {
        if (e.getBreeder() instanceof Player p) progress(p, "BREED", "ANY");
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        history.remove(e.getEntity().getUniqueId()); // no rewinding back to where you died
        Player p = e.getEntity();
        String id = active(p);
        if (id == null) return;
        set(p, "kills", 0);
        if (!getConfig().getBoolean("drop-shard-on-death")) return;
        set(p, "active", null);
        if (e.getKeepInventory()) p.getWorld().dropItemNaturally(p.getLocation(), shard(id));
        else e.getDrops().add(shard(id));
    }

    // ---- passives and HUD ----
    private void effect(LivingEntity t, PotionEffectType type, int ticks, int level) {
        t.addPotionEffect(new PotionEffect(type, ticks, level));
    }

    private void clearPassive(Player p) { history.remove(p.getUniqueId()); }

    private int left(Player p, int skill) {
        long end = cooldowns.getOrDefault(p.getUniqueId() + ":" + active(p) + skill, 0L);
        return (int) Math.max(0, Math.ceil((end - System.currentTimeMillis()) / 1000.0));
    }

    private void hud(Player p, int icon, String words) {
        p.sendActionBar(Component.text(String.valueOf((char) icon), NamedTextColor.WHITE).font(Key.key("rift", "hud"))
                .append(Component.text(words, NamedTextColor.WHITE).font(Key.key("minecraft", "default"))));
    }

    private void tick(Player p) {
        if (p.isDead() || p.getGameMode() == GameMode.SPECTATOR) return;
        String id = active(p);
        if (id == null) { hud(p, 0xE000, ""); return; } // empty slot
        double health = p.getHealth();
        switch (id) {
            case "chrono" -> {
                effect(p, PotionEffectType.HASTE, 40, 0);
                Deque<Location> past = history.computeIfAbsent(p.getUniqueId(), u -> new ArrayDeque<>());
                past.addLast(p.getLocation());
                while (past.size() > 10) past.removeFirst();
            }
            case "hunter" -> effect(p, PotionEffectType.SPEED, 40, 0);
            case "berserk" -> { if (health < 10) effect(p, PotionEffectType.STRENGTH, 40, 0); }
            case "mirage" -> { if (p.isSneaking()) effect(p, PotionEffectType.INVISIBILITY, 20, 0); }
            case "magnet" -> {
                for (Entity e : p.getNearbyEntities(6, 4, 6))
                    if (e instanceof Item item && item.getPickupDelay() <= 0) item.teleport(p.getLocation());
            }
            case "leech" -> { if (health < 8 && !p.hasPotionEffect(PotionEffectType.REGENERATION))
                    effect(p, PotionEffectType.REGENERATION, 100, 0); }
            default -> { }
        }
        String one = left(p, 1) == 0 ? "READY" : left(p, 1) + "s";
        String two = kills(p) == 0 ? "NEEDS KILL" : left(p, 2) == 0 ? "READY" : left(p, 2) + "s";
        hud(p, 0xE001 + IDS.indexOf(id), "  1: " + one + "   2: " + two);
    }

    // ---- abilities ----
    private List<LivingEntity> near(Player p, Location at, double r) {
        List<LivingEntity> out = new ArrayList<>();
        for (Entity e : at.getWorld().getNearbyEntities(at, r, r, r))
            if (e instanceof LivingEntity l && !e.equals(p) && !(e instanceof ArmorStand)
                    && !(e instanceof Player o && o.getGameMode() == GameMode.SPECTATOR)
                    && !(e instanceof Tameable t && p.equals(t.getOwner()))) out.add(l);
        return out;
    }

    private void heal(Player p, double amount) {
        var max = p.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
        if (max != null && !p.isDead()) p.setHealth(Math.min(max.getValue(), p.getHealth() + amount));
    }

    private void push(Entity e, Vector from, double strength, double up) {
        Vector v = e.getLocation().toVector().subtract(from).setY(0);
        if (v.lengthSquared() > 0.001) v.normalize().multiply(strength);
        e.setVelocity(v.setY(up));
    }

    private void fx(Location at, Particle particle, double r) {
        at.getWorld().spawnParticle(particle, at.clone().add(0, 1, 0), 80, r / 2, 0.6, r / 2, 0.05);
        at.getWorld().playSound(at, Sound.ENTITY_EVOKER_CAST_SPELL, 1f, 1f);
    }

    private void cast(Player p, int skill) {
        String id = active(p);
        if (id == null) { msg(p, "Equip a Rift bottle first.", "red"); return; }
        if (p.isDead() || p.getGameMode() == GameMode.SPECTATOR) return;
        if (skill == 2 && kills(p) == 0) { msg(p, "Ability 2 needs a kill first.", "red"); return; }
        if (left(p, skill) > 0) { msg(p, "Cooldown: " + left(p, skill) + "s", "red"); return; }

        String path = "skill" + skill + ".";
        double dmg = num(id, path + "damage"), r = num(id, path + "radius");
        Location here = p.getLocation();
        Entity looked = p.getTargetEntity(20);
        LivingEntity aim = looked instanceof LivingEntity l && near(p, l.getLocation(), 1).contains(l) ? l : null;
        if (aim == null && ((id.equals("hunter") && skill > 0) || ((id.equals("mirage") || id.equals("leech")) && skill == 1))) {
            msg(p, "Look at a target within 20 blocks.", "red");
            return;
        }

        switch (id + skill) {
            case "chrono1" -> { p.setVelocity(here.getDirection().multiply(1.5)); fx(here, Particle.END_ROD, r);
                for (LivingEntity t : near(p, here, r)) { t.damage(dmg, p); effect(t, PotionEffectType.SLOWNESS, 80, 2); } }
            case "chrono2" -> {
                Deque<Location> past = history.get(p.getUniqueId());
                Location back = past == null ? null : past.peekFirst();
                if (back == null || !back.getWorld().equals(p.getWorld())) { msg(p, "Nothing to rewind to yet.", "red"); return; }
                fx(here, Particle.PORTAL, r);
                for (LivingEntity t : near(p, here, r)) t.damage(dmg, p);
                p.teleport(back);
                effect(p, PotionEffectType.REGENERATION, 100, 1);
            }
            case "hunter1" -> { fx(aim.getLocation(), Particle.CRIT, 1);
                effect(aim, PotionEffectType.GLOWING, 200, 0); aim.damage(dmg, p); }
            case "hunter2" -> { fx(aim.getLocation(), Particle.CRIT, 1);
                var max = aim.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
                boolean weak = max != null && aim.getHealth() < max.getValue() * 0.35;
                aim.damage(weak ? dmg * 1.5 : dmg, p); }
            case "berserk1" -> { fx(here, Particle.ANGRY_VILLAGER, r);
                for (LivingEntity t : near(p, here, r)) { t.damage(dmg, p); effect(t, PotionEffectType.WEAKNESS, 100, 0); } }
            case "berserk2" -> { fx(here, Particle.SWEEP_ATTACK, r);
                effect(p, PotionEffectType.STRENGTH, 160, 1);
                effect(p, PotionEffectType.SPEED, 160, 1);
                for (LivingEntity t : near(p, here, r)) { t.damage(dmg, p); push(t, here.toVector(), 0.8, 0.4); } }
            case "mirage1" -> { Location there = aim.getLocation();
                fx(here, Particle.POOF, 1); fx(there, Particle.POOF, 1);
                p.teleport(there); aim.teleport(here); aim.damage(dmg, p); }
            case "mirage2" -> { fx(here, Particle.LARGE_SMOKE, r);
                effect(p, PotionEffectType.INVISIBILITY, 120, 0);
                for (LivingEntity t : near(p, here, r)) { effect(t, PotionEffectType.BLINDNESS, 80, 0); t.damage(dmg, p); } }
            case "magnet1" -> { fx(here, Particle.ELECTRIC_SPARK, r);
                for (LivingEntity t : near(p, here, r)) { t.damage(dmg, p); push(t, here.toVector(), 1.6, 0.6); } }
            case "magnet2" -> { fx(here, Particle.ELECTRIC_SPARK, r);
                for (LivingEntity t : near(p, here, r)) {
                    t.damage(dmg, p);
                    Vector pull = here.toVector().subtract(t.getLocation().toVector());
                    if (pull.lengthSquared() > 0.01) t.setVelocity(pull.normalize().multiply(1.2).setY(0.3));
                } }
            case "leech1" -> { fx(aim.getLocation(), Particle.DAMAGE_INDICATOR, 1);
                aim.damage(dmg, p); heal(p, dmg / 2); }
            case "leech2" -> { fx(here, Particle.DAMAGE_INDICATOR, r);
                for (LivingEntity t : near(p, here, r)) { t.damage(dmg, p); heal(p, 2); } }
            default -> { }
        }
        cooldowns.put(p.getUniqueId() + ":" + id + skill, System.currentTimeMillis() + (long) (num(id, path + "cooldown") * 1000));
        if (skill == 2 && getConfig().getBoolean("skill2-uses-up-kill")) set(p, "kills", kills(p) - 1);
        msg(p, cfg(id, path + "name") + "!", cfg(id, "color"));
    }
}
