package dk.streak;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * DailyStreak – daglige login-streaks med belønninger.
 *
 * Regler:
 *  - Spilleren skal have spillet mindst X minutter (config: required-minutes) hver dag.
 *  - Når tiden er nået, kan dagens belønning hentes i menuen.
 *  - Misser spilleren en dag (henter ikke belønningen), nulstilles streaken til Dag 1.
 *  - Menuen viser 7 dage ad gangen (Dag 1-7, Dag 8-14 ...). Dagsnumrene stiger hele tiden.
 *  - Belønningerne for Dag 1-28 står i config.yml (uge 1 = 1x, uge 2 = 1,5x, uge 3 = 2x, uge 4 = 2,5x).
 *  - Efter sidste dag i cyklussen (cycle-days) starter belønningerne forfra.
 */
public final class DailyStreakPlugin extends JavaPlugin implements Listener, TabExecutor {

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final String PREFIX = "<gold><bold>Streak</bold> <dark_gray>» <gray>";

    private static final int MENU_SIZE = 27;
    private static final int SLOT_INFO = 4;
    private static final int SLOT_PROGRESS = 22;
    private static final int FIRST_DAY_SLOT = 10; // Dag 1 = slot 10 ... Dag 7 = slot 16

    /** Rækkefølgen af kant-felter der "løber rundt" i animationen (uden slot 4 og 22). */
    private static final int[] CHASE = {0, 1, 2, 3, 5, 6, 7, 8, 17, 26, 25, 24, 23, 21, 20, 19, 18, 9};
    private static final Material[] CHASE_COLORS = {
            Material.RED_STAINED_GLASS_PANE, Material.ORANGE_STAINED_GLASS_PANE,
            Material.YELLOW_STAINED_GLASS_PANE, Material.LIME_STAINED_GLASS_PANE,
            Material.LIGHT_BLUE_STAINED_GLASS_PANE, Material.PURPLE_STAINED_GLASS_PANE,
            Material.MAGENTA_STAINED_GLASS_PANE
    };

    private final Map<UUID, PlayerData> cache = new HashMap<>();
    private final Map<UUID, Long> lastTick = new HashMap<>();
    private final Map<UUID, AnimHolder> animations = new HashMap<>();
    private final Map<Integer, Reward> rewards = new HashMap<>();

    private File dataFile;
    private YamlConfiguration data;

    private ZoneId zone = ZoneId.systemDefault();
    private long requiredMs = 10 * 60_000L;
    private boolean openOnJoin = true;
    private long openDelayTicks = 40L;
    private int cycleDays = 28;

    // ============================================================
    //  Opsætning
    // ============================================================

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();

        getDataFolder().mkdirs();
        dataFile = new File(getDataFolder(), "data.yml");
        data = YamlConfiguration.loadConfiguration(dataFile);

