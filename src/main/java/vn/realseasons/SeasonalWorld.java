package vn.realseasons;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.HeightMap;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Leaves;
import org.bukkit.block.data.type.Snow;
import org.bukkit.block.data.Levelled;
import org.bukkit.block.BlockSupport;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Phần tác động thật lên thế giới trong các vùng mùa:
 *  1) Đổi lá cây tự nhiên (có ghi lại loại lá gốc trong chunk để trả lại).
 *  2) Đặt cây con theo mùa và theo dõi để gỡ khi hết mùa.
 * Không đổi biome.
 */
public final class SeasonalWorld implements Listener {

    /** KHÔNG ĐƯỢC đổi thứ tự: chỉ số trong danh sách này được lưu vào dữ liệu chunk. */
    private static final Material[] LEAF_LIST = {
            Material.OAK_LEAVES, Material.SPRUCE_LEAVES, Material.BIRCH_LEAVES, Material.JUNGLE_LEAVES,
            Material.ACACIA_LEAVES, Material.DARK_OAK_LEAVES, Material.MANGROVE_LEAVES, Material.CHERRY_LEAVES,
            Material.PALE_OAK_LEAVES, Material.AZALEA_LEAVES, Material.FLOWERING_AZALEA_LEAVES
    };

    record B(int x, int y, int z, Material m) { }

    static final class TreeEntry {
        final Season season;
        final String world;
        final int x, y, z;
        boolean grown;
        long growAt; // thời điểm (ms) cây con được phép lớn
        final List<B> blocks = new ArrayList<>();

