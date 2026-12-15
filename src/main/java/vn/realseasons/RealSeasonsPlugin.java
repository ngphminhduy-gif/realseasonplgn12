package vn.realseasons;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.WeatherType;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.File;
import java.io.IOException;
import java.time.LocalDate;
import java.time.MonthDay;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

public final class RealSeasonsPlugin extends JavaPlugin implements Listener {

    /** Lựa chọn 2 góc bằng xẻng vàng. */
    public static final class Selection {
        public Location a, b;
        boolean nextIsA = true;
    }

    public final Map<String, Zone> zones = new LinkedHashMap<>();
    public final Map<UUID, Selection> selections = new HashMap<>();
    private final Map<UUID, String> insideZone = new HashMap<>();
    private final Map<Season, MonthDay> starts = new EnumMap<>(Season.class);
    private ZoneId zoneId = ZoneId.of("Asia/Ho_Chi_Minh");
    private File zonesFile;
    public SeasonalWorld engine;
    private NamespacedKey wandKey;
    /** Người chơi đang bị ép thời tiết "quang" riêng trong vùng mùa đông (để không thấy mưa thay vì tuyết). */
    private final java.util.Set<UUID> weatherOverride = new java.util.HashSet<>();
    /** Mùa ép thử (không lưu). null = theo ngày thật. */
    public Season override = null;

    private static final Material[] AUTUMN_BLOCKS = {
            Material.ORANGE_TERRACOTTA, Material.YELLOW_CONCRETE_POWDER, Material.RED_TERRACOTTA
    };

    @Override
    public void onEnable() {
        saveDefaultConfig();
        zonesFile = new File(getDataFolder(), "zones.yml");
        wandKey = new NamespacedKey(this, "wand");
        engine = new SeasonalWorld(this);
        loadAll();

        getServer().getPluginManager().registerEvents(this, this);
        getServer().getPluginManager().registerEvents(engine, this);
        SeasonCommand cmd = new SeasonCommand(this);
        getCommand("season").setExecutor(cmd);
        getCommand("season").setTabCompleter(cmd);

        engine.start();

        new BukkitRunnable() {
            @Override
            public void run() { particleTick(); }
        }.runTaskTimer(this, 40L, Math.max(1, getConfig().getInt("update-interval-ticks", 5)));
    }

    @Override
    public void onDisable() {
        if (engine != null) engine.stop();
        clearWeatherOverrides();
    }

    public void loadAll() {
        reloadConfig();
        zoneId = ZoneId.of(getConfig().getString("timezone", "Asia/Ho_Chi_Minh"));
        starts.clear();
        for (Season s : Season.values()) {
            String def = switch (s) {
                case SPRING -> "03-01";
                case SUMMER -> "06-01";
                case AUTUMN -> "09-01";
                case WINTER -> "12-01";
            };
            String v = getConfig().getString("seasons." + s.name().toLowerCase(), def);
            MonthDay md;
            try {
                md = MonthDay.parse("--" + v);
            } catch (Exception e) {
                getLogger().warning("Ngày không hợp lệ cho " + s + ": " + v + ", dùng mặc định " + def);
                md = MonthDay.parse("--" + def);
            }
            starts.put(s, md);
        }
        zones.clear();
        if (zonesFile.exists()) {
            YamlConfiguration y = YamlConfiguration.loadConfiguration(zonesFile);
            ConfigurationSection sec = y.getConfigurationSection("zones");
            if (sec != null) {
                for (String name : sec.getKeys(false)) {
                    ConfigurationSection z = sec.getConfigurationSection(name);
                    if (z == null) continue;
                    Zone zone = new Zone(name, z.getString("world", "world"),
                            z.getInt("x1"), z.getInt("z1"), z.getInt("x2"), z.getInt("z2"));
                    zone.mode = z.getString("mode", "auto");
                    zone.leaves = z.getBoolean("leaves", true);
                    zone.saplings = z.getBoolean("saplings", true);
                    zone.particles = z.getBoolean("particles", true);
                    zone.snow = z.getBoolean("snow", true);
                    zone.ice = z.getBoolean("ice", true);
                    zone.growMin = z.getInt("grow-min", -1);
                    zone.growMax = z.getInt("grow-max", -1);
                    zones.put(name, zone);
                }
            }
        }
        if (engine != null) engine.refreshConfig();
    }