        getServer().getPluginManager().registerEvents(this, this);
        var cmd = getCommand("streak");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }

        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) {
            cache.put(p.getUniqueId(), load(p.getUniqueId()));
            lastTick.put(p.getUniqueId(), now);
        }

        Bukkit.getScheduler().runTaskTimer(this, this::tick, 20L, 20L);
        Bukkit.getScheduler().runTaskTimer(this, this::saveAll, 6000L, 6000L);
        getLogger().info("DailyStreak aktiveret.");
    }

    @Override
    public void onDisable() {
        for (AnimHolder a : new ArrayList<>(animations.values())) {
            if (a.task != null) a.task.cancel();
            grant(a);
        }
        animations.clear();
        saveAll();
    }

    private void loadSettings() {
        reloadConfig();
        FileConfiguration c = getConfig();

        try {
            zone = ZoneId.of(c.getString("timezone", "Europe/Copenhagen"));
        } catch (Exception ex) {
            zone = ZoneId.systemDefault();
            getLogger().warning("Ugyldig tidszone i config.yml – bruger serverens tidszone.");
        }
        requiredMs = Math.max(0, c.getInt("required-minutes", 10)) * 60_000L;
        openOnJoin = c.getBoolean("open-on-join", true);
        openDelayTicks = Math.max(0, c.getInt("open-delay-seconds", 2)) * 20L;

        cycleDays = Math.max(7, c.getInt("cycle-days", 28));

        rewards.clear();
        for (int day = 1; day <= cycleDays; day++) {
            String base = "rewards." + day + ".";
            if (day > 7 && !c.contains("rewards." + day)) {
                // Mangler dagen i config, bruges samme belønning som samme dag i første uge
                rewards.put(day, rewards.get(((day - 1) % 7) + 1));
                continue;
            }
            String name = c.getString(base + "name", "<yellow>Belønning dag " + day);
            Material icon = Material.matchMaterial(c.getString(base + "icon", "CHEST"));
            if (icon == null || icon.isAir() || !icon.isItem()) icon = Material.CHEST;
            List<String> lines = c.getStringList(base + "lines");
            if (lines.isEmpty()) lines = List.of(name);
            rewards.put(day, new Reward(name, icon, lines, c.getStringList(base + "commands")));
        }
    }

    // ============================================================
    //  Kommandoer
    // ============================================================

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (args.length >= 1) {
            String sub = args[0].toLowerCase(Locale.ROOT);
            if (sub.equals("reload") || sub.equals("reset")) {
                if (!sender.hasPermission("dailystreak.admin")) {
                    msg(sender, "<red>Du har ikke adgang til den kommando.");
                    return true;
                }
                if (sub.equals("reload")) {
                    loadSettings();
                    msg(sender, "<green>Config genindlæst.");
                    return true;
                }
                if (args.length < 2) {
                    msg(sender, "<gray>Brug: <yellow>/streak reset <spiller>");
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                PlayerData d = target == null ? null : cache.get(target.getUniqueId());
                if (d == null) {
                    msg(sender, "<red>Spilleren er ikke online.");
                    return true;
                }
                d.streak = 0;
                d.lastClaim = null;
                d.playDate = today();
                d.playMs = 0;
                saveAll();
                msg(sender, "<green>Streaken for <yellow><name> <green>er nulstillet.", n(target));
                return true;
            }
        }

        if (!(sender instanceof Player p)) {
            sender.sendMessage("Kun spillere kan bruge /streak.");
            return true;
        }
        openMenu(p);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (!sender.hasPermission("dailystreak.admin")) return out;
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        if (args.length == 1) {
            out.add("reset");
            out.add("reload");
        } else if (args.length == 2 && args[0].equalsIgnoreCase("reset")) {
            for (Player o : Bukkit.getOnlinePlayers()) out.add(o.getName());
        }
        out.removeIf(x -> !x.toLowerCase(Locale.ROOT).startsWith(prefix));
        return out;
    }

    // ============================================================
    //  Events
    // ============================================================

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        PlayerData d = load(p.getUniqueId());
        cache.put(p.getUniqueId(), d);
        lastTick.put(p.getUniqueId(), System.currentTimeMillis());

        LocalDate today = today();
        rollPlaytime(d, today);
        int before = d.streak;
        normalize(d, today);
        final int lost = (before > 0 && d.streak == 0) ? before : 0;

        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!p.isOnline()) return;
            if (lost > 0) {
                msg(p, "<red>Du missede en dag og mistede din streak på <yellow>" + lost + " " + dage(lost)
                        + "<red>. <gray>Du starter forfra på <white>Dag 1<gray>.");
                play(p, Sound.ENTITY_VILLAGER_NO, 1f, 0.9f);
            }
            if (openOnJoin) openMenu(p);
        }, openDelayTicks);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        UUID id = p.getUniqueId();

        AnimHolder a = animations.remove(id);
        if (a != null) {
            if (a.task != null) a.task.cancel();
            grant(a);
        }

        PlayerData d = cache.get(id);
        if (d != null) {
            Long last = lastTick.remove(id);
            if (last != null) {
                rollPlaytime(d, today());
                d.playMs += Math.max(0, Math.min(System.currentTimeMillis() - last, 60_000L));
            }
            store(id, p.getName(), d);
            writeFile();
            cache.remove(id);
        }
        lastTick.remove(id);
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        InventoryHolder holder = e.getView().getTopInventory().getHolder();
        if (holder instanceof MenuHolder) {
            e.setCancelled(true);
            if (!(e.getWhoClicked() instanceof Player p)) return;
            if (e.getClickedInventory() != e.getView().getTopInventory()) return;
            int slot = e.getRawSlot();
            if (slot >= FIRST_DAY_SLOT && slot < FIRST_DAY_SLOT + 7) {
                handleDayClick(p, slot - FIRST_DAY_SLOT + 1);
            }
        } else if (holder instanceof AnimHolder h) {
            e.setCancelled(true);
            if (h.done && e.getRawSlot() == SLOT_PROGRESS && e.getWhoClicked() instanceof Player p) {
                play(p, Sound.UI_BUTTON_CLICK, 1f, 1.2f);
                Bukkit.getScheduler().runTask(this, p::closeInventory);
            }
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        InventoryHolder holder = e.getView().getTopInventory().getHolder();
        if (holder instanceof MenuHolder || holder instanceof AnimHolder) e.setCancelled(true);
    }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        if (e.getInventory().getHolder() instanceof AnimHolder h) {
            if (h.task != null) h.task.cancel();
            animations.remove(h.player.getUniqueId(), h);
            if (!h.granted) grant(h);
            if (h.done && h.player.isOnline()) burst(h.player);
        }
    }

    // ============================================================
    //  Tid, streak og spilletid
    // ============================================================

    private LocalDate today() {
        return LocalDate.now(zone);
    }

    /** Nulstiller dagens spilletid, hvis det er en ny dag. */
    private void rollPlaytime(PlayerData d, LocalDate today) {
        if (!today.equals(d.playDate)) {
            d.playDate = today;
            d.playMs = 0;
        }
    }

    /** Hvis spilleren har misset en dag, er streaken tabt. */
    private void normalize(PlayerData d, LocalDate today) {
        if (d.lastClaim != null && ChronoUnit.DAYS.between(d.lastClaim, today) > 1) {
            d.streak = 0;
        }
    }

    /** Første dagsnummer i den uge (7 dage), som menuen skal vise. Fx 1, 8, 15, 22, 29... */
    private int weekStart(int streak, boolean claimedToday) {
        int focus = claimedToday ? Math.max(streak, 1) : streak + 1;
        return ((focus - 1) / 7) * 7 + 1;
    }

    /** Belønningen for et (absolut) dagsnummer. Efter sidste dag i cyklussen starter belønningerne forfra. */
    private Reward rewardFor(int absoluteDay) {
        return rewards.get(((absoluteDay - 1) % cycleDays) + 1);
    }

    /** Kører hvert sekund: tæller spilletid, giver besked når belønning er klar, opdaterer åbne menuer. */
    private void tick() {
        long now = System.currentTimeMillis();
        LocalDate today = today();

        for (Player p : Bukkit.getOnlinePlayers()) {
            UUID id = p.getUniqueId();
            PlayerData d = cache.get(id);
            if (d == null) continue;

            Long last = lastTick.put(id, now);
            long delta = last == null ? 0 : Math.max(0, Math.min(now - last, 60_000L));

            rollPlaytime(d, today);
            normalize(d, today);

            boolean wasReady = d.playMs >= requiredMs;
            d.playMs += delta;
            if (!wasReady && d.playMs >= requiredMs && !today.equals(d.lastClaim)) {
                notifyReady(p);
            }

            if (p.getOpenInventory().getTopInventory().getHolder() instanceof MenuHolder mh) {
                renderMenu(p, mh.inv);
            }
        }
    }

    private void notifyReady(Player p) {
        p.sendMessage(Component.empty());
        p.sendMessage(MM.deserialize("<gold><bold>★ <yellow>Din daglige belønning er klar!"));
        p.sendMessage(MM.deserialize("   <click:run_command:'/streak'><hover:show_text:'<gray>Åbn belønnings-menuen'>"
                + "<green><bold>[ Klik her for at hente den ]</bold></hover></click>"));
        p.sendMessage(Component.empty());
        p.showTitle(Title.title(
                MM.deserialize("<gold><bold>Belønning klar!"),
                MM.deserialize("<gray>Skriv <yellow>/streak <gray>for at hente den"),
                Title.Times.times(Duration.ofMillis(200), Duration.ofMillis(2000), Duration.ofMillis(500))));
        play(p, Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.3f);
        play(p, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 1f, 1.5f);
    }

    // ============================================================
    //  Menu
    // ============================================================

    private void openMenu(Player p) {
        PlayerData d = cache.computeIfAbsent(p.getUniqueId(), this::load);
        lastTick.putIfAbsent(p.getUniqueId(), System.currentTimeMillis());
        if (d == null) return;

        MenuHolder holder = new MenuHolder();
        Inventory inv = Bukkit.createInventory(holder, MENU_SIZE, MM.deserialize("<dark_gray>Daglig belønning"));
        holder.inv = inv;
        renderMenu(p, inv);
        p.openInventory(inv);
        play(p, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 1f, 1.2f);
        play(p, Sound.UI_BUTTON_CLICK, 0.6f, 1.4f);
    }

    private void renderMenu(Player p, Inventory inv) {
        PlayerData d = cache.get(p.getUniqueId());
        if (d == null) return;

        LocalDate today = today();
        rollPlaytime(d, today);
        normalize(d, today);

        boolean claimedToday = today.equals(d.lastClaim);
        int weekStart = weekStart(d.streak, claimedToday);
        boolean ready = d.playMs >= requiredMs;
        long remainingMs = Math.max(0, requiredMs - d.playMs);

        ItemStack bg = item(Material.GRAY_STAINED_GLASS_PANE, 1, " ", List.of(), false);
        for (int i = 0; i < MENU_SIZE; i++) inv.setItem(i, bg);

        inv.setItem(SLOT_INFO, infoItem(d, claimedToday, ready, weekStart));
        for (int i = 0; i < 7; i++) {
            inv.setItem(FIRST_DAY_SLOT + i, dayItem(i + 1, weekStart + i, d.streak, claimedToday, ready, remainingMs));
        }
        inv.setItem(SLOT_PROGRESS, progressItem(d, ready, remainingMs));
    }

    private ItemStack infoItem(PlayerData d, boolean claimedToday, boolean ready, int weekStart) {
        List<String> lore = new ArrayList<>();
        lore.add("<gray>Nuværende streak: <yellow>" + d.streak + " " + dage(d.streak));
        lore.add("<gray>Uge: <white>" + ((weekStart - 1) / 7 + 1));
        lore.add(" ");
        if (claimedToday) {
            lore.add("<green>✔ Dagens belønning er hentet!");
            lore.add("<gray>Kom tilbage i morgen for Dag " + (d.streak + 1) + ".");
            if (d.streak % 7 == 0) lore.add("<gold>Ny uge i morgen – belønningerne stiger!");
        } else if (ready) {
            lore.add("<green>Dagens belønning er klar!");
            lore.add("<gray>Klik på <yellow>Dag " + (d.streak + 1) + " <gray>for at hente den.");
        } else {
            lore.add("<yellow>Spil færdig for at låse op.");
        }
        lore.add(" ");
        lore.add("<dark_gray>Misser du en dag, starter du forfra på Dag 1.");
        return item(Material.CAMPFIRE, 1, "<gold><bold>Login-streak", lore, false);
    }

    private ItemStack progressItem(PlayerData d, boolean ready, long remainingMs) {
        int filled = requiredMs <= 0 ? 10 : (int) Math.min(10, d.playMs * 10 / requiredMs);
        String bar = "<green>" + "█".repeat(filled) + "<dark_gray>" + "█".repeat(10 - filled);
        long playedSec = d.playMs / 1000;
        long reqMin = requiredMs / 60_000L;
        List<String> lore = new ArrayList<>();
        lore.add(bar);
        lore.add("<gray>Spillet i dag: <white>" + (playedSec / 60) + ":" + String.format("%02d", playedSec % 60)
                + " <dark_gray>/ <white>" + reqMin + ":00");
        lore.add(" ");
        lore.add(ready ? "<green>Kravet er opfyldt!" : "<gray>Du skal spille <yellow>" + formatTime(remainingMs) + " <gray>mere.");
        return item(ready ? Material.LIME_DYE : Material.CLOCK, 1,
                ready ? "<green><bold>Spilletid opfyldt ✔" : "<aqua><bold>Spilletid i dag", lore, false);
    }

    private ItemStack dayItem(int idx, int day, int streak, boolean claimedToday, boolean ready, long remainingMs) {
        Reward r = rewardFor(day);
        List<String> lore = new ArrayList<>(rewardLore(r));
        lore.add(" ");

        if (day <= streak) {
            lore.add("<green>✔ Hentet");
            return item(Material.LIME_STAINED_GLASS_PANE, idx,
                    "<green><bold>Dag " + day + " <dark_gray>- <green>Hentet", lore, false);
        }
        if (!claimedToday && day == streak + 1) {
            if (ready) {
                lore.add("<green><bold>▶ Klik for at hente!");
                return item(r.icon(), 1, "<gold><bold>Dag " + day + " <dark_gray>- <yellow>Klar!", lore, true);
            }
            lore.add("<gray>Spil <yellow>" + formatTime(remainingMs) + " <gray>mere for at låse op.");
            return item(Material.ORANGE_STAINED_GLASS_PANE, idx,
                    "<yellow><bold>Dag " + day + " <dark_gray>- <yellow>Låst", lore, false);
        }
        if (claimedToday && day == streak + 1) {
            lore.add("<yellow>Kan hentes i morgen");
        } else {
            lore.add("<dark_gray>Endnu ikke nået");
        }
        return item(Material.GRAY_STAINED_GLASS_PANE, idx, "<gray><bold>Dag " + day, lore, false);
    }

    private List<String> rewardLore(Reward r) {
        List<String> lore = new ArrayList<>();
        lore.add("<gray>Belønning:");
        for (String line : r.lines()) lore.add("<dark_gray> • " + line);
        return lore;
    }

    private void handleDayClick(Player p, int slotIndex) {
        PlayerData d = cache.get(p.getUniqueId());
        if (d == null) return;

        LocalDate today = today();
        rollPlaytime(d, today);
        normalize(d, today);

        boolean claimedToday = today.equals(d.lastClaim);
        int day = weekStart(d.streak, claimedToday) + slotIndex - 1;

        if (day <= d.streak) {
            msg(p, "<red>Du har allerede hentet Dag " + day + ".");
            play(p, Sound.ENTITY_VILLAGER_NO, 1f, 1f);
            return;
        }
        if (claimedToday) {
            msg(p, "<yellow>Kom tilbage i morgen for at hente Dag " + (d.streak + 1) + ".");
            play(p, Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 0.8f);
            return;
        }
        if (day != d.streak + 1) {
            msg(p, "<red>Du er ikke nået til Dag " + day + " endnu. <gray>Næste dag er <white>Dag " + (d.streak + 1) + "<gray>.");
            play(p, Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 0.8f);
            return;
        }
        if (d.playMs < requiredMs) {
            msg(p, "<yellow>Du skal spille <white>" + formatTime(requiredMs - d.playMs) + " <yellow>mere i dag, før du kan hente belønningen.");
            play(p, Sound.ENTITY_VILLAGER_NO, 1f, 1f);
            return;
        }

        // Hent belønning: gem streak med det samme, så den ikke kan snydes eller gå tabt
        d.streak = d.streak + 1;
        d.lastClaim = today;
        store(p.getUniqueId(), p.getName(), d);
        writeFile();

        startAnimation(p, day);
    }

    // ============================================================
    //  Animation
    // ============================================================

    private void startAnimation(Player p, int day) {
        AnimHolder h = new AnimHolder(p, day, rewardFor(day));
        Inventory inv = Bukkit.createInventory(h, MENU_SIZE, MM.deserialize("<gold><bold>Dag " + day + " – Din belønning!"));
        h.inv = inv;
        animations.put(p.getUniqueId(), h);
        p.openInventory(inv);
        play(p, Sound.BLOCK_ENDER_CHEST_OPEN, 1f, 1.4f);

        // Hjulet lander præcis på dagens belønning
        int base = 22;
        int total = base + Math.floorMod((day - h.weekStart) - 3 - base, 7);
        animStep(h, 0, total);
    }

    private void animStep(AnimHolder h, int f, int total) {
        Player p = h.player;
        if (h.done || !p.isOnline() || animations.get(p.getUniqueId()) != h) return;
        Inventory inv = h.inv;

        // Kanten "løber rundt" i regnbuefarver
        for (int i = 0; i < CHASE.length; i++) {
            inv.setItem(CHASE[i], item(CHASE_COLORS[(i + f) % CHASE_COLORS.length], 1, " ", List.of(), false));
        }
        // Hjul med belønninger der ruller forbi
        for (int i = 0; i < 7; i++) {
            Reward r = rewardFor(h.weekStart + ((f + i) % 7));
            inv.setItem(FIRST_DAY_SLOT + i, item(r.icon(), 1, r.name(), List.of(), false));
        }
        inv.setItem(SLOT_INFO, item(Material.END_ROD, 1, "<yellow>▼", List.of(), false));
        inv.setItem(SLOT_PROGRESS, item(Material.END_ROD, 1, "<yellow>▲", List.of(), false));

        float pitch = Math.min(2f, 0.5f + 1.5f * f / total);
        play(p, Sound.BLOCK_NOTE_BLOCK_CHIME, 0.8f, pitch);

        if (f >= total) {
            reveal(h);
            return;
        }
        int delay = f < total - 10 ? 2 : (f < total - 4 ? 3 : 5);
        h.task = Bukkit.getScheduler().runTaskLater(this, () -> animStep(h, f + 1, total), delay);
    }

    private void reveal(AnimHolder h) {
        Player p = h.player;
        Inventory inv = h.inv;
        h.done = true;
        grant(h);

        for (int i = 0; i < CHASE.length; i++) {
            inv.setItem(CHASE[i], item(i % 2 == 0 ? Material.YELLOW_STAINED_GLASS_PANE : Material.ORANGE_STAINED_GLASS_PANE,
                    1, " ", List.of(), false));
        }
        ItemStack dark = item(Material.BLACK_STAINED_GLASS_PANE, 1, " ", List.of(), false);
        for (int i = 0; i < 7; i++) inv.setItem(FIRST_DAY_SLOT + i, dark);
        inv.setItem(FIRST_DAY_SLOT + 3, item(h.reward.icon(), 1, h.reward.name(), rewardLore(h.reward), true));
        inv.setItem(SLOT_INFO, item(Material.NETHER_STAR, 1, "<gold><bold>★ Dag " + h.day + " ★",
                List.of("<gray>Din belønning er givet!"), true));
        inv.setItem(SLOT_PROGRESS, item(Material.LIME_CONCRETE, 1, "<green><bold>✔ Færdig",
                List.of("<gray>Klik for at lukke"), false));

        play(p, Sound.UI_TOAST_CHALLENGE_COMPLETE, 1f, 1f);
        play(p, Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.1f);
        play(p, Sound.ENTITY_FIREWORK_ROCKET_BLAST, 1f, 1f);

        PlayerData d = cache.get(p.getUniqueId());
        int streak = d == null ? h.day : d.streak;
        p.showTitle(Title.title(
                MM.deserialize("<gold><bold>Dag " + h.day + "!"),
                MM.deserialize(h.reward.name()),
                Title.Times.times(Duration.ofMillis(200), Duration.ofMillis(2500), Duration.ofMillis(600))));
        p.sendMessage(MM.deserialize(PREFIX + "<green>Du hentede din <gold>Dag " + h.day + "<green>-belønning: " + h.reward.name()));
        p.sendMessage(MM.deserialize(PREFIX + "<gray>Din streak er nu <yellow>" + streak + " " + dage(streak)
                + "<gray>. Kom tilbage i morgen!"));
        if (h.day % 7 == 0) {
            Bukkit.broadcast(MM.deserialize(PREFIX + "<yellow><name> <gray>har klaret en <gold>" + h.day
                    + "-dages login-streak<gray>! <gold>★", n(p)));
        }

        // Glimtende kant efter afsløringen
        h.task = new BukkitRunnable() {
            int t = 0;

            @Override
            public void run() {
                if (animations.get(p.getUniqueId()) != h || t >= 14) {
                    cancel();
                    return;
                }
                t++;
                for (int i = 0; i < CHASE.length; i++) {
                    Material m = ((i + t) % 2 == 0) ? Material.YELLOW_STAINED_GLASS_PANE : Material.WHITE_STAINED_GLASS_PANE;
                    inv.setItem(CHASE[i], item(m, 1, " ", List.of(), false));
                }
                if (t % 4 == 0) play(p, Sound.ENTITY_FIREWORK_ROCKET_TWINKLE, 0.6f, 1.4f);
            }
        }.runTaskTimer(this, 4L, 4L);
    }

    /** Giver selve belønningen (køres præcis én gang pr. hentning). */
    private void grant(AnimHolder h) {
        if (h.granted) return;
        h.granted = true;
        for (String raw : h.reward.commands()) {
            String c = raw.startsWith("/") ? raw.substring(1) : raw;
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), c.replace("%player%", h.player.getName()));
        }
        getLogger().info(h.player.getName() + " hentede Dag " + h.day + "-belønningen.");
    }

    private void burst(Player p) {
        Location loc = p.getLocation().add(0, 1, 0);
        p.spawnParticle(Particle.TOTEM_OF_UNDYING, loc, 60, 0.6, 0.8, 0.6, 0.4);
        p.spawnParticle(Particle.FIREWORK, loc, 30, 0.5, 0.8, 0.5, 0.1);
        play(p, Sound.ENTITY_FIREWORK_ROCKET_TWINKLE, 1f, 1.2f);
    }

    // ============================================================
    //  Data
    // ============================================================

    private PlayerData load(UUID id) {
        PlayerData d = new PlayerData();
        String path = "players." + id + ".";
        d.streak = data.getInt(path + "streak", 0);
        d.lastClaim = parseDate(data.getString(path + "last-claim"));
        d.playDate = parseDate(data.getString(path + "play-date"));
        d.playMs = data.getLong(path + "play-ms", 0L);
        return d;
    }

    private void store(UUID id, String name, PlayerData d) {
        String path = "players." + id + ".";
        if (name != null) data.set(path + "name", name);
        data.set(path + "streak", d.streak);
        data.set(path + "last-claim", d.lastClaim == null ? null : d.lastClaim.toString());
        data.set(path + "play-date", d.playDate == null ? null : d.playDate.toString());
        data.set(path + "play-ms", d.playMs);
    }

    private void saveAll() {
        for (Map.Entry<UUID, PlayerData> en : cache.entrySet()) {
            Player p = Bukkit.getPlayer(en.getKey());
            store(en.getKey(), p != null ? p.getName() : null, en.getValue());
        }
        writeFile();
    }

    private void writeFile() {
        try {
            data.save(dataFile);
        } catch (IOException ex) {
            getLogger().severe("Kunne ikke gemme data.yml: " + ex.getMessage());
        }
    }

    private static LocalDate parseDate(String s) {
        if (s == null) return null;
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    // ============================================================
    //  Hjælpefunktioner
    // ============================================================

    private static String dage(int n) {
        return n == 1 ? "dag" : "dage";
    }

    private static String formatTime(long ms) {
        long s = (ms + 999) / 1000;
        long m = s / 60;
        long sec = s % 60;
        return m > 0 ? m + " min " + sec + " sek" : sec + " sek";
    }

    private static ItemStack item(Material m, int amount, String name, List<String> lore, boolean glint) {
        ItemStack it = new ItemStack(m, Math.max(1, Math.min(amount, 64)));
        ItemMeta meta = it.getItemMeta();
        meta.displayName(MM.deserialize("<!italic>" + name));
        if (!lore.isEmpty()) {
            List<Component> l = new ArrayList<>();
            for (String s : lore) l.add(MM.deserialize("<!italic>" + s));
            meta.lore(l);
        }
        if (glint) meta.setEnchantmentGlintOverride(true);
        it.setItemMeta(meta);
        return it;
    }

    private static TagResolver n(Player p) {
        return Placeholder.unparsed("name", p.getName());
    }

    private static void msg(CommandSender s, String mm, TagResolver... resolvers) {
        s.sendMessage(MM.deserialize(PREFIX + mm, resolvers));
    }

    private static void play(Player p, Sound sound, float volume, float pitch) {
        p.playSound(p.getLocation(), sound, volume, pitch);
    }

    // ============================================================
    //  Datastrukturer
    // ============================================================

    private record Reward(String name, Material icon, List<String> lines, List<String> commands) {
    }

    private static final class PlayerData {
        int streak;
        LocalDate lastClaim;
        LocalDate playDate;
        long playMs;
    }

    private static final class MenuHolder implements InventoryHolder {
        Inventory inv;

        @Override
        public Inventory getInventory() {
            return inv;
        }
    }

    private static final class AnimHolder implements InventoryHolder {
        final Player player;
        final int day;
        final Reward reward;
        final int weekStart;
        Inventory inv;
        boolean granted;
        boolean done;
        BukkitTask task;

        AnimHolder(Player player, int day, Reward reward) {
            this.player = player;
            this.day = day;
            this.reward = reward;
            this.weekStart = ((day - 1) / 7) * 7 + 1;
        }

        @Override
        public Inventory getInventory() {
            return inv;
        }
    }
}