        TreeEntry(Season season, String world, int x, int y, int z) {
            this.season = season;
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private final RealSeasonsPlugin pl;
    private final NamespacedKey keyRec;
    private final NamespacedKey keySig;
    private final NamespacedKey keyCoverRec;
    private final NamespacedKey keyCoverSig;
    private final File treesFile;
    private final List<TreeEntry> trees = new ArrayList<>();
    private final Map<Season, Material> leafMap = new EnumMap<>(Season.class);
    private final Map<Season, Material> sapMap = new EnumMap<>(Season.class);
    private boolean dirty = false;
    /** true khi chính plugin đang ép cây con lớn. */
    private boolean forcing = false;

    public SeasonalWorld(RealSeasonsPlugin pl) {
        this.pl = pl;
        this.keyRec = new NamespacedKey(pl, "leaf_records");
        this.keySig = new NamespacedKey(pl, "leaf_signature");
        this.keyCoverRec = new NamespacedKey(pl, "cover_records");
        this.keyCoverSig = new NamespacedKey(pl, "cover_signature");
        this.treesFile = new File(pl.getDataFolder(), "trees.yml");
    }

    public int trackedTrees() { return trees.size(); }

    // ---------------------------------------------------------------- cấu hình
    public void refreshConfig() {
        leafMap.clear();
        sapMap.clear();
        for (Season s : Season.values()) {
            String key = s.name().toLowerCase();
            String lv = pl.getConfig().getString("leaves." + key, "KEEP");
            if (lv != null && !lv.equalsIgnoreCase("KEEP") && !lv.equalsIgnoreCase("NONE")) {
                Material m = Material.matchMaterial(lv);
                if (m != null && leafIdx(m) >= 0) leafMap.put(s, m);
                else pl.getLogger().warning("leaves." + key + ": '" + lv + "' không hợp lệ, dùng KEEP.");
            }
            String sv = pl.getConfig().getString("saplings." + key, "NONE");
            if (sv != null && !sv.equalsIgnoreCase("NONE")) {
                Material m = Material.matchMaterial(sv);
                if (m != null && Tag.SAPLINGS.isTagged(m)) sapMap.put(s, m);
                else pl.getLogger().warning("saplings." + key + ": '" + sv + "' không phải cây con, dùng NONE.");
            }
        }
    }

    public void start() {
        loadTrees();
        long coverEvery = Math.max(20, pl.getConfig().getInt("winter-cover.run-interval-ticks", 100));
        new BukkitRunnable() {
            @Override
            public void run() {
                try { coverTick(); } catch (Exception e) { pl.getLogger().warning("coverTick: " + e); }
            }
        }.runTaskTimer(pl, 120L, coverEvery);
        long leafEvery = Math.max(20, pl.getConfig().getInt("leaves.run-interval-ticks", 100));
        long sapEvery = Math.max(20, pl.getConfig().getInt("saplings.interval-ticks", 200));
        new BukkitRunnable() {
            @Override
            public void run() {
                try { leafTick(); } catch (Exception e) { pl.getLogger().warning("leafTick: " + e); }
            }
        }.runTaskTimer(pl, 100L, leafEvery);
        new BukkitRunnable() {
            @Override
            public void run() {
                try { treeTick(); } catch (Exception e) { pl.getLogger().warning("treeTick: " + e); }
            }
        }.runTaskTimer(pl, 140L, sapEvery);
        new BukkitRunnable() {
            @Override
            public void run() { if (dirty) saveTrees(); }
        }.runTaskTimer(pl, 1200L, 1200L);
    }

    public void stop() { saveTrees(); }

    // ---------------------------------------------------------------- lá cây
    private static int leafIdx(Material m) {
        for (int i = 0; i < LEAF_LIST.length; i++) if (LEAF_LIST[i] == m) return i;
        return -1;
    }

    private Material desiredLeaf(String world, int x, int z) {
        if (!pl.getConfig().getBoolean("leaves.enabled", true)) return null;
        Zone zn = pl.zoneAtXZ(world, x, z);
        if (zn == null || !zn.leaves) return null;
        Season s = pl.effective(zn);
        return s == null ? null : leafMap.get(s);
    }

    private String signature(Chunk c) {
        if (!pl.getConfig().getBoolean("leaves.enabled", true)) return "";
        String w = c.getWorld().getName();
        int minX = c.getX() << 4, minZ = c.getZ() << 4, maxX = minX + 15, maxZ = minZ + 15;
        StringBuilder sb = new StringBuilder();
        for (Zone z : pl.zones.values()) {
            if (!z.world.equals(w) || !z.leaves) continue;
            if (z.maxX < minX || z.minX > maxX || z.maxZ < minZ || z.minZ > maxZ) continue;
            Season s = pl.effective(z);
            Material m = s == null ? null : leafMap.get(s);
            sb.append(z.name).append(':').append(z.minX).append(',').append(z.maxX).append(',')
                    .append(z.minZ).append(',').append(z.maxZ).append(':')
                    .append(m == null ? "-" : m.name()).append(';');
        }
        return sb.toString();
    }

    private void leafTick() {
        int budget = Math.max(1, pl.getConfig().getInt("leaves.chunks-per-run", 2));
        for (World w : Bukkit.getWorlds()) {
            for (Chunk c : w.getLoadedChunks()) {
                if (budget <= 0) return;
                String sig = signature(c);
                String old = c.getPersistentDataContainer().get(keySig, PersistentDataType.STRING);
                if (sig.equals(old == null ? "" : old)) continue;
                processChunk(c, sig);
                budget--;
            }
        }
    }

    private BlockData convert(BlockData old, Material target) {
        BlockData nd = target.createBlockData();
        if (old instanceof Leaves ol && nd instanceof Leaves nl) {
            nl.setPersistent(ol.isPersistent());
            nl.setDistance(ol.getDistance());
            nl.setWaterlogged(ol.isWaterlogged());
        }
        return nd;
    }

    private void processChunk(Chunk c, String sig) {
        World w = c.getWorld();
        String wn = w.getName();
        PersistentDataContainer pdc = c.getPersistentDataContainer();
        List<int[]> recs = decode(pdc.get(keyRec, PersistentDataType.BYTE_ARRAY), c);
        List<int[]> keep = new ArrayList<>();

        // Bước 1: trả lại hoặc giữ các lá đã đổi trước đó
        for (int[] r : recs) {
            if (r[3] < 0 || r[3] >= LEAF_LIST.length || r[4] < 0 || r[4] >= LEAF_LIST.length) continue;
            Block b = w.getBlockAt(r[0], r[1], r[2]);
            if (b.getType() != LEAF_LIST[r[4]]) continue; // block đã bị người chơi/thế giới đổi, bỏ bản ghi
            Material want = desiredLeaf(wn, r[0], r[2]);
            if (want != null && leafIdx(want) == r[4]) {
                keep.add(r);
            } else {
                b.setBlockData(convert(b.getBlockData(), LEAF_LIST[r[3]]), false);
            }
        }

        // Bước 2: đổi các lá tự nhiên chưa đổi
        int baseX = c.getX() << 4, baseZ = c.getZ() << 4;
        for (int lx = 0; lx < 16; lx++) {
            for (int lz = 0; lz < 16; lz++) {
                int x = baseX + lx, z = baseZ + lz;
                Material want = desiredLeaf(wn, x, z);
                if (want == null) continue;
                int wantIdx = leafIdx(want);
                int top = w.getHighestBlockYAt(x, z);
                int ground = w.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
                for (int y = Math.max(ground, top - 64); y <= top; y++) {
                    Block b = w.getBlockAt(x, y, z);
                    int oi = leafIdx(b.getType());
                    if (oi < 0 || oi == wantIdx) continue;
                    if (!(b.getBlockData() instanceof Leaves ld) || ld.isPersistent()) continue; // bỏ lá do người chơi đặt
                    b.setBlockData(convert(ld, want), false);
                    keep.add(new int[]{x, y, z, oi, wantIdx});
                }
            }
        }

        if (keep.isEmpty()) pdc.remove(keyRec);
        else pdc.set(keyRec, PersistentDataType.BYTE_ARRAY, encode(keep, w));
        if (sig.isEmpty()) pdc.remove(keySig);
        else pdc.set(keySig, PersistentDataType.STRING, sig);
    }

    private List<int[]> decode(byte[] arr, Chunk c) {
        List<int[]> l = new ArrayList<>();
        if (arr == null) return l;
        ByteBuffer bb = ByteBuffer.wrap(arr);
        int minY = c.getWorld().getMinHeight();
        while (bb.remaining() >= 5) {
            int xz = bb.get() & 0xFF;
            int y = (bb.getShort() & 0xFFFF) + minY;
            int orig = bb.get() & 0xFF;
            int app = bb.get() & 0xFF;
            l.add(new int[]{(c.getX() << 4) + (xz >> 4), y, (c.getZ() << 4) + (xz & 15), orig, app});
        }
        return l;
    }

    private byte[] encode(List<int[]> recs, World w) {
        int minY = w.getMinHeight();
        ByteBuffer bb = ByteBuffer.allocate(recs.size() * 5);
        for (int[] r : recs) {
            bb.put((byte) (((r[0] & 15) << 4) | (r[2] & 15)));
            bb.putShort((short) (r[1] - minY));
            bb.put((byte) r[3]);
            bb.put((byte) r[4]);
        }
        return bb.array();
    }

    // ---------------------------------------------------------------- tuyết & băng mùa đông
    private static final int K_SNOW_AIR = 1, K_SNOW_GRASS = 2, K_SNOW_FERN = 3, K_ICE = 4;

    private boolean coverGlobal() { return pl.getConfig().getBoolean("winter-cover.enabled", true); }

    /** bit 1 = phủ tuyết, bit 2 = đóng băng nước, cho cột (x,z). */
    private int coverMode(String world, int x, int z) {
        if (!coverGlobal()) return 0;
        Zone zn = pl.zoneAtXZ(world, x, z);
        if (zn == null || pl.effective(zn) != Season.WINTER) return 0;
        int m = 0;
        if (zn.snow && pl.getConfig().getBoolean("winter-cover.snow.enabled", true)) m |= 1;
        if (zn.ice && pl.getConfig().getBoolean("winter-cover.ice.enabled", true)) m |= 2;
        return m;
    }

    private String coverSignature(Chunk c) {
        if (!coverGlobal()) return "";
        String w = c.getWorld().getName();
        int minX = c.getX() << 4, minZ = c.getZ() << 4, maxX = minX + 15, maxZ = minZ + 15;
        StringBuilder sb = new StringBuilder();
        for (Zone z : pl.zones.values()) {
            if (!z.world.equals(w) || !(z.snow || z.ice)) continue;
            if (z.maxX < minX || z.minX > maxX || z.maxZ < minZ || z.minZ > maxZ) continue;
            sb.append(z.name).append(':').append(z.minX).append(',').append(z.maxX).append(',')
                    .append(z.minZ).append(',').append(z.maxZ).append(':')
                    .append(pl.effective(z) == Season.WINTER ? 'W' : '-')
                    .append(z.snow ? 's' : '-').append(z.ice ? 'i' : '-').append(';');
        }
        return sb.toString();
    }

    private void coverTick() {
        int budget = Math.max(1, pl.getConfig().getInt("winter-cover.chunks-per-run", 3));
        for (World w : Bukkit.getWorlds()) {
            if (w.getEnvironment() != World.Environment.NORMAL) continue;
            for (Chunk c : w.getLoadedChunks()) {
                if (budget <= 0) return;
                String sig = coverSignature(c);
                String old = c.getPersistentDataContainer().get(keyCoverSig, PersistentDataType.STRING);
                if (sig.equals(old == null ? "" : old)) continue;
                processCover(c, sig);
                budget--;
            }
        }
    }

    private static double hash01(int x, int z, int salt) {
        long h = x * 374761393L + z * 668265263L + salt * 2147483647L;
        h = (h ^ (h >>> 13)) * 1274126177L;
        h ^= (h >>> 16);
        return (h & 0xFFFFFF) / (double) 0x1000000;
    }

    /** Nhiễu giá trị mượt 0..1, tạo các mảng băng/tuyết liền nhau thay vì rải ngẫu nhiên từng ô. */
    private static double noise(double fx, double fz, int salt) {
        int x0 = (int) Math.floor(fx), z0 = (int) Math.floor(fz);
        double tx = fx - x0, tz = fz - z0;
        tx = tx * tx * (3 - 2 * tx);
        tz = tz * tz * (3 - 2 * tz);
        double a = hash01(x0, z0, salt), b = hash01(x0 + 1, z0, salt);
        double c = hash01(x0, z0 + 1, salt), d = hash01(x0 + 1, z0 + 1, salt);
        double top = a + (b - a) * tx;
        double bottom = c + (d - c) * tx;
        return top + (bottom - top) * tz;
    }

    private int surfaceY(World w, int x, int z) {
        int y = w.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING);
        if (y > w.getMinHeight() && w.getBlockAt(x, y, z).getType().isAir()) y--;
        return y;
    }