    public void saveZones() {
        YamlConfiguration y = new YamlConfiguration();
        for (Zone z : zones.values()) {
            String p = "zones." + z.name + ".";
            y.set(p + "world", z.world);
            y.set(p + "x1", z.minX);
            y.set(p + "z1", z.minZ);
            y.set(p + "x2", z.maxX);
            y.set(p + "z2", z.maxZ);
            y.set(p + "mode", z.mode);
            y.set(p + "leaves", z.leaves);
            y.set(p + "saplings", z.saplings);
            y.set(p + "particles", z.particles);
            y.set(p + "snow", z.snow);
            y.set(p + "ice", z.ice);
            y.set(p + "grow-min", z.growMin);
            y.set(p + "grow-max", z.growMax);
        }
        try {
            getDataFolder().mkdirs();
            y.save(zonesFile);
        } catch (IOException e) {
            getLogger().severe("Không lưu được zones.yml: " + e.getMessage());
        }
    }

    /** Mùa hiện tại theo ngày thật (hoặc mùa ép thử). */
    public Season currentSeason() {
        if (override != null) return override;
        LocalDate d = LocalDate.now(zoneId);
        MonthDay today = MonthDay.of(d.getMonth(), d.getDayOfMonth());
        Season best = null;
        MonthDay bestStart = null;
        Season latest = null;
        MonthDay latestStart = null;
        for (Map.Entry<Season, MonthDay> e : starts.entrySet()) {
            MonthDay s = e.getValue();
            if (latestStart == null || s.isAfter(latestStart)) { latest = e.getKey(); latestStart = s; }
            if (!s.isAfter(today) && (bestStart == null || s.isAfter(bestStart))) { best = e.getKey(); bestStart = s; }
        }
        return best != null ? best : latest;
    }

    public LocalDate realDate() { return LocalDate.now(zoneId); }

    public ZoneId zoneId() { return zoneId; }

    /** Mùa thực sự áp dụng cho vùng, null nếu tắt. */
    public Season effective(Zone z) {
        String m = z.mode == null ? "auto" : z.mode.toLowerCase();
        if (m.equals("off")) return null;
        if (m.equals("auto")) return currentSeason();
        Season s = Season.parse(m);
        return s != null ? s : currentSeason();
    }

    public Zone zoneAt(Location l) {
        for (Zone z : zones.values()) if (z.contains(l)) return z;
        return null;
    }

    public Zone zoneAtXZ(String world, int x, int z) {
        for (Zone zn : zones.values()) if (zn.contains(world, x, z)) return zn;
        return null;
    }

    private void clearWeatherOverrides() {
        for (UUID id : new java.util.ArrayList<>(weatherOverride)) {
            Player pl = Bukkit.getPlayer(id);
            if (pl != null) pl.resetPlayerWeather();
        }
        weatherOverride.clear();
    }

    private void particleTick() {
        boolean hideRain = getConfig().getBoolean("snowfall.enabled", true) && getConfig().getBoolean("snowfall.hide-rain", true);
        if (zones.isEmpty()) {
            if (!weatherOverride.isEmpty()) clearWeatherOverrides();
            return;
        }
        boolean announce = getConfig().getBoolean("announce-enter", true);
        boolean particlesOn = getConfig().getBoolean("particles.enabled", true);
        for (Player p : Bukkit.getOnlinePlayers()) {
            Zone z = zoneAt(p.getLocation());
            boolean wantClear = hideRain && z != null && z.particles && effective(z) == Season.WINTER;
            if (wantClear && weatherOverride.add(p.getUniqueId())) p.setPlayerWeather(WeatherType.CLEAR);
            else if (!wantClear && weatherOverride.remove(p.getUniqueId())) p.resetPlayerWeather();
            String prev = insideZone.get(p.getUniqueId());
            String now = z == null ? null : z.name;
            if (!Objects.equals(prev, now)) {
                if (now == null) insideZone.remove(p.getUniqueId());
                else insideZone.put(p.getUniqueId(), now);
                if (announce && z != null) {
                    Season s = effective(z);
                    if (s != null) {
                        p.sendActionBar(Component.text(s.label + " - " + z.name, NamedTextColor.AQUA));
                    }
                }
            }
            if (z == null || !particlesOn || !z.particles) continue;
            Season s = effective(z);
            if (s != null) spawnEffect(p, z, s);
        }
    }

