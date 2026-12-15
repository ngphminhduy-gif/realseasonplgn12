package vn.realseasons;

import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class SeasonCommand implements TabExecutor {
    private static final List<String> MODES = List.of("auto", "spring", "summer", "autumn", "winter", "off");
    private final RealSeasonsPlugin pl;

    public SeasonCommand(RealSeasonsPlugin pl) { this.pl = pl; }

    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        if (a.length == 0 || a[0].equalsIgnoreCase("status")) {
            pl.send(s, "Hôm nay " + pl.realDate() + " (" + pl.zoneId() + ") - " + pl.currentSeason().label
                    + (pl.override != null ? " [đang ép thử]" : ""), NamedTextColor.AQUA);
            pl.send(s, "Số vùng mùa: " + pl.zones.size() + ", cây theo mùa đang theo dõi: " + pl.engine.trackedTrees()
                    + ". /season help để xem lệnh.", NamedTextColor.GRAY);
            return true;
        }
        if (!s.hasPermission("realseasons.admin")) {
            pl.send(s, "Bạn không có quyền.", NamedTextColor.RED);
            return true;
        }
        switch (a[0].toLowerCase(Locale.ROOT)) {
            case "help" -> help(s);
            case "wand" -> {
                if (!(s instanceof Player p)) { pl.send(s, "Chỉ người chơi dùng được.", NamedTextColor.RED); break; }
                p.getInventory().addItem(pl.createWand());
                pl.send(s, "Cầm gậy vừa nhận, bấm chuột phải 2 góc đối diện, rồi /season zone create <tên>.", NamedTextColor.YELLOW);
            }
            case "reload" -> { pl.loadAll(); pl.send(s, "Đã nạp lại.", NamedTextColor.GREEN); }
            case "set" -> {
                if (a.length < 2) { pl.send(s, "/season set <spring|summer|autumn|winter|auto>", NamedTextColor.RED); break; }
                if (a[1].equalsIgnoreCase("auto")) {
                    pl.override = null;
                    pl.send(s, "Trở lại theo ngày thật.", NamedTextColor.GREEN);
                } else {
                    Season se = Season.parse(a[1]);
                    if (se == null) { pl.send(s, "Mùa không hợp lệ.", NamedTextColor.RED); break; }
                    pl.override = se;
                    pl.send(s, "Ép thử " + se.label + " (chỉ ảnh hưởng vùng để chế độ auto, không lưu).", NamedTextColor.GREEN);
                }
            }
            case "zone" -> zone(s, a);
            default -> help(s);
        }
        return true;
    }

    private void zone(CommandSender s, String[] a) {
        if (a.length < 2) { help(s); return; }
        switch (a[1].toLowerCase(Locale.ROOT)) {
            case "create" -> {
                if (!(s instanceof Player p)) { pl.send(s, "Chỉ người chơi dùng được.", NamedTextColor.RED); return; }
                if (a.length < 3) { pl.send(s, "/season zone create <tên>", NamedTextColor.RED); return; }
                String name = a[2].toLowerCase(Locale.ROOT);
                if (!name.matches("[a-z0-9_-]+")) { pl.send(s, "Tên chỉ gồm chữ thường, số, _ và -.", NamedTextColor.RED); return; }
                if (pl.zones.containsKey(name)) { pl.send(s, "Tên đã tồn tại.", NamedTextColor.RED); return; }
                RealSeasonsPlugin.Selection sel = pl.selections.get(p.getUniqueId());
                if (sel == null || sel.a == null || sel.b == null) {
                    pl.send(s, "Chưa chọn đủ 2 góc. Dùng /season wand.", NamedTextColor.RED); return;
                }
                if (!sel.a.getWorld().equals(sel.b.getWorld())) {
                    pl.send(s, "2 góc phải cùng một thế giới.", NamedTextColor.RED); return;
                }
                Zone z = new Zone(name, sel.a.getWorld().getName(),
                        sel.a.getBlockX(), sel.a.getBlockZ(), sel.b.getBlockX(), sel.b.getBlockZ());
                pl.zones.put(name, z);
                pl.saveZones();
                pl.send(s, "Đã tạo vùng " + name + " (" + (z.maxX - z.minX + 1) + "x" + (z.maxZ - z.minZ + 1)
                        + "), chế độ auto. Đổi bằng /season zone mode " + name + " <chế độ>.", NamedTextColor.GREEN);
            }
            case "delete" -> {
                if (a.length < 3 || pl.zones.remove(a[2].toLowerCase(Locale.ROOT)) == null) {
                    pl.send(s, "Không tìm thấy vùng.", NamedTextColor.RED); return;
                }
                pl.saveZones();
                pl.send(s, "Đã xoá vùng.", NamedTextColor.GREEN);
            }
            case "mode" -> {
                if (a.length < 4) { pl.send(s, "/season zone mode <tên> <auto|spring|summer|autumn|winter|off>", NamedTextColor.RED); return; }
                Zone z = pl.zones.get(a[2].toLowerCase(Locale.ROOT));
                String m = a[3].toLowerCase(Locale.ROOT);
                if (z == null) { pl.send(s, "Không tìm thấy vùng.", NamedTextColor.RED); return; }
                if (!MODES.contains(m)) { pl.send(s, "Chế độ không hợp lệ.", NamedTextColor.RED); return; }
                z.mode = m;
                pl.saveZones();
                pl.send(s, "Vùng " + z.name + " -> " + m, NamedTextColor.GREEN);
            }
            case "growth" -> {
                if (a.length < 4) { pl.send(s, "/season zone growth <tên> <phút> [phút tối đa] | /season zone growth <tên> default", NamedTextColor.RED); return; }
                Zone z = pl.zones.get(a[2].toLowerCase(Locale.ROOT));
                if (z == null) { pl.send(s, "Không tìm thấy vùng.", NamedTextColor.RED); return; }
                if (a[3].equalsIgnoreCase("default")) {
                    z.growMin = -1; z.growMax = -1;
                    pl.saveZones();
                    pl.send(s, "Vùng " + z.name + " dùng thời gian mặc định trong config.", NamedTextColor.GREEN);
                    return;
                }
                try {
                    int mn = Integer.parseInt(a[3]);
                    int mx = a.length >= 5 ? Integer.parseInt(a[4]) : mn;
                    if (mn < 0 || mx < mn) { pl.send(s, "Cần 0 <= tối thiểu <= tối đa.", NamedTextColor.RED); return; }
                    z.growMin = mn; z.growMax = mx;
                    pl.saveZones();
                    pl.send(s, "Vùng " + z.name + ": cây mọc sau " + mn + (mx != mn ? "-" + mx : "") + " phút kể từ lúc cây con xuất hiện (áp dụng cho cây con mới).", NamedTextColor.GREEN);
                } catch (NumberFormatException ex) {
                    pl.send(s, "Số phút không hợp lệ.", NamedTextColor.RED);
                }
            }
            case "option" -> {
                if (a.length < 5) { pl.send(s, "/season zone option <tên> <leaves|saplings|particles|snow|ice> <on|off>", NamedTextColor.RED); return; }
                Zone z = pl.zones.get(a[2].toLowerCase(Locale.ROOT));
                if (z == null) { pl.send(s, "Không tìm thấy vùng.", NamedTextColor.RED); return; }
                boolean on;
                if (a[4].equalsIgnoreCase("on")) on = true;
                else if (a[4].equalsIgnoreCase("off")) on = false;
                else { pl.send(s, "Giá trị phải là on hoặc off.", NamedTextColor.RED); return; }
                switch (a[3].toLowerCase(Locale.ROOT)) {
                    case "leaves" -> z.leaves = on;
                    case "saplings" -> z.saplings = on;
                    case "particles" -> z.particles = on;
                    case "snow" -> z.snow = on;
                    case "ice" -> z.ice = on;
                    default -> { pl.send(s, "Tuỳ chọn phải là leaves, saplings, particles, snow hoặc ice.", NamedTextColor.RED); return; }
                }
                pl.saveZones();
                pl.send(s, "Vùng " + z.name + ": " + a[3].toLowerCase(Locale.ROOT) + " = " + (on ? "on" : "off"), NamedTextColor.GREEN);
            }
            case "list" -> {
                if (pl.zones.isEmpty()) { pl.send(s, "Chưa có vùng nào.", NamedTextColor.GRAY); return; }
                for (Zone z : pl.zones.values()) {
                    Season e = pl.effective(z);
                    pl.send(s, z.name + " [" + z.world + "] x " + z.minX + ".." + z.maxX + ", z " + z.minZ + ".." + z.maxZ
                            + " | " + z.mode + " -> " + (e == null ? "tắt" : e.label)
                            + " | lá:" + (z.leaves ? "on" : "off") + " cây:" + (z.saplings ? "on" : "off")
                            + " hạt:" + (z.particles ? "on" : "off")
                            + " tuyết:" + (z.snow ? "on" : "off") + " băng:" + (z.ice ? "on" : "off")
                            + " | cây mọc sau: " + (z.growMin < 0 ? "mặc định" : z.growMin + "-" + z.growMax + " phút"), NamedTextColor.WHITE);
                }
            }
            default -> help(s);
        }
    }

    private void help(CommandSender s) {
        for (String l : List.of(
                "/season - xem mùa theo ngày thật",
                "/season wand - nhận gậy chọn vùng (2 góc)",
                "/season zone create <tên> - tạo vùng từ 2 góc đã chọn",
                "/season zone delete <tên>",
                "/season zone mode <tên> <auto|spring|summer|autumn|winter|off>",
                "/season zone growth <tên> <phút> [tối đa] | default - chỉnh thời gian cây mọc",
                "/season zone option <tên> <leaves|saplings|particles|snow|ice> <on|off>",
                "/season zone list",
                "/season set <mùa|auto> - ép thử mùa (không lưu)",
                "/season reload")) pl.send(s, l, NamedTextColor.GRAY);
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String label, String[] a) {
        List<String> out = new ArrayList<>();
        if (!s.hasPermission("realseasons.admin")) return out;
        if (a.length == 1) out.addAll(List.of("status", "wand", "zone", "set", "reload", "help"));
        else if (a.length == 2 && a[0].equalsIgnoreCase("zone")) out.addAll(List.of("create", "delete", "mode", "option", "growth", "list"));
        else if (a.length == 2 && a[0].equalsIgnoreCase("set")) out.addAll(MODES);
        else if (a.length == 3 && a[0].equalsIgnoreCase("zone") && List.of("delete", "mode", "option", "growth").contains(a[1].toLowerCase()))
            out.addAll(pl.zones.keySet());
        else if (a.length == 4 && a[0].equalsIgnoreCase("zone") && a[1].equalsIgnoreCase("mode")) out.addAll(MODES);
        else if (a.length == 4 && a[0].equalsIgnoreCase("zone") && a[1].equalsIgnoreCase("option")) out.addAll(List.of("leaves", "saplings", "particles", "snow", "ice"));
        else if (a.length == 5 && a[0].equalsIgnoreCase("zone") && a[1].equalsIgnoreCase("option")) out.addAll(List.of("on", "off"));
        String last = a[a.length - 1].toLowerCase(Locale.ROOT);
        out.removeIf(x -> !x.startsWith(last));
        return out;
    }
}