    private boolean canHoldSnow(Block b) {
        Material t = b.getType();
        if (t == Material.ICE || t == Material.PACKED_ICE || t == Material.BLUE_ICE || t == Material.FROSTED_ICE
                || t == Material.MAGMA_BLOCK || t == Material.HONEY_BLOCK || t == Material.BARRIER
                || t == Material.SOUL_SAND) return false;
        return t.isSolid() && b.getBlockData().isFaceSturdy(BlockFace.UP, BlockSupport.FULL);
    }

    private void processCover(Chunk c, String sig) {
        World w = c.getWorld();
        String wn = w.getName();
        PersistentDataContainer pdc = c.getPersistentDataContainer();
        List<int[]> recs = decodeCover(pdc.get(keyCoverRec, PersistentDataType.BYTE_ARRAY), c);
        List<int[]> keep = new ArrayList<>();
        java.util.Set<Integer> done = new java.util.HashSet<>();

        // Bước 1: giữ hoặc gỡ tuyết/băng đã đặt trước đó
        for (int[] r : recs) {
            Block b = w.getBlockAt(r[0], r[1], r[2]);
            boolean isIce = r[3] == K_ICE;
            if (b.getType() != (isIce ? Material.ICE : Material.SNOW)) continue; // đã bị tan/đổi, bỏ bản ghi
            int mode = coverMode(wn, r[0], r[2]);
            boolean want = isIce ? (mode & 2) != 0 : (mode & 1) != 0;
            if (want) {
                keep.add(r);
                done.add(((r[0] & 15) << 4) | (r[2] & 15));
                continue;
            }
            switch (r[3]) {
                case K_ICE -> b.setBlockData(Material.WATER.createBlockData(), true);
                case K_SNOW_GRASS -> b.setBlockData(Material.SHORT_GRASS.createBlockData(), false);
                case K_SNOW_FERN -> b.setBlockData(Material.FERN.createBlockData(), false);
                default -> b.setBlockData(Material.AIR.createBlockData(), false);
            }
        }

        // Bước 2: phủ tuyết và đóng băng các cột còn thiếu
        int maxLayers = Math.max(1, Math.min(8, pl.getConfig().getInt("winter-cover.snow.max-layers", 2)));
        double icePct = Math.max(0, Math.min(100, pl.getConfig().getDouble("winter-cover.ice.percent", 50))) / 100.0;
        boolean leavesSnow = pl.getConfig().getBoolean("winter-cover.snow.on-leaves", true);
        double leavesPct = Math.max(0, Math.min(100, pl.getConfig().getDouble("winter-cover.snow.on-leaves-percent", 80))) / 100.0;
        int baseX = c.getX() << 4, baseZ = c.getZ() << 4;
        for (int lx = 0; lx < 16; lx++) {
            for (int lz = 0; lz < 16; lz++) {
                if (done.contains((lx << 4) | lz)) continue;
                int x = baseX + lx, z = baseZ + lz;
                int mode = coverMode(wn, x, z);
                if (mode == 0) continue;
                int y = surfaceY(w, x, z);
                Block top = w.getBlockAt(x, y, z);
                Block above = top.getRelative(BlockFace.UP);

                if (top.getType() == Material.WATER) {
                    if ((mode & 2) == 0 || !above.getType().isAir()) continue;
                    if (!(top.getBlockData() instanceof Levelled lv) || lv.getLevel() != 0) continue; // chỉ nước nguồn
                    if (noise(x / 5.0, z / 5.0, 7) >= icePct) continue; // chừa mảng nước không đóng băng
                    top.setBlockData(Material.ICE.createBlockData(), false);
                    keep.add(new int[]{x, y, z, K_ICE});
                    continue;
                }

                if ((mode & 1) == 0) continue;
                boolean onLeaves = Tag.LEAVES.isTagged(top.getType());
                if (onLeaves) {
                    // tuyết đọng trên tán lá (chỉ lá lộ thiên ở mặt trên cùng của cây)
                    if (!leavesSnow || !above.getType().isAir()) continue;
                    if (noise(x / 4.0, z / 4.0, 11) >= leavesPct) continue;
                } else if (!canHoldSnow(top)) {
                    continue;
                }
                Material am = above.getType();
                int kind;
                if (am.isAir()) kind = K_SNOW_AIR;
                else if (am == Material.SHORT_GRASS) kind = K_SNOW_GRASS;
                else if (am == Material.FERN) kind = K_SNOW_FERN;
                else continue; // có cây trồng/vật khác phía trên: không đụng tới
                Snow sd = (Snow) Material.SNOW.createBlockData();
                int layers = onLeaves ? 1 : 1 + (int) Math.floor(noise(x / 5.0, z / 5.0, 3) * maxLayers);
                sd.setLayers(Math.max(sd.getMinimumLayers(), Math.min(layers, sd.getMaximumLayers())));
                above.setBlockData(sd, false);
                keep.add(new int[]{x, y + 1, z, kind});
            }
        }

        if (keep.isEmpty()) pdc.remove(keyCoverRec);
        else pdc.set(keyCoverRec, PersistentDataType.BYTE_ARRAY, encodeCover(keep, w));
        if (sig.isEmpty()) pdc.remove(keyCoverSig);
        else pdc.set(keyCoverSig, PersistentDataType.STRING, sig);
    }