    private void spawnEffect(Player p, Zone z, Season s) {
        if (s == Season.SUMMER) return;
        var r = ThreadLocalRandom.current();
        int radius = getConfig().getInt("radius", 14);
        int height = getConfig().getInt("height", 9);
        int density = getConfig().getInt("density", 8);
        Location base = p.getLocation();
        String world = base.getWorld().getName();
        if (s == Season.WINTER && getConfig().getBoolean("snowfall.enabled", true)) {
            density = base.getWorld().hasStorm()
                    ? getConfig().getInt("snowfall.density-storm", 35)
                    : getConfig().getInt("snowfall.density-clear", 10);
        }
        for (int i = 0; i < density; i++) {
            double x = base.getX() + (r.nextDouble() * 2 - 1) * radius;
            double zz = base.getZ() + (r.nextDouble() * 2 - 1) * radius;
            if (!z.contains(world, x, zz)) continue; // chỉ bên trong vùng
            double y = base.getY() + 1 + r.nextDouble() * height;
            Location loc = new Location(base.getWorld(), x, y, zz);
            switch (s) {
                case WINTER -> p.spawnParticle(Particle.SNOWFLAKE, loc, 1, 0, 0, 0, 0.01);
                case SPRING -> p.spawnParticle(Particle.CHERRY_LEAVES, loc, 1, 0, 0, 0, 0);
                case AUTUMN -> {
                    BlockData bd = Bukkit.createBlockData(AUTUMN_BLOCKS[r.nextInt(AUTUMN_BLOCKS.length)]);
                    p.spawnParticle(Particle.FALLING_DUST, loc, 1, 0, 0, 0, 0, bd);
                }
                default -> { }
            }
        }
    }

    // ----- Gậy chọn vùng (vật phẩm riêng, có thẻ ẩn, không đụng xẻng vàng/gậy gỗ của plugin claim) -----
    public ItemStack createWand() {
        Material m = Material.matchMaterial(getConfig().getString("wand.material", "BLAZE_ROD"));
        if (m == null || !m.isItem()) m = Material.BLAZE_ROD;
        ItemStack item = new ItemStack(m);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text("Gậy chọn vùng mùa", NamedTextColor.AQUA));
        meta.lore(List.of(Component.text("Chuột phải 2 góc, rồi /season zone create <tên>", NamedTextColor.GRAY)));
        meta.getPersistentDataContainer().set(wandKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    private boolean isWand(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return false;
        Byte b = item.getItemMeta().getPersistentDataContainer().get(wandKey, PersistentDataType.BYTE);
        return b != null && b == (byte) 1;
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player p = e.getPlayer();
        if (!isWand(p.getInventory().getItemInMainHand())) return;
        if (!p.hasPermission("realseasons.admin")) return;
        if (e.getClickedBlock() == null) return;
        e.setCancelled(true); // không xúc đường đất
        Selection sel = selections.computeIfAbsent(p.getUniqueId(), k -> new Selection());
        Location l = e.getClickedBlock().getLocation();
        if (sel.nextIsA) {
            sel.a = l;
            send(p, "Góc 1: " + l.getBlockX() + ", " + l.getBlockZ() + ". Bấm chuột phải góc đối diện.", NamedTextColor.YELLOW);
        } else {
            sel.b = l;
            send(p, "Góc 2: " + l.getBlockX() + ", " + l.getBlockZ() + ". Gõ /season zone create <tên> để tạo vùng.", NamedTextColor.YELLOW);
        }
        sel.nextIsA = !sel.nextIsA;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        insideZone.remove(e.getPlayer().getUniqueId());
        weatherOverride.remove(e.getPlayer().getUniqueId());
        selections.remove(e.getPlayer().getUniqueId());
    }

    public void send(CommandSender to, String msg, NamedTextColor color) {
        to.sendMessage(Component.text(msg, color));
    }
}
