package vn.realseasons;

import org.bukkit.Location;

/** Vùng hình chữ nhật theo x/z, cao hết chiều cao thế giới (giống claim). */
public final class Zone {
    public final String name;
    public final String world;
    public final int minX, maxX, minZ, maxZ;
    /** auto | spring | summer | autumn | winter | off */
    public String mode = "auto";
    /** Bật/tắt từng nhóm hiệu ứng riêng cho vùng. */
    public boolean leaves = true;
    public boolean saplings = true;
    public boolean particles = true;
    public boolean snow = true;
    public boolean ice = true;
    /** Thời gian cây con mọc (phút). -1 = dùng mặc định trong config. */
    public int growMin = -1, growMax = -1;

    public Zone(String name, String world, int x1, int z1, int x2, int z2) {
        this.name = name;
        this.world = world;
        this.minX = Math.min(x1, x2);
        this.maxX = Math.max(x1, x2);
        this.minZ = Math.min(z1, z2);
        this.maxZ = Math.max(z1, z2);
    }

    public boolean contains(String worldName, double x, double z) {
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
        return world.equals(worldName) && bx >= minX && bx <= maxX && bz >= minZ && bz <= maxZ;
    }

    public boolean contains(Location l) {
        return l.getWorld() != null && contains(l.getWorld().getName(), l.getX(), l.getZ());
    }
}