    private List<int[]> decodeCover(byte[] arr, Chunk c) {
        List<int[]> l = new ArrayList<>();
        if (arr == null) return l;
        ByteBuffer bb = ByteBuffer.wrap(arr);
        int minY = c.getWorld().getMinHeight();
        while (bb.remaining() >= 4) {
            int xz = bb.get() & 0xFF;
            int y = (bb.getShort() & 0xFFFF) + minY;
            int kind = bb.get() & 0xFF;
            l.add(new int[]{(c.getX() << 4) + (xz >> 4), y, (c.getZ() << 4) + (xz & 15), kind});
        }
        return l;
    }

    private byte[] encodeCover(List<int[]> recs, World w) {
        int minY = w.getMinHeight();
        ByteBuffer bb = ByteBuffer.allocate(recs.size() * 4);
        for (int[] r : recs) {
            bb.put((byte) (((r[0] & 15) << 4) | (r[2] & 15)));
            bb.putShort((short) (r[1] - minY));
            bb.put((byte) r[3]);
        }
        return bb.array();
    }

    // ---------------------------------------------------------------- cây con
    private void treeTick() {
        if (!pl.getConfig().getBoolean("saplings.enabled", true)) return;
        maintainTrees();
        growSaplings();
        placeSaplings();
    }

    private boolean loaded(World w, int x, int z) { return w.isChunkLoaded(x >> 4, z >> 4); }

    private void maintainTrees() {
        boolean removeAtEnd = pl.getConfig().getBoolean("saplings.remove-at-season-end", true);
        int budget = Math.max(1, pl.getConfig().getInt("saplings.removal-blocks-per-run", 150));
        BlockData air = Material.AIR.createBlockData();
        Iterator<TreeEntry> it = trees.iterator();
        while (it.hasNext()) {
            TreeEntry t = it.next();
            World w = Bukkit.getWorld(t.world);
            if (w == null) continue;
            Zone z = pl.zoneAtXZ(t.world, t.x, t.z);
            if (z == null || !z.saplings) { it.remove(); dirty = true; continue; } // vùng bị xoá/tắt: bỏ theo dõi, cây giữ nguyên
            Season eff = pl.effective(z);
            if (eff == t.season) {
                if (!t.grown && loaded(w, t.x, t.z)
                        && !Tag.SAPLINGS.isTagged(w.getBlockAt(t.x, t.y, t.z).getType())) {
                    it.remove(); dirty = true; // cây con đã bị phá
                }
                continue;
            }
            if (!removeAtEnd) { it.remove(); dirty = true; continue; } // hết mùa nhưng giữ cây: thôi theo dõi
            if (!loaded(w, t.x, t.z)) continue;
            if (!t.grown) {
                Block b = w.getBlockAt(t.x, t.y, t.z);
                if (Tag.SAPLINGS.isTagged(b.getType())) b.setBlockData(air, false);
                it.remove(); dirty = true;
                continue;
            }
            while (budget > 0 && !t.blocks.isEmpty()) {
                B b = t.blocks.remove(t.blocks.size() - 1); // lá trước, thân sau
                if (!loaded(w, b.x(), b.z())) continue;
                Block blk = w.getBlockAt(b.x(), b.y(), b.z());
                Material cur = blk.getType();
                boolean same = cur == b.m() || (Tag.LEAVES.isTagged(b.m()) && Tag.LEAVES.isTagged(cur));
                if (same) { blk.setBlockData(air, false); budget--; }
            }
            dirty = true;
            if (t.blocks.isEmpty()) it.remove();
            if (budget <= 0) break;
        }
    }

    /** Thời điểm lớn của cây con mới: ngẫu nhiên trong khoảng phút của vùng (hoặc mặc định trong config). */
    private long nextGrowAt(Zone z) {
        int mn = pl.getConfig().getInt("saplings.growth-minutes-min", 20);
        int mx = pl.getConfig().getInt("saplings.growth-minutes-max", 60);
        if (z != null && z.growMin >= 0) { mn = z.growMin; mx = Math.max(z.growMin, z.growMax); }
        if (mx < mn) mx = mn;
        double minutes = mn + ThreadLocalRandom.current().nextDouble() * (mx - mn);
        return System.currentTimeMillis() + (long) (minutes * 60_000L);
    }

    /** Ép cây con lớn khi đến giờ (dùng bột xương nội bộ). */
    private void growSaplings() {
        if (!pl.getConfig().getBoolean("saplings.control-growth", true)) return;
        long now = System.currentTimeMillis();
        for (TreeEntry t : new ArrayList<>(trees)) {
            if (t.grown || t.growAt > now) continue;
            World w = Bukkit.getWorld(t.world);
            if (w == null || !loaded(w, t.x, t.z)) continue;
            Block b = w.getBlockAt(t.x, t.y, t.z);
            if (!Tag.SAPLINGS.isTagged(b.getType())) continue;
            forcing = true;
            try {
                for (int i = 0; i < 4 && !t.grown && Tag.SAPLINGS.isTagged(b.getType()); i++) {
                    b.applyBoneMeal(BlockFace.UP);
                }
            } finally {
                forcing = false;
            }
            if (!t.grown) t.growAt = now + 60_000L; // chưa lớn được (thiếu chỗ?), thử lại sau 1 phút
        }
    }

    private void placeSaplings() {
        int max = pl.getConfig().getInt("saplings.max-per-zone", 30);
        int attempts = Math.max(1, pl.getConfig().getInt("saplings.attempts-per-run", 3));
        for (Zone z : pl.zones.values()) {
            if (!z.saplings) continue;
            Season s = pl.effective(z);
            if (s == null) continue;
            Material sap = sapMap.get(s);
            if (sap == null) continue;
            World w = Bukkit.getWorld(z.world);
            if (w == null) continue;
            int count = 0;
            for (TreeEntry t : trees) {
                if (t.season == s && t.world.equals(z.world) && z.contains(z.world, t.x, t.z)) count++;
            }
            if (count >= max) continue;
            for (int i = 0; i < attempts; i++) tryPlace(z, w, s, sap);
        }
    }

    private void tryPlace(Zone z, World w, Season s, Material sap) {
        var r = ThreadLocalRandom.current();
        int x = r.nextInt(z.minX, z.maxX + 1);
        int zz = r.nextInt(z.minZ, z.maxZ + 1);
        int sp = Math.max(1, pl.getConfig().getInt("saplings.min-spacing", 4));
        if (!loaded(w, x - sp, zz - sp) || !loaded(w, x + sp, zz - sp)
                || !loaded(w, x - sp, zz + sp) || !loaded(w, x + sp, zz + sp)) return;

        int gy = w.getHighestBlockYAt(x, zz, HeightMap.MOTION_BLOCKING);
        Block ground = w.getBlockAt(x, gy, zz);
        if (ground.getType() != Material.GRASS_BLOCK) return;
        Block above = ground.getRelative(BlockFace.UP);
        Material am = above.getType();
        if (above.isLiquid() || !(am.isAir() || Tag.REPLACEABLE.isTagged(am))) return;

        for (int dx = -sp; dx <= sp; dx++) {
            for (int dz = -sp; dz <= sp; dz++) {
                for (int dy = 1; dy <= 6; dy++) {
                    if (dx == 0 && dz == 0 && dy == 1) continue;
                    if (!w.getBlockAt(x + dx, gy + dy, zz + dz).isPassable()) return; // có công trình/cây gần đó
                }
            }
        }
        for (TreeEntry t : trees) {
            if (t.world.equals(z.world) && Math.abs(t.x - x) <= sp + 1 && Math.abs(t.z - zz) <= sp + 1) return;
        }
        above.setBlockData(sap.createBlockData(), false);
        TreeEntry te = new TreeEntry(s, z.world, x, gy + 1, zz);
        te.growAt = nextGrowAt(z);
        trees.add(te);
        dirty = true;
    }

    private TreeEntry findUngrown(org.bukkit.Location l) {
        if (l == null || l.getWorld() == null) return null;
        String wn = l.getWorld().getName();
        for (TreeEntry t : trees) {
            if (!t.grown && t.world.equals(wn) && t.x == l.getBlockX() && t.y == l.getBlockY() && t.z == l.getBlockZ()) return t;
        }
        return null;
    }

    /** Chặn cây con theo dõi tự lớn (vanilla); chỉ lớn khi đến giờ hoặc khi người chơi dùng bột xương. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onGrowControl(StructureGrowEvent e) {
        if (forcing || e.getPlayer() != null) return;
        if (!pl.getConfig().getBoolean("saplings.control-growth", true)) return;
        if (findUngrown(e.getLocation()) != null) e.setCancelled(true);
    }

    /** Khi cây con theo dõi lớn thành cây, ghi lại các block của cây để gỡ khi hết mùa. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGrow(StructureGrowEvent e) {
        TreeEntry found = findUngrown(e.getLocation());
        if (found == null) return;
        found.grown = true;
        for (BlockState bs : e.getBlocks()) {
            if (Tag.LOGS.isTagged(bs.getType())) found.blocks.add(new B(bs.getX(), bs.getY(), bs.getZ(), bs.getType()));
        }
        for (BlockState bs : e.getBlocks()) {
            if (Tag.LEAVES.isTagged(bs.getType())) found.blocks.add(new B(bs.getX(), bs.getY(), bs.getZ(), bs.getType()));
        }
        dirty = true;
    }

    // ---------------------------------------------------------------- lưu / nạp
    private void saveTrees() {
        YamlConfiguration y = new YamlConfiguration();
        List<Map<String, Object>> out = new ArrayList<>();
        for (TreeEntry t : trees) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("season", t.season.name());
            m.put("world", t.world);
            m.put("pos", t.x + "," + t.y + "," + t.z);
            m.put("grown", t.grown);
            m.put("growAt", t.growAt);
            if (t.grown) {
                List<String> bl = new ArrayList<>();
                for (B b : t.blocks) bl.add(b.x() + "," + b.y() + "," + b.z() + "," + b.m().name());
                m.put("blocks", bl);
            }
            out.add(m);
        }
        y.set("trees", out);
        try {
            pl.getDataFolder().mkdirs();
            y.save(treesFile);
            dirty = false;
        } catch (IOException e) {
            pl.getLogger().severe("Không lưu được trees.yml: " + e.getMessage());
        }
    }

    private void loadTrees() {
        trees.clear();
        if (!treesFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(treesFile);
        for (Map<?, ?> m : y.getMapList("trees")) {
            try {
                Season s = Season.parse(String.valueOf(m.get("season")));
                String[] p = String.valueOf(m.get("pos")).split(",");
                if (s == null || p.length != 3) continue;
                TreeEntry t = new TreeEntry(s, String.valueOf(m.get("world")),
                        Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim()), Integer.parseInt(p[2].trim()));
                t.grown = Boolean.parseBoolean(String.valueOf(m.get("grown")));
                Object ga = m.get("growAt");
                t.growAt = ga == null ? nextGrowAt(null) : Long.parseLong(String.valueOf(ga));
                Object bl = m.get("blocks");
                if (bl instanceof List<?> list) {
                    for (Object o : list) {
                        String[] q = String.valueOf(o).split(",");
                        Material mat = q.length == 4 ? Material.matchMaterial(q[3].trim()) : null;
                        if (mat == null) continue;
                        t.blocks.add(new B(Integer.parseInt(q[0].trim()), Integer.parseInt(q[1].trim()),
                                Integer.parseInt(q[2].trim()), mat));
                    }
                }
                trees.add(t);
            } catch (Exception ex) {
                pl.getLogger().warning("Bỏ qua một dòng trees.yml lỗi: " + ex.getMessage());
            }
        }
    }
}
